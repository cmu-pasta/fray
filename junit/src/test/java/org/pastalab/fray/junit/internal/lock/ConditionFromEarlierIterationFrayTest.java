package org.pastalab.fray.junit.internal.lock;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import org.junit.jupiter.api.extension.ExtendWith;
import org.pastalab.fray.junit.junit5.FrayTestExtension;
import org.pastalab.fray.junit.junit5.annotations.FrayTest;

/**
 * A {@link Condition} kept in a static field, created by the first iteration and awaited or
 * signalled by later ones.
 *
 * <p>With the default {@code resetClassLoaderPerIteration = true}, every iteration loads this class
 * afresh, so the statics start empty and the condition is always one the current iteration created.
 * With it off, the statics persist, and before the fix the first later iteration that touched the
 * condition found no lock recorded for it: Fray treated the condition as its own lock, resumed the
 * awaiting thread without blocking it while the JVM parked it, and no other thread was scheduled
 * again (with {@code fray.debug}, a {@code FrayInternalError} from {@code signalManager}'s default
 * instead). The same holds for any run without a class-loader reset, {@code @ConcurrencyTest}
 * included.
 *
 * <p>Every thread that creates, awaits or signals the condition is started by an iteration under
 * Fray.
 */
@ExtendWith(FrayTestExtension.class)
public class ConditionFromEarlierIterationFrayTest {

  private static ReentrantLock lock;
  private static Condition condition;
  private static boolean signalled;
  private static ScheduledThreadPoolExecutor executor;

  private static void awaitAndSignal(boolean timed) throws InterruptedException {
    if (lock == null) {
      lock = new ReentrantLock();
      condition = lock.newCondition();
    }
    lock.lock();
    try {
      signalled = false;
    } finally {
      lock.unlock();
    }
    Thread waiter =
        new Thread(
            () -> {
              lock.lock();
              try {
                while (!signalled) {
                  if (timed) {
                    condition.awaitNanos(TimeUnit.SECONDS.toNanos(10));
                  } else {
                    condition.await();
                  }
                }
              } catch (InterruptedException e) {
                throw new IllegalStateException(e);
              } finally {
                lock.unlock();
              }
            });
    waiter.start();
    lock.lock();
    try {
      signalled = true;
      condition.signalAll();
    } finally {
      lock.unlock();
    }
    waiter.join();
  }

  private static void scheduleOnStaticExecutor() throws InterruptedException {
    if (executor == null) {
      executor = new ScheduledThreadPoolExecutor(1);
      executor.setKeepAliveTime(1, TimeUnit.SECONDS);
      executor.allowCoreThreadTimeOut(true);
    }
    try {
      executor.schedule(() -> {}, 10, TimeUnit.MILLISECONDS).get();
    } catch (ExecutionException e) {
      throw new IllegalStateException(e);
    }
  }

  @FrayTest(iterations = 20)
  void awaitUntimedWithReset() throws InterruptedException {
    awaitAndSignal(false);
  }

  @FrayTest(iterations = 20)
  void awaitTimedWithReset() throws InterruptedException {
    awaitAndSignal(true);
  }

  @FrayTest(iterations = 20)
  void scheduledExecutorWithReset() throws InterruptedException {
    scheduleOnStaticExecutor();
  }

  @FrayTest(iterations = 20, resetClassLoaderPerIteration = false)
  void awaitUntimedWithoutReset() throws InterruptedException {
    awaitAndSignal(false);
  }

  @FrayTest(iterations = 20, resetClassLoaderPerIteration = false)
  void awaitTimedWithoutReset() throws InterruptedException {
    awaitAndSignal(true);
  }

  @FrayTest(iterations = 20, resetClassLoaderPerIteration = false)
  void scheduledExecutorWithoutReset() throws InterruptedException {
    scheduleOnStaticExecutor();
  }
}
