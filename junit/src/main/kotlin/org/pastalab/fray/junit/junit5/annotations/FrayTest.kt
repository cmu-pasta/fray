package org.pastalab.fray.junit.junit5.annotations

import kotlin.reflect.KClass
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.TestTemplate
import org.pastalab.fray.core.command.NetworkDelegateType
import org.pastalab.fray.core.command.SystemTimeDelegateType
import org.pastalab.fray.core.observers.TimelineCoverageType
import org.pastalab.fray.core.scheduler.POSScheduler
import org.pastalab.fray.core.scheduler.Scheduler

@Target(
    AnnotationTarget.FUNCTION,
)
@Retention(
    AnnotationRetention.RUNTIME,
)
@Tag("FrayTest")
@TestTemplate
@Deprecated(
    message = "ConcurrencyTest will be removed. Use FrayTest instead.",
    replaceWith = ReplaceWith("FrayTest", "org.pastalab.fray.junit.junit5.annotations.FrayTest"),
)
annotation class ConcurrencyTest(
    val iterations: Int = 1000,
    val scheduler: KClass<out Scheduler> = POSScheduler::class,
    /**
     * Scheduler-specific settings as `key=value` entries, e.g. `"numSwitchPoints=5"` for
     * `PCTScheduler`.
     */
    val schedulerOptions: Array<String> = [],
    val networkDelegateType: NetworkDelegateType = NetworkDelegateType.NONE,
    val systemTimeDelegateType: SystemTimeDelegateType = SystemTimeDelegateType.NONE,
    val sleepAsYield: Boolean = false,
    val ignoreTimedBlock: Boolean = true,
    val collectTimelineCoverage: TimelineCoverageType = TimelineCoverageType.RESOURCE_ORDERING,
    val replay: String = "",
) {
  companion object {

    private const val CURRENT_REPETITION_PLACEHOLDER: String = "{currentRepetition}"

    private const val TOTAL_REPETITIONS_PLACEHOLDER: String = "{totalRepetitions}"

    const val SHORT_DISPLAY_NAME =
        "repetition $CURRENT_REPETITION_PLACEHOLDER of $TOTAL_REPETITIONS_PLACEHOLDER"
  }
}

@Target(
    AnnotationTarget.FUNCTION,
)
@Retention(
    AnnotationRetention.RUNTIME,
)
@Tag("FrayTest")
@TestTemplate
annotation class FrayTest(
    val iterations: Int = 1000,
    val scheduler: KClass<out Scheduler> = POSScheduler::class,
    /**
     * Scheduler-specific settings as `key=value` entries, e.g. `"numSwitchPoints=5"` for
     * `PCTScheduler`.
     */
    val schedulerOptions: Array<String> = [],
    val networkDelegateType: NetworkDelegateType = NetworkDelegateType.NONE,
    val systemTimeDelegateType: SystemTimeDelegateType = SystemTimeDelegateType.NONE,
    val virtualTimeDelta: Long = 100_000L,
    val sleepAsYield: Boolean = false,
    val ignoreTimedBlock: Boolean = true,
    val resetClassLoaderPerIteration: Boolean = true,
    val abortThreadExecutionAfterMainExit: Boolean = false,
    val ignoreUncaughtExceptions: Boolean = false,
    val collectTimelineCoverage: TimelineCoverageType = TimelineCoverageType.RESOURCE_ORDERING,
    val replay: String = "",
) {
  companion object {

    private const val CURRENT_REPETITION_PLACEHOLDER: String = "{currentRepetition}"

    private const val TOTAL_REPETITIONS_PLACEHOLDER: String = "{totalRepetitions}"

    const val SHORT_DISPLAY_NAME =
        "repetition $CURRENT_REPETITION_PLACEHOLDER of $TOTAL_REPETITIONS_PLACEHOLDER"
  }
}
