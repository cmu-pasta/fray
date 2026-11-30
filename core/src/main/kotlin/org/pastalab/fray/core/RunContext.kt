package org.pastalab.fray.core

import java.io.PrintWriter
import java.io.StringWriter
import java.lang.Thread.UncaughtExceptionHandler
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ForkJoinPool
import java.util.concurrent.ForkJoinWorkerThread
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.Condition
import java.util.concurrent.locks.Lock
import java.util.concurrent.locks.LockSupport
import java.util.concurrent.locks.ReentrantLock
import java.util.concurrent.locks.ReentrantReadWriteLock
import java.util.concurrent.locks.ReentrantReadWriteLock.ReadLock
import java.util.concurrent.locks.ReentrantReadWriteLock.WriteLock
import java.util.concurrent.locks.StampedLock
import kotlin.system.exitProcess
import org.pastalab.fray.core.command.Configuration
import org.pastalab.fray.core.concurrency.NioContextManager
import org.pastalab.fray.core.concurrency.ReferencedContextManager
import org.pastalab.fray.core.concurrency.context.ConditionSignalContext
import org.pastalab.fray.core.concurrency.context.CountDownLatchContext
import org.pastalab.fray.core.concurrency.context.LockContext
import org.pastalab.fray.core.concurrency.context.ObjectNotifyContext
import org.pastalab.fray.core.concurrency.context.ReadLockContext
import org.pastalab.fray.core.concurrency.context.ReentrantLockContext
import org.pastalab.fray.core.concurrency.context.SemaphoreContext
import org.pastalab.fray.core.concurrency.context.SignalContext
import org.pastalab.fray.core.concurrency.context.StampedLockContext
import org.pastalab.fray.core.concurrency.context.WriteLockContext
import org.pastalab.fray.core.concurrency.operations.*
import org.pastalab.fray.core.concurrency.operations.InterruptionType
import org.pastalab.fray.core.controllers.RunFinishedHandler
import org.pastalab.fray.core.controllers.TimeController
import org.pastalab.fray.core.map.WeakIdentityHashMap
import org.pastalab.fray.core.scheduler.FrayIdeaPluginScheduler
import org.pastalab.fray.core.utils.FieldOffsets
import org.pastalab.fray.core.utils.HelperThread
import org.pastalab.fray.core.utils.SynchronizationManager
import org.pastalab.fray.core.utils.Utils.mustBeCaught
import org.pastalab.fray.core.utils.Utils.verifyNoThrow
import org.pastalab.fray.core.utils.Utils.verifyOrReport
import org.pastalab.fray.instrumentation.base.memory.VolatileManager
import org.pastalab.fray.instrumentation.base.visitors.ReentrantReadWriteLockInstrumenter.Companion.RW_LOCK_FIELD_NAME
import org.pastalab.fray.rmi.ThreadState
import org.pastalab.fray.runtime.DeadlockException
import org.pastalab.fray.runtime.LivenessException
import org.pastalab.fray.runtime.Runtime
import org.pastalab.fray.runtime.Runtime.onReportError
import org.pastalab.fray.runtime.TargetTerminateException

@Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
class RunContext(val config: Configuration) {
  val registeredThreads = ConcurrentHashMap<Long, ThreadContext>()
  var currentThreadId: Long = -1
  var mainThreadId: Long = -1
  var bugFound: Throwable? = null
  val runFinishedHandlers = mutableListOf<RunFinishedHandler>()
  val hashCodeMapper = ReferencedContextManager<Int>({ config.scheduler.nextInt() })
  var forkJoinPool: ForkJoinPool? = null
  val reactiveResumedThreadQueue = ConcurrentLinkedQueue<Long>()
  val reactiveBlockedThreadQueue = ConcurrentLinkedQueue<Long>()
  val timeController = TimeController(config)
  val prioritizedThreads = mutableSetOf<Long>()
  var mainExiting = false
  private val semaphoreManager = ReferencedContextManager {
    verifyOrReport({ it is Semaphore }) { "SemaphoreManager can only manage Semaphore objects" }
    SemaphoreContext(0, it as Semaphore)
  }
  private val volatileManager = VolatileManager(true)
  val latchManager = ReferencedContextManager {
    verifyOrReport({ it is CountDownLatch }) { "CDL Manager only accepts CountDownLatch objects" }
    CountDownLatchContext(it as CountDownLatch, syncManager)
  }
  val nioContextManager = NioContextManager()
  val lockManager =
      ReferencedContextManager<LockContext> {
        when (it) {
          is ReentrantLock -> ReentrantLockContext(it)
          is ReadLock,
          is WriteLock -> {
            val reentrantReadWriteLock =
                it.javaClass.getDeclaredField(RW_LOCK_FIELD_NAME).get(it) as ReentrantReadWriteLock
            val result = reentrantReadWriteLockInitImpl(reentrantReadWriteLock)
            when (it) {
              is ReadLock -> result.first
              is WriteLock -> result.second
              else -> throw IllegalStateException("Unreachable code")
            }
          }
          else -> ReentrantLockContext(it)
        }
      }
  private val signalManager =
      ReferencedContextManager<SignalContext> {
        // A condition created in an earlier iteration has no context yet in this one, because
        // done() clears this manager: rebuild it from the lock its newCondition() recorded. Without
        // this, the fallback below makes the condition its own lock, so its awaiting thread is not
        // the lock holder and Fray resumes it while the JVM parks it in the real await.
        val conditionLock = (it as? Condition)?.let { condition -> lockOfCondition(condition) }
        if (conditionLock != null) {
          val lockContext = lockManager.getContext(conditionLock)
          val conditionContext = ConditionSignalContext(lockContext, it as Condition)
          lockContext.signalContexts.add(conditionContext)
          conditionContext
        } else {
          val lockContext = lockManager.getContext(it)
          verifyOrReport { it !is Condition }
          val obj = ObjectNotifyContext(lockContext, it)
          lockContext.signalContexts.add(obj)
          obj
        }
      }
  private val stampedLockManager =
      ReferencedContextManager<StampedLockContext> {
        verifyOrReport({ it is StampedLock }) {
          "StampedLockManager can only manage StampedLock objects"
        }
        StampedLockContext(it as StampedLock)
      }
  var step = 0
  val syncManager = SynchronizationManager()
  var executor = HelperThread()

