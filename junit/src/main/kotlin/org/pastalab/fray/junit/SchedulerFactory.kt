package org.pastalab.fray.junit

import kotlin.reflect.KClass
import org.pastalab.fray.core.randomness.ControlledRandom
import org.pastalab.fray.core.randomness.Randomness
import org.pastalab.fray.core.scheduler.FestScheduler
import org.pastalab.fray.core.scheduler.PCTScheduler
import org.pastalab.fray.core.scheduler.POSScheduler
import org.pastalab.fray.core.scheduler.RandomScheduler
import org.pastalab.fray.core.scheduler.Scheduler

/** Builds the scheduler named by a test annotation, applying its `schedulerOptions`. */
object SchedulerFactory {
  const val PCT_NUM_SWITCH_POINTS = "numSwitchPoints"
  const val FEST_BASE = "base"

  /**
   * @param options `key=value` entries. Supported: `numSwitchPoints` for [PCTScheduler], and `base`
   *   (`pos`, `pct` or `random`) for [FestScheduler], which also accepts its base's options.
   * @param randomness the recorded randomness when replaying, or null for a fresh run.
   */
  fun create(
      scheduler: KClass<out Scheduler>,
      options: Array<String>,
      randomness: Randomness? = null,
  ): Scheduler {
    val parsed = parseOptions(options)
    if (scheduler == FestScheduler::class) {
      // `base` selects the scheduler Fest mutates; the remaining options go to that scheduler.
      val baseClass =
          when (val base = parsed[FEST_BASE] ?: "pos") {
            "pos" -> POSScheduler::class
            "pct" -> PCTScheduler::class
            "random" -> RandomScheduler::class
            else -> throw IllegalArgumentException("Unknown $FEST_BASE for FestScheduler: $base")
          }
      val baseOptions = options.filterNot { it.trim().startsWith("$FEST_BASE=") }.toTypedArray()
      return FestScheduler(create(baseClass, baseOptions, randomness))
    }
    if (scheduler == PCTScheduler::class) {
      val unknown = parsed.keys - PCT_NUM_SWITCH_POINTS
      require(unknown.isEmpty()) { "Unknown PCTScheduler options: $unknown" }
      val numSwitchPoints = parsed[PCT_NUM_SWITCH_POINTS]?.let { parseSwitchPoints(it) } ?: 3
      return PCTScheduler(randomness ?: ControlledRandom(), numSwitchPoints, 0)
    }
    require(parsed.isEmpty()) {
      "${scheduler.simpleName} does not support scheduler options: ${parsed.keys}"
    }
    val noArgConstructor = scheduler.java.constructors.firstOrNull { it.parameterCount == 0 }
    return if (randomness == null && noArgConstructor != null) {
      noArgConstructor.newInstance() as Scheduler
    } else {
      // Also covers schedulers that only take their randomness, such as SURWScheduler.
      scheduler.java
          .getConstructor(Randomness::class.java)
          .newInstance(randomness ?: ControlledRandom())
    }
  }

  private fun parseOptions(options: Array<String>): Map<String, String> =
      options.associate { option ->
        val parts = option.split("=", limit = 2)
        require(parts.size == 2 && parts[0].isNotBlank()) {
          "Scheduler option must be of the form key=value: $option"
        }
        parts[0].trim() to parts[1].trim()
      }

  private fun parseSwitchPoints(value: String): Int {
    val numSwitchPoints = value.toIntOrNull()
    require(numSwitchPoints != null && numSwitchPoints >= 0) {
      "$PCT_NUM_SWITCH_POINTS must be a non-negative integer: $value"
    }
    return numSwitchPoints
  }
}
