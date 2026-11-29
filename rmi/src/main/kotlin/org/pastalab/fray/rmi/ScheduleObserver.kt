package org.pastalab.fray.rmi

import java.rmi.Remote
import java.rmi.RemoteException

interface ScheduleObserver<T> : Remote {

  /**
   * Called after the scheduler picks [scheduled].
   *
   * @param enabledThreads the threads the scheduler could choose from. The list is reused between
   *   calls, so copy it if it needs to outlive the call.
   * @param allThreads every thread known to Fray, runnable or not.
   */
  @Throws(RemoteException::class)
  fun onNewSchedule(enabledThreads: List<T>, allThreads: Collection<T>, scheduled: T)

  @Throws(RemoteException::class) fun onContextSwitch(current: T, next: T)

  companion object {
    const val NAME = "ScheduleObserver"
  }
}