  init {
    executor.start()
  }

  fun reportError(e: Throwable) {
    if (e is LivenessException) {
      // Let's do not report liveness exceptions.
      return
    }
    if (e is DeadlockException && mainExiting && config.abortThreadExecutionAfterMainExit) {
      // We do not want to report deadlock during main-exit abort because this is expected.
      return
    }
    if (bugFound == null) {
      bugFound = e
      val sw = StringWriter()
      sw.append("Error: ${e}\n")
      if (e is DeadlockException) {
        for (registeredThread in registeredThreads.values) {
          if (registeredThread.state == ThreadState.Blocked) {
            sw.append("Thread: ${registeredThread.thread}\n")
            sw.append("Stacktrace: \n")
            for (stackTraceElement in registeredThread.thread.stackTrace) {
              sw.append("\tat $stackTraceElement\n")
            }
          }
        }
      } else {
        sw.append("Thread: ${Thread.currentThread()}\n")
        e.printStackTrace(PrintWriter(sw))
      }

      if (e is FrayInternalError) {
        config.frayLogger.error(sw.toString(), true)
        val path = config.saveToReportFolder(config.nextSavedIndex++)
        config.frayLogger.info("The recording is saved to $path", true)
        Runtime.resetAllDelegate()
        exitProcess(1)
      }

      if (config.exploreMode && config.nextSavedIndex > 0) {
        config.nextSavedIndex++
        return
      }
      config.testStatusObservers.forEach { it.onReportError(e) }
      config.frayLogger.info(
          "Error found at iter: ${config.currentIteration}, step: $step, " +
              "Elapsed time: ${config.elapsedTime()}ms",
          true,
      )
      config.frayLogger.info(sw.toString(), true)
      val recordingIndex = config.nextSavedIndex++
      if (!config.isReplay) {
        val path = config.saveToReportFolder(recordingIndex)
        config.frayLogger.info("The recording is saved to $path", true)
      }
      if (config.exploreMode || config.noExitWhenBugFound) {
        return
      }
      // We want to switch to the dummy so that the shutdown will not be blocked.
      Runtime.resetAllDelegate()
      exitProcess(1)
    }
  }

  fun terminateForJoinPool() {
    if (forkJoinPool != null) {
      forkJoinPool!!.shutdownNow()
      forkJoinPool!!.awaitTermination(1, TimeUnit.SECONDS)
      forkJoinPool = null
    }
  }

  fun waitForAllThreadsToFinish(includeCommonPoolThreads: Boolean) = verifyNoThrow {
    val t = Thread.currentThread()
    val context = registeredThreads[t.id]!!
    while (
        registeredThreads.any {
          it.value.state != ThreadState.Completed &&
              it.value.state != ThreadState.Created &&
              it.value != context &&
              (includeCommonPoolThreads || !isManagedPoolThread(it.value.thread))
        }
    ) {
      try {
        context.state = ThreadState.MainExiting
        mainExiting = true
        scheduleNextOperation(true)
      } catch (e: TargetTerminateException) {
        // If deadlock detected let's try to unblock one thread and continue.
        if (e is DeadlockException) {
          for (thread in registeredThreads.values) {
            if (thread.state == ThreadState.Blocked) {
              val pendingOperation = thread.pendingOperation
              if (pendingOperation is BlockedOperation) {
                pendingOperation.unblockThread(thread.thread.id, InterruptionType.FORCE)
              }
            }
          }
        }
      }
    }
  }

  fun mainExit() = verifyNoThrow {
    val t = Thread.currentThread()
    val context = registeredThreads[t.id]!!
    context.state = ThreadState.Completed
    Runtime.resetAllDelegate()
    done()
  }

  fun start() = verifyNoThrow {
    val t = Thread.currentThread()
    step = 0
    bugFound = null
    currentThreadId = t.id
    mainThreadId = t.id
    // The common pool needs to be created at the beginning of the execution to avoid deadlock
    forkJoinPool = ForkJoinPool()
    registeredThreads[t.id] = ThreadContext(t, registeredThreads.size, this, -1)
    registeredThreads[t.id]?.state = ThreadState.Runnable
    config.testStatusObservers.forEach { it.onExecutionStart() }
    // We still need to add an uncaught exception handler in case the main thread
    // is registered through Fray agent.
    val originalHandler = t.uncaughtExceptionHandler
    val handler = UncaughtExceptionHandler { t, e ->
      onReportError(e)
      originalHandler?.uncaughtException(t, e)
    }
    t.setUncaughtExceptionHandler(handler)
    scheduleNextOperation(true)
  }

  fun done() {
    verifyOrReport { syncManager.synchronizationPoints.isEmpty() }
    lockManager.done()
    signalManager.done()
    stampedLockManager.done()
    semaphoreManager.done()
    latchManager.done()
    nioContextManager.done()
    reactiveResumedThreadQueue.clear()
    timeController.done()

    // Remove shutdown hooks to prevent memory leak
    for (thread in registeredThreads.values) {
      java.lang.Runtime.getRuntime().removeShutdownHook(thread.thread)
    }

    registeredThreads.clear()
    config.testStatusObservers.forEach { it.onExecutionDone(bugFound) }
    hashCodeMapper.done()
    runFinishedHandlers.forEach { it.done() }
    runFinishedHandlers.clear()
    mainExiting = false
  }

  fun shutDown() {
    Runtime.resetAllDelegate()
    executor.stopHelperThread()
  }

  fun threadCreateDone(t: Thread) = verifyNoThrow {
    val originalHandler = t.uncaughtExceptionHandler
    val handler = UncaughtExceptionHandler { t, e ->
      Runtime.onSkipPrimitive("uncaught exception handler")
      try {
        if (
            mainExiting && e is TargetTerminateException && config.abortThreadExecutionAfterMainExit
        ) {
          // Swallow TargetTerminateException during main-exit abort to avoid JVM/default handling.
          return@UncaughtExceptionHandler
        }
        if (!config.executionInfo.ignoreUnhandledExceptions) {
          reportError(e)
        }
      } finally {
        Runtime.onSkipPrimitiveDone("uncaught exception handler")
      }
      originalHandler?.uncaughtException(t, e)
    }
    t.setUncaughtExceptionHandler(handler)
    val parentContext = registeredThreads[Thread.currentThread().id]!!
    registeredThreads[t.id] = ThreadContext(t, registeredThreads.size, this, parentContext.index)
  }

