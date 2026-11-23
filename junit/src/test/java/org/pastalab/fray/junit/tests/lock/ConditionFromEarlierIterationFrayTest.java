package org.pastalab.fray.junit.tests.lock;

import static org.junit.platform.engine.discovery.DiscoverySelectors.selectClass;
import static org.junit.platform.testkit.engine.EventConditions.event;
import static org.junit.platform.testkit.engine.EventConditions.finishedSuccessfully;
import static org.junit.platform.testkit.engine.EventConditions.test;

import org.junit.jupiter.api.Test;
import org.junit.platform.testkit.engine.EngineTestKit;

public class ConditionFromEarlierIterationFrayTest {

  @Test
  void launchConditionFromEarlierIterationFrayTest() {
    EngineTestKit.engine("junit-jupiter")
        .selectors(
            selectClass(
                org.pastalab.fray.junit.internal.lock.ConditionFromEarlierIterationFrayTest.class))
        .execute()
        .allEvents()
        .assertThatEvents()
        .haveExactly(1, event(test("awaitUntimedWithReset"), finishedSuccessfully()))
        .haveExactly(1, event(test("awaitTimedWithReset"), finishedSuccessfully()))
        .haveExactly(1, event(test("scheduledExecutorWithReset"), finishedSuccessfully()))
        .haveExactly(1, event(test("awaitUntimedWithoutReset"), finishedSuccessfully()))
        .haveExactly(1, event(test("awaitTimedWithoutReset"), finishedSuccessfully()))
        .haveExactly(1, event(test("scheduledExecutorWithoutReset"), finishedSuccessfully()));
  }
}
