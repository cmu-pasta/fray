package org.pastalab.fray.core.observers

import java.nio.file.Path
import kotlin.io.path.div
import kotlin.io.path.writeText
import kotlinx.serialization.json.Json
import org.pastalab.fray.core.ThreadContext
import org.pastalab.fray.rmi.ScheduleObserver
import org.pastalab.fray.rmi.TestStatusObserver

class ScheduleRecorder : ScheduleObserver<ThreadContext>, TestStatusObserver {
  val recordings = mutableListOf<ScheduleRecording>()

  override fun onExecutionStart() {
    recordings.clear()
  }

  override fun onReportError(throwable: Throwable) {
    // No-op for schedule recorder
  }

  override fun onNewSchedule(
      enabledThreads: List<ThreadContext>,
      allThreads: Collection<ThreadContext>,
      scheduled: ThreadContext,
  ) {
    // Only steps where the scheduler had a choice are recorded: a step with a single enabled
    // thread has one possible outcome, and how many of those happen (e.g. in test framework code
    // around the test body) varies between runs.
    if (enabledThreads.size <= 1) return
    val enabled = enabledThreads.map { it.index }
    val scheduledIndex = scheduled.index
    val recording =
        ScheduleRecording(scheduledIndex, enabled, scheduled.pendingOperation.javaClass.name)
    recordings.add(recording)
  }

  override fun onContextSwitch(current: ThreadContext, next: ThreadContext) {}

  override fun onExecutionDone(bugFound: Throwable?) {}

  override fun saveToReportFolder(path: Path) {
    // Serializing can itself reach a scheduling point, which appends to `recordings`, so encode a
    // snapshot.
    val snapshot = recordings.toList()
    (path / "recording.json").writeText(Json.encodeToString(snapshot))
  }
}