  fun threadStart(t: Thread) = verifyNoThrow {
    if (registeredThreads.containsKey(t.id)) {
      val context = registeredThreads[t.id]!!
      if (context.state != ThreadState.Created) {
        // The thread is already started and calling start again will cause
        // IllegalThreadStateException.
        return@verifyNoThrow
      }
      syncManager.createWait(t, 1)
    }
  }

  fun threadStartDone(t: Thread) = verifyNoThrow {
    // Wait for the new thread runs.
    syncManager.wait(t)
  }

  fun threadPark() = verifyNoThrow {
    val t = Thread.currentThread()
    val context = registeredThreads[t.id]!!

    context.state = ThreadState.Runnable
    context.pendingOperation = ParkBlocking()
    scheduleNextOperation(true)

    // Well, unpark is signaled everywhere. We cannot really rely on it to
    // block the thread.
    LockSupport.unpark(t)
  }

  fun threadParkDone(blockedUntil: Long) = mustBeCaught {
    val t = Thread.currentThread()
    val context = registeredThreads[t.id]!!

    if (!context.unparkSignaled && !context.interruptSignaled) {
      val spuriousWakeup = config.scheduler.nextInt() % 2 == 0
      // We only enable spurious wakeup in testing mode.
      if (spuriousWakeup && config.scheduler !is FrayIdeaPluginScheduler) {
        context.pendingOperation = ThreadResumeOperation(true)
        context.state = ThreadState.Runnable
      } else {
        context.pendingOperation = ParkBlocked(blockedUntil, context)
        context.state = ThreadState.Blocked
        scheduleNextOperation(true)
      }
    } else if (context.unparkSignaled) {
      context.unparkSignaled = false
    }
  }

  fun threadUnpark(t: Thread) = verifyNoThrow {
    val context = registeredThreads[t.id]
    if (context?.state == ThreadState.Blocked && context?.pendingOperation is ParkBlocked) {
      context.state = ThreadState.Runnable
      context.pendingOperation = ThreadResumeOperation(true)
    } else if (context?.state == ThreadState.Runnable || context?.state == ThreadState.Running) {
      context.unparkSignaled = true
    }
  }

  fun threadUnparkDone(t: Thread) = verifyNoThrow {}

  fun threadRun() = verifyNoThrow {
    val t = Thread.currentThread()
    val context = registeredThreads[t.id]!!
    context.state = ThreadState.Runnable
    syncManager.signal(t)
    context.block()
  }

  fun threadIsInterrupted(t: Thread, result: Boolean) = verifyNoThrow {
    result || registeredThreads[t.id]!!.interruptSignaled
  }

  fun threadGetState(t: Thread, state: Thread.State) = verifyNoThrow {
    val context = registeredThreads[t.id]!!
    if (context.state == ThreadState.Running || context.state == ThreadState.Runnable) {
      return@verifyNoThrow Thread.State.RUNNABLE
    }
    if (context.state == ThreadState.Blocked) {
      val pendingOperation = context.pendingOperation
      if (pendingOperation is BlockedOperation) {
        if (pendingOperation.isTimed) {
          return@verifyNoThrow Thread.State.TIMED_WAITING
        } else if (
            pendingOperation is ParkBlocked ||
                pendingOperation is ObjectWaitBlocked ||
                pendingOperation is ConditionAwaitBlocked
        ) {
          return@verifyNoThrow Thread.State.WAITING
        } else {
          return@verifyNoThrow Thread.State.BLOCKED
        }
      }
    }
    return@verifyNoThrow state
  }

  fun threadCompleted() = verifyNoThrow {
    val t = Thread.currentThread()
    val context = registeredThreads[t.id]!!
    context.isExiting = true
    monitorEnter(t, true)
    objectNotifyAll(t)
    context.state = ThreadState.Completed
    //    lockManager.threadUnblockedDueToDeadlock(t)
    // We do not want to send notify all because
    // we don't have monitor lock here.
    var size = 0
    val lockContext = lockManager.getContext(t)
    lockContext.wakingThreads.let {
      for (thread in it) {
        thread.value.state = ThreadState.Runnable
      }
      size = it.size
    }
    syncManager.createWait(lockContext, size)
    executor.submit {
      while (t.isAlive) {
        Thread.yield()
      }
      context.isExiting = false
      lockUnlockDone(t)
      unlockImpl(
          lockContext,
          t.id,
          sendNotifyAll = false,
          unlockBecauseOfWait = false,
          isMonitorLock = true,
      )
      syncManager.synchronizationPoints.remove(System.identityHashCode(lockContext))
      scheduleNextOperationAndCheckDeadlock(false)
    }
  }

  private fun objectWaitImpl(waitingObject: Any, canInterrupt: Boolean, blockedUntil: Long) {
    val t = Thread.currentThread().id
    val objId = System.identityHashCode(waitingObject)
    val signalContext = signalManager.getContext(waitingObject)
    val lockContext = signalContext.lockContext
    val context = registeredThreads[t]!!
    context.pendingOperation = ObjectWaitOperation(objId)
    context.state = ThreadState.Runnable
    try {
      scheduleNextOperation(true)
    } finally {
      context.pendingOperation = ObjectWaitResumeWithoutBlockingOperation()
    }

    // First we need to check if current thread is interrupted.
    if (canInterrupt) {
      context.checkInterrupt()
    }

    // We also need to check if current thread holds the monitor lock.
    if (!lockContext.isLockHolder(t)) {
      // If current thread is not lock holder, we should just continue because
      // JVM will throw IllegalMonitorStateException.
      context.pendingOperation = ObjectWaitResumeWithoutBlockingOperation()
      return
    }

    signalContext.addWaitingThread(context, blockedUntil, canInterrupt)

    unlockImpl(
        lockContext,
        t,
        sendNotifyAll = true,
        unlockBecauseOfWait = true,
        isMonitorLock = signalContext is ObjectNotifyContext,
    )

    val spuriousWakeup = config.scheduler.nextInt() % 2 == 0
    // This is a spurious wakeup.
    // https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/lang/Object.html#wait(long,int)
    if (spuriousWakeup && config.scheduler !is FrayIdeaPluginScheduler) {
      signalContext.unblockThread(t, InterruptionType.RESOURCE_AVAILABLE)
    }

    checkDeadlock {
      signalContext.unblockThread(t, InterruptionType.FORCE)
      val locked =
          lockContext.lock(
              context,
              shouldBlock = false,
              lockBecauseOfWait = true,
              canInterrupt = false,
          )
      verifyOrReport { locked }
      syncManager.removeWait(signalContext.getSyncObject())
      context.pendingOperation = ObjectWaitResumeWithoutBlockingOperation()
      context.state = ThreadState.Running
    }

    // We need a daemon thread here because
    // `object.wait` release the monitor lock implicitly.
    // Therefore, we need to call `reentrantLockUnlockDone`
    // manually.
    executor.submit {
      // object.wait will release the monitor/reentrant lock
      // so we need to first wait for the unblocked threads.
      syncManager.wait(signalContext.getSyncObject())
      // We need a way to check the running thread is truly blocked. Unfortunately,
      // The while loop is not reliable. So we do this based on the semantic of the Condition
      // object. Currently, the lock object is acquired by the running thread and will only
      // be released when the running thread calls `object.wait()` or `condition.await()`.
      // Therefore, we can just add a dummy lock/unlock here to make sure the running thread
      // is blocked.
      lockContext.lockAndUnlock()
      scheduleNextOperationAndCheckDeadlock(false)
    }
  }

  fun objectWait(o: Any, blockedUntil: Long) = mustBeCaught {
    objectWaitImpl(o, true, blockedUntil)
  }

  fun conditionAwait(o: Condition, canInterrupt: Boolean, blockedUntil: Long) = mustBeCaught {
    objectWaitImpl(o, canInterrupt, blockedUntil)
  }

  fun objectWaitDoneImpl(waitingObject: Any, canInterrupt: Boolean): Boolean {
    val t = Thread.currentThread()
    val context = registeredThreads[t.id]!!
    val signalContext = signalManager.getContext(waitingObject)
    // We will unblock here only if the scheduler
    // decides to run it.
    while (context.state != ThreadState.Running) {
      try {
        if (context.interruptSignaled) {
          Thread.interrupted()
        }
        syncManager.signal(signalContext.getSyncObject())
        if (waitingObject is Condition) {
          // TODO(aoli): Is this necessary?
          if (canInterrupt) {
            waitingObject.await()
          } else {
            waitingObject.awaitUninterruptibly()
          }
        } else {
          (waitingObject as Object).wait()
        }
      } catch (e: InterruptedException) {
        // We want to also catch interrupt exception here.
      }
    }

    // wait/await is not executed because of IllegalMonitorStateException. We just return to the
    // user code and let JVM throw the exception.
    if (context.pendingOperation is ObjectWaitResumeWithoutBlockingOperation) {
      context.pendingOperation = ThreadResumeOperation(true)
      return true
    }

    // If a thread is enabled, the lock must be available.
    val locked =
        signalContext.lockContext.lock(
            context,
            shouldBlock = false,
            lockBecauseOfWait = true,
            canInterrupt = false,
        )
    verifyOrReport { locked }
    val pendingOperation = context.pendingOperation
    verifyOrReport { pendingOperation is ThreadResumeOperation }
    if (canInterrupt) {
      context.checkInterrupt()
    }
    return (pendingOperation as ThreadResumeOperation).noTimeout
  }

  fun threadInterrupt(t: Thread) = verifyNoThrow {
    val context = registeredThreads[t.id]!!
    context.interruptSignaled = true
    val pendingOperation = context.pendingOperation

    if (context.state == ThreadState.Running) {
      return@verifyNoThrow
    }

    if (pendingOperation is BlockedOperation) {
      val result = pendingOperation.unblockThread(t.id, InterruptionType.INTERRUPT)
      if (result != null) {
        syncManager.createWait(result, 1)
        registeredThreads[Thread.currentThread().id]!!.pendingOperation =
            InterruptPendingOperation(result)
      }
    }
  }

  fun threadInterruptDone(t: Thread) = verifyNoThrow {
    val context = registeredThreads[Thread.currentThread().id]!!
    val pendingOperation = context.pendingOperation
    if (pendingOperation is InterruptPendingOperation) {
      syncManager.wait(pendingOperation.waitingObject)
    }
    context.pendingOperation = ThreadResumeOperation(true)
  }

  fun threadClearInterrupt(t: Thread) = verifyNoThrow {
    val context = registeredThreads[t.id]!!
    val origin = context.interruptSignaled
    context.interruptSignaled = false
    origin
  }

  fun objectWaitDone(o: Any) = mustBeCaught { objectWaitDoneImpl(o, true) }

  fun conditionAwaitDone(o: Condition, canInterrupt: Boolean) = mustBeCaught {
    objectWaitDoneImpl(o, canInterrupt)
  }

  fun objectNotifyImpl(waitingObject: Any) {
    if (signalManager.hasContext(waitingObject)) {
      val waitingContext = signalManager.getContext(waitingObject)
      waitingContext.signal(config.scheduler.rand, false)
    }
  }

  fun objectNotify(o: Any) = verifyNoThrow { objectNotifyImpl(o) }

  fun conditionSignal(o: Condition) = verifyNoThrow { objectNotifyImpl(o) }

  fun objectNotifyAllImpl(waitingObject: Any) {
    val waitingContext = signalManager.getContext(waitingObject)
    waitingContext.signal(config.scheduler.rand, true)
  }

  fun objectNotifyAll(o: Any) = verifyNoThrow { objectNotifyAllImpl(o) }

  fun conditionSignalAll(o: Condition) = verifyNoThrow { objectNotifyAllImpl(o) }

  fun lockTryLock(lock: Any, canInterrupt: Boolean, blockedUntil: Long) = mustBeCaught {
    lockImpl(
        lock,
        isMonitorLock = false,
        shouldBlock = false,
        canInterrupt = canInterrupt,
        blockedUntil = blockedUntil,
        shouldRetry = false,
    )
  }

  fun lockImpl(
      lock: Any,
      isMonitorLock: Boolean,
      shouldBlock: Boolean,
      canInterrupt: Boolean,
      blockedUntil: Long,
      shouldRetry: Boolean,
  ) {
    val t = Thread.currentThread().id
    val context = registeredThreads[t]!!
    val lockContext = lockManager.getContext(lock)

    context.pendingOperation = LockLockOperation(lock)
    context.state = ThreadState.Runnable
    scheduleNextOperation(true)

    if (canInterrupt) {
      context.checkInterrupt()
    }

    val blockingWait = shouldBlock || (blockedUntil != BLOCKED_OPERATION_NOT_TIMED)

    /**
     * We need a while loop here because even a thread unlock this thread and makes this thread
     * Enabled. It is still possible for a third thread to lock it again. t1 = {
     * 1. foo.lock();
     * 2. foo.unlock(); } t2 = {
     * 1. foo.lock();
     * 2. foo.unlock(); } t3 = {
     * 1. foo.lock();
     * 2. foo.unlock(); } t1.1, t2.1, t1.2, t3.1 will make t2.1 lock again.
     */
    // TODO(aoli): we may need to store monitor locks and reentrant locks separately.
    // Consider the scenario where
    // ReentrantLock lock = new ReentrantLock();
    // lock.lock();
    // synchronized(lock) {
    //   lock.unlock();
    // }
    while (!lockContext.lock(context, blockingWait, false, canInterrupt) && blockingWait) {
      context.state = ThreadState.Blocked
      context.pendingOperation = LockBlocked(blockedUntil, lockContext)
      // We want to block current thread because we do
      // not want to rely on ReentrantLock. This allows
      // us to pick which Thread to run next if multiple
      // threads hold the same lock.
      if (shouldRetry) {
        scheduleNextOperationAndCheckDeadlock(true)
      } else {
        scheduleNextOperation(true)
      }
      if (canInterrupt) {
        context.checkInterrupt()
      }
      val pendingOperation = context.pendingOperation
      verifyOrReport { pendingOperation is ThreadResumeOperation }
      if (
          !(pendingOperation as ThreadResumeOperation).noTimeout &&
              blockedUntil != BLOCKED_OPERATION_NOT_TIMED
      ) {
        break
      }
    }
  }

  fun monitorEnter(lock: Any, shouldRetry: Boolean) = mustBeCaught {
    lockImpl(
        lock,
        isMonitorLock = true,
        shouldBlock = true,
        canInterrupt = false,
        blockedUntil = BLOCKED_OPERATION_NOT_TIMED,
        shouldRetry = shouldRetry,
    )
  }

  fun lockLock(lock: Any, canInterrupt: Boolean) = mustBeCaught {
    lockImpl(
        lock,
        isMonitorLock = false,
        shouldBlock = true,
        canInterrupt = canInterrupt,
        blockedUntil = BLOCKED_OPERATION_NOT_TIMED,
        shouldRetry = false,
    )
  }

  fun reentrantReadWriteLockInitImpl(
      lock: ReentrantReadWriteLock
  ): Pair<ReadLockContext, WriteLockContext> {
    val readLock = lock.readLock()
    val writeLock = lock.writeLock()
    val writeLockContext = WriteLockContext(writeLock)
    val readLockContext = ReadLockContext(readLock)
    readLockContext.writeLockContext = writeLockContext
    writeLockContext.readLockContext = readLockContext
    lockManager.addContext(readLock, readLockContext)
    lockManager.addContext(writeLock, writeLockContext)
    return Pair(readLockContext, writeLockContext)
  }

  fun unlockImpl(
      lockContext: LockContext,
      tid: Long,
      sendNotifyAll: Boolean,
      unlockBecauseOfWait: Boolean,
      isMonitorLock: Boolean,
  ) {
    val threadContext = registeredThreads[tid]!!
    var waitingThreads =
        if (lockContext.unlock(threadContext, unlockBecauseOfWait, bugFound != null)) {
          lockContext.getNumThreadsWaitingForLockDueToSignal()
        } else {
          0
        }
    // If this thread is unlocked because of wait.
    // We don't need to wait it to resume because
    // reentrant lock unlock is from that thread.
    if (unlockBecauseOfWait) {
      waitingThreads -= 1
    }
    verifyOrReport { waitingThreads >= 0 }
    if (waitingThreads > 0) {
      if (sendNotifyAll) {
        lockContext.signalContexts.forEach { it.sendSignalToObject() }
      }
      syncManager.createWait(lockContext, waitingThreads)
    } else {
      val id = System.identityHashCode(lockContext)
      verifyOrReport { !syncManager.synchronizationPoints.contains(id) }
    }
  }

  fun lockUnlock(lock: Any) = mustBeCaught {
    unlockImpl(
        lockManager.getContext(lock),
        Thread.currentThread().id,
        sendNotifyAll = true,
        unlockBecauseOfWait = false,
        isMonitorLock = false,
    )
  }

  fun monitorExit(lock: Any) = verifyNoThrow {
    unlockImpl(
        lockManager.getContext(lock),
        Thread.currentThread().id,
        sendNotifyAll = true,
        unlockBecauseOfWait = false,
        isMonitorLock = true,
    )
  }

  fun lockUnlockDone(lock: Any) = verifyNoThrow { syncManager.wait(lockManager.getContext(lock)) }

  fun lockNewCondition(condition: Condition, lock: Lock) = verifyNoThrow {
    rememberLockOfCondition(condition, lock)
    val lockContext = lockManager.getContext(lock)
    val conditionContext = ConditionSignalContext(lockContext, condition)
    lockContext.signalContexts.add(conditionContext)
    signalManager.addContext(condition, conditionContext)
  }

  fun stampedLockLock(
      lock: StampedLock,
      shouldBlock: Boolean,
      canInterrupt: Boolean,
      blockedUntil: Long,
      isReadLock: Boolean,
  ) = mustBeCaught {
    val t = Thread.currentThread().id
    val context = registeredThreads[t]!!
    context.pendingOperation = LockLockOperation(lock)
    context.state = ThreadState.Runnable
    scheduleNextOperation(true)

    val stampedLockContext = stampedLockManager.getContext(lock)
    val lockFun = if (isReadLock) stampedLockContext::readLock else stampedLockContext::writeLock

    while (!lockFun(context, shouldBlock, canInterrupt) && shouldBlock) {
      context.state = ThreadState.Blocked
      context.pendingOperation = LockBlocked(blockedUntil, stampedLockContext)

      scheduleNextOperation(true)
      if (canInterrupt) {
        context.checkInterrupt()
      }
      val pendingOperation = context.pendingOperation
      if (
          !(pendingOperation as ThreadResumeOperation).noTimeout &&
              blockedUntil != BLOCKED_OPERATION_NOT_TIMED
      ) {
        break
      }
    }
  }

  fun stampedLockUnlock(lock: StampedLock, isReadLock: Boolean) = verifyNoThrow {
    val stampedLockContext = stampedLockManager.getContext(lock)
    val threadContext = registeredThreads[Thread.currentThread().id]!!
    if (isReadLock) {
      stampedLockContext.unlockReadLock(threadContext)
    } else {
      stampedLockContext.unlockWriteLock(threadContext)
    }
  }

  fun stampedLockConvertToReadLock(lock: StampedLock, stamp: Long, newStamp: Long) = verifyNoThrow {
    if (newStamp == 0L) {
      return@verifyNoThrow
    }
    val stampedLockContext = stampedLockManager.getContext(lock)
    stampedLockContext.convertToReadLock(stamp)
  }

  fun stampedLockConvertToWriteLock(lock: StampedLock, stamp: Long, newStamp: Long) =
      verifyNoThrow {
        if (newStamp == 0L) {
          return@verifyNoThrow
        }
        val stampedLockContext = stampedLockManager.getContext(lock)
        stampedLockContext.convertToWriteLock(stamp)
      }

  fun stampedLockConvertToOptimisticReadLock(lock: StampedLock, stamp: Long, newStamp: Long) =
      verifyNoThrow {
        val stampedLockContext = stampedLockManager.getContext(lock)
        stampedLockContext.convertToOptimisticReadLock(stamp)
      }

  fun semaphoreInit(sem: Semaphore) = verifyNoThrow {
    val context = SemaphoreContext(sem.availablePermits(), sem)
    semaphoreManager.addContext(sem, context)
  }

  fun semaphoreAcquire(
      sem: Semaphore,
      permits: Int,
      shouldBlock: Boolean,
      canInterrupt: Boolean,
      blockedUntil: Long,
  ) = mustBeCaught {
    val t = Thread.currentThread().id
    val context = registeredThreads[t]!!
    context.pendingOperation = LockLockOperation(sem)
    context.state = ThreadState.Runnable
    scheduleNextOperation(true)

    while (
        !semaphoreManager.getContext(sem).acquire(permits, shouldBlock, canInterrupt, context) &&
            shouldBlock
    ) {
      context.pendingOperation = LockBlocked(blockedUntil, semaphoreManager.getContext(sem))
      context.state = ThreadState.Blocked

      scheduleNextOperation(true)
      if (canInterrupt) {
        context.checkInterrupt()
      }
      val pendingOperation = context.pendingOperation
      if (
          !(pendingOperation as ThreadResumeOperation).noTimeout &&
              blockedUntil != BLOCKED_OPERATION_NOT_TIMED
      ) {
        break
      }
    }
  }

  fun semaphoreRelease(sem: Semaphore, permits: Int) = verifyNoThrow {
    val threadContext = registeredThreads[Thread.currentThread().id]!!
    semaphoreManager.getContext(sem).release(permits, threadContext)
  }

  fun semaphoreDrainPermits(sem: Semaphore) = verifyNoThrow {
    semaphoreManager.getContext(sem).drainPermits()
  }

  fun semaphoreReducePermits(sem: Semaphore, permits: Int) = verifyNoThrow {
    semaphoreManager.getContext(sem).reducePermits(permits)
  }

  fun fieldOperation(
      obj: Any?,
      owner: String,
      name: String,
      type: org.pastalab.fray.runtime.MemoryOpType,
  ) = mustBeCaught {
    if (!config.executionInfo.interleaveMemoryOps && !volatileManager.isVolatile(owner, name))
        return@mustBeCaught
    // Identify an instance field the same way as [unsafeOperation] does, so that a plain access
    // and an Unsafe/VarHandle access to the same field are seen as touching the same resource.
    val offset = if (obj != null) FieldOffsets.offsetOf(obj.javaClass, owner, name) else null
    if (obj != null && offset != null) {
      memoryOperation((31 * System.identityHashCode(obj)) + offset.toInt(), type)
      return@mustBeCaught
    }
    val objHash = if (obj != null) System.identityHashCode(obj) else owner.hashCode()
    val combinedHash = 31 * (31 + objHash) + name.hashCode()
    memoryOperation(combinedHash, type)
  }

  fun atomicOperation(obj: Any, type: org.pastalab.fray.runtime.MemoryOpType) = mustBeCaught {
    val objId = System.identityHashCode(obj)
    memoryOperation(objId, type)
  }

  fun arrayOperation(obj: Any, index: Int, type: org.pastalab.fray.runtime.MemoryOpType) =
      mustBeCaught {
        if (!config.executionInfo.interleaveMemoryOps) return@mustBeCaught
        val objId = System.identityHashCode(obj)
        memoryOperation((31 * objId) + index, type)
      }

  fun unsafeOperation(obj: Any, offset: Long, type: org.pastalab.fray.runtime.MemoryOpType) =
      mustBeCaught {
        val objId = System.identityHashCode(obj)
        memoryOperation((31 * objId) + offset.toInt(), type)
      }

  fun memoryOperation(
      obj: Int,
      type: org.pastalab.fray.runtime.MemoryOpType,
  ) {
    val threadContext = registeredThreads[Thread.currentThread().id] ?: return
    threadContext.pendingOperation = MemoryOperation(obj, type)
    threadContext.state = ThreadState.Runnable
    scheduleNextOperation(true)
  }

  fun latchAwait(latch: CountDownLatch, blockedUntil: Long) = mustBeCaught {
    val t = Thread.currentThread().id
    val objId = System.identityHashCode(latch)
    val context = registeredThreads[t]!!
    val latchContext = latchManager.getContext(latch)

    context.pendingOperation = ObjectWaitOperation(objId)
    context.state = ThreadState.Runnable
    scheduleNextOperation(true)

    if (latchContext.await(true, context)) {
      context.pendingOperation = CountDownLatchAwaitBlocking(blockedUntil, latchContext)
      context.state = ThreadState.Blocked
      checkDeadlock {
        // We should not use [InterruptionType.FORCE] here because
        // The thread is not blocked by the latch yet.
        latchContext.unblockThread(t, InterruptionType.RESOURCE_AVAILABLE)
        context.state = ThreadState.Running
      }
      executor.submit {
        if (blockedUntil != BLOCKED_OPERATION_NOT_TIMED) {
          // this thread is blocked by Sync
          while (!context.isBlocked()) {
            Thread.yield()
          }
        } else {
          // this thread is blocked by CDL
          while (context.thread.state == Thread.State.RUNNABLE) {
            Thread.yield()
          }
        }

        scheduleNextOperationAndCheckDeadlock(false)
      }
    } else {
      context.pendingOperation = ThreadResumeOperation(true)
    }
  }

  fun lockHasQueuedThreads(lock: Lock) = verifyNoThrow {
    lockManager.getContext(lock).hasQueuedThreads()
  }

  fun lockHasQueuedThread(lock: Lock, thread: Thread) = verifyNoThrow {
    lockManager.getContext(lock).hasQueuedThread(thread.id)
  }

  fun latchAwaitDone(latch: CountDownLatch) = mustBeCaught {
    val t = Thread.currentThread().id
    val context = registeredThreads[t]!!
    if (context.state != ThreadState.Running) {
      syncManager.signal(latch)
      context.block()
    }
    val pendingOperation = context.pendingOperation
    verifyOrReport { pendingOperation is ThreadResumeOperation }
    return@mustBeCaught (pendingOperation as ThreadResumeOperation).noTimeout
  }

  fun latchCountDown(latch: CountDownLatch) = verifyNoThrow {
    val unblockedThreads = latchManager.getContext(latch).countDown()
    if (unblockedThreads > 0) {
      syncManager.createWait(latch, unblockedThreads)
    }
  }

  fun latchCountDownDone(latch: CountDownLatch) = verifyNoThrow { syncManager.wait(latch) }

  fun threadSleepOperation(blockedUntil: Long) = mustBeCaught {
    val t = Thread.currentThread().id
    val context = registeredThreads[t]!!
    context.checkInterrupt()
    if (config.sleepAsYield) {
      context.state = ThreadState.Runnable
      scheduleNextOperation(true)
    } else {
      context.pendingOperation = SleepBlockedOperation(context, blockedUntil)
      context.state = ThreadState.Blocked
      scheduleNextOperation(true)
    }
    context.checkInterrupt()
  }

  fun scheduleNextOperationAndCheckDeadlock(shouldBlockCurrentThread: Boolean) {
    try {
      scheduleNextOperation(shouldBlockCurrentThread)
    } catch (e: DeadlockException) {
      for (thread in registeredThreads.values) {
        if (thread.state == ThreadState.Blocked) {
          val pendingOperation = thread.pendingOperation
          if (pendingOperation is BlockedOperation) {
            pendingOperation.unblockThread(thread.thread.id, InterruptionType.FORCE)
          }
        }
      }
      scheduleNextOperation(shouldBlockCurrentThread)
    }
  }

  fun checkDeadlock(cleanUp: () -> Unit) {
    val deadLock =
        if (registeredThreads.values.none { it.schedulable() }) {
          getEnabledOperations()
          registeredThreads.values.none { it.schedulable() }
        } else {
          false
        }

    if (deadLock) {
      val e = DeadlockException()
      reportError(e)
      cleanUp()
      throw e
    }
  }

  fun yield() = mustBeCaught {
    registeredThreads[Thread.currentThread().id]!!.state = ThreadState.Runnable
    scheduleNextOperation(true)
  }

  fun unblockThreadsInReactiveQueue() {
    // Iterator provides weakly consistent view of the collection.
    // It's safe here because the new items will be picked next time.
    val iterator = reactiveResumedThreadQueue.iterator()
    while (iterator.hasNext()) {
      val thread = iterator.next()
      val context = registeredThreads[thread]!!
      verifyOrReport { context.state == ThreadState.Blocked }
      context.pendingOperation = ThreadResumeOperation(true)
      context.state = ThreadState.Runnable
      reactiveBlockedThreadQueue.remove(thread)
      iterator.remove()
    }
  }

  fun unblockTimedBlocking(): Long {
    var blockingTime = 0L
    if (
        config.ignoreTimedBlock && registeredThreads.any { it.value.state == ThreadState.Runnable }
    ) {
      return 0
    }
    val currentTime = timeController.currentTimeMillisRaw()
    registeredThreads.values.forEach {
      val op = it.pendingOperation
      if (op is BlockedOperation && op.blockedUntil != BLOCKED_OPERATION_NOT_TIMED) {
        if (config.ignoreTimedBlock || op.blockedUntil <= currentTime) {
          // If the thread is blocked by sleep operation, unblock it.
          op.unblockThread(it.thread.id, InterruptionType.TIMEOUT)
        } else {
          // If the thread is blocked by sleep operation, we need to wait for it.
          blockingTime =
              if (blockingTime == 0L) {
                (op.blockedUntil - currentTime)
              } else {
                blockingTime.coerceAtMost(op.blockedUntil - currentTime)
              }
        }
      }
    }
    return if (config.ignoreTimedBlock) {
      0
    } else {
      blockingTime
    }
  }

  // We use enabledOperationBuffer because [getEnabledOperations] is on the hot
  // path which is called by [scheduleNextOperation]. We want to avoid creating
  // a temporary list every time.
  val enabledOperationBuffer = mutableListOf<ThreadContext>()

  fun getEnabledOperations(): List<ThreadContext> {
    enabledOperationBuffer.clear()

    if (prioritizedThreads.isNotEmpty()) {
      for (threadId in prioritizedThreads) {
        val thread = registeredThreads[threadId]!!
        if (thread.schedulable()) {
          enabledOperationBuffer.add(thread)
          return enabledOperationBuffer
        }
      }
    }

    val blockingTime = unblockTimedBlocking()
    unblockThreadsInReactiveQueue()
    for (thread in registeredThreads.values) {
      if (thread.state == ThreadState.Runnable) {
        enabledOperationBuffer.add(thread)
      }
    }
    if (enabledOperationBuffer.isEmpty()) {
      if (!reactiveBlockedThreadQueue.isEmpty()) {
        synchronized(reactiveResumedThreadQueue) {
          if (reactiveResumedThreadQueue.isEmpty()) {
            if (timeController.isVirtualTimeMode && blockingTime > 0) {
              timeController.nanoTime += TimeUnit.MILLISECONDS.toNanos(blockingTime)
            } else {
              (reactiveResumedThreadQueue as Object).wait(blockingTime)
            }
          }
        }
      } else if (blockingTime > 0) {
        if (timeController.isVirtualTimeMode) {
          timeController.nanoTime += TimeUnit.MILLISECONDS.toNanos(blockingTime)
        } else {
          Thread.sleep(blockingTime)
        }
      }
    }
    unblockTimedBlocking()
    unblockThreadsInReactiveQueue()
    enabledOperationBuffer.clear()
    for (thread in registeredThreads.values) {
      if (thread.state == ThreadState.Runnable) {
        enabledOperationBuffer.add(thread)
      }
    }
    enabledOperationBuffer.sortBy { it.thread.id }
    return enabledOperationBuffer
  }

  fun scheduleNextOperation(shouldBlockCurrentThread: Boolean) {
    // Our current design makes sure that reschedule is only called
    // by scheduled thread.
    val currentThread = registeredThreads[currentThreadId]!!
    verifyOrReport {
      Thread.currentThread() is HelperThread ||
          currentThreadId == Thread.currentThread().id ||
          currentThread.state == ThreadState.Runnable ||
          currentThread.state == ThreadState.Completed
    }
    verifyOrReport { registeredThreads.none { it.value.state == ThreadState.Running } }

    if (
        (!currentThread.isExiting) &&
            (Thread.currentThread() !is HelperThread) &&
            (currentThreadId != mainThreadId) &&
            (bugFound != null || (mainExiting && config.abortThreadExecutionAfterMainExit))
    ) {
      currentThread.state = ThreadState.Running
      // Let's try to break all running threads if a bug is found.
      throw TargetTerminateException()
    }

    val enabledOperations = getEnabledOperations()

    if (enabledOperations.isEmpty()) {
      // If no thread is blocked. We are done. Return to main thread and exit.
      if (registeredThreads.values.none { it.state == ThreadState.Blocked }) {
        if (currentThreadId != mainThreadId) {
          currentThreadId = mainThreadId
          registeredThreads[mainThreadId]?.unblock()
        }
        return
      }
      val e = DeadlockException()
      reportError(e)
      throw e
    }

    // This is an optimization. If main function exits, it will wait for all
    // threads to exit before terminating the ForkJoinPool. However, we don't
    // have a good way to understand if all other threads are finished. And in
    // that case, we may waste iterations scheduling empty ForkJoinWorkers.
    // We try to detect that case here and just return to main thread.
    if (forkJoinPool != null && mainExiting) {
      if (
          registeredThreads.values.none {
            !isManagedPoolThread(it.thread) &&
                (it.state == ThreadState.Runnable || it.state == ThreadState.Blocked)
          }
      ) {
        if (currentThreadId != mainThreadId) {
          currentThreadId = mainThreadId
          registeredThreads[mainThreadId]?.unblock()
        }
        return
      }
    }

    step += 1
    if (
        config.executionInfo.maxScheduledStep in 1..<step &&
            !currentThread.isExiting &&
            Thread.currentThread() !is HelperThread &&
            currentThread.state != ThreadState.MainExiting
    ) {
      currentThread.state = ThreadState.Running
      val e = LivenessException()
      reportError(e)
      throw e
    }

    val nextThread =
        try {
          config.scheduler.scheduleNextOperation(enabledOperations, registeredThreads.values)
        } catch (e: Throwable) {
          reportError(e)
          enabledOperations.first()
        }
    val observers = config.scheduleObservers
    if (observers.isNotEmpty()) {
      observers.forEach {
        it.onNewSchedule(enabledOperations, registeredThreads.values, nextThread)
      }
    }
    currentThreadId = nextThread.thread.id
    nextThread.state = ThreadState.Running
    if (currentThread != nextThread) {
      if (observers.isNotEmpty()) {
        observers.forEach { it.onContextSwitch(currentThread, nextThread) }
      }
    }
    runThread(currentThread, nextThread)
    if (currentThread != nextThread && shouldBlockCurrentThread) {
      currentThread.block()
    }
  }

  fun runThread(currentThread: ThreadContext, nextThread: ThreadContext) {
    when (val pendingOperation = nextThread.pendingOperation) {
      is ConditionWakeBlocked -> {
        nextThread.pendingOperation = ThreadResumeOperation(pendingOperation.noTimeout)
        pendingOperation.conditionContext.sendSignalToObject()
        return
      }
      is ObjectWakeBlocked -> {
        nextThread.pendingOperation = ThreadResumeOperation(pendingOperation.noTimeout)
        pendingOperation.objectContext.sendSignalToObject()
        return
      }
    }
    if (currentThread != nextThread || Thread.currentThread() is HelperThread) {
      nextThread.unblock()
    }
  }

  fun hashCode(obj: Any) = verifyNoThrow {
    val hashCodeMethod = obj.javaClass.getMethod("hashCode")
    if (hashCodeMethod.declaringClass == Object::class.java) {
      hashCodeMapper.getContext(obj)
    } else {
      obj.hashCode()
    }
  }

  fun getForkJoinPoolCommon() = verifyNoThrow { forkJoinPool!! }

  fun isManagedPoolThread(t: Thread): Boolean {
    return if (t is ForkJoinWorkerThread) {
      t.pool == forkJoinPool
    } else {
      false
    }
  }

  fun getThreadLocalRandomProbe() = verifyNoThrow {
    registeredThreads[Thread.currentThread().id]!!.localRandomProbe
  }

  companion object {
    /**
     * Each condition's lock, recorded when newCondition() runs under Fray and kept for as long as
     * the condition lives, across iterations. The per-iteration context managers forget it at the
     * end of the iteration that created the condition, but a condition held in a static field (a
     * library's shared executor, for example) is still awaited in later iterations.
     *
     * The key is weak, so an entry goes when its condition does. The lock is held strongly: a
     * ReentrantLock's condition references the lock's Sync, not the lock, so a weakly held lock
     * could be collected while its condition is still in use, and the condition would fall back to
     * being its own lock again.
     */
    private val conditionLocks = WeakIdentityHashMap<Condition, Lock>()

    private fun rememberLockOfCondition(condition: Condition, lock: Lock) {
      synchronized(conditionLocks) { conditionLocks[condition] = lock }
    }

    private fun lockOfCondition(condition: Condition): Lock? =
        synchronized(conditionLocks) { conditionLocks[condition] }
  }
}
