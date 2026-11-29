package org.pastalab.fray.junit.tests;

import static org.junit.platform.engine.discovery.DiscoverySelectors.selectMethod;
import static org.junit.platform.testkit.engine.EventConditions.event;
import static org.junit.platform.testkit.engine.EventConditions.finishedWithFailure;
import static org.junit.platform.testkit.engine.EventConditions.test;
import static org.junit.platform.testkit.engine.TestExecutionResultConditions.instanceOf;
import static org.junit.platform.testkit.engine.TestExecutionResultConditions.message;
import static org.pastalab.fray.junit.internal.ConcurrentHashMapIsEmptyTest.FALSE_EMPTY_MESSAGE;

import org.junit.jupiter.api.Test;
import org.junit.platform.testkit.engine.EngineTestKit;

public class ConcurrentHashMapIsEmptyTest {
  @Test
  void detectsFalseEmptyResult() {
    assertFailsWithFalseEmpty("isEmptyWhileAKeyIsPresent");
  }

  @Test
  void replaysFalseEmptyResult() {
    assertFailsWithFalseEmpty("replayIsEmptyWhileAKeyIsPresent");
  }

  private static void assertFailsWithFalseEmpty(String method) {
    EngineTestKit.engine("junit-jupiter")
        .selectors(
            selectMethod(
                org.pastalab.fray.junit.internal.ConcurrentHashMapIsEmptyTest.class, method))
        .execute()
        .testEvents()
        .failed()
        .assertThatEvents()
        .haveExactly(
            1,
            event(
                test(method),
                finishedWithFailure(
                    instanceOf(AssertionError.class),
                    message(text -> text.startsWith(FALSE_EMPTY_MESSAGE)))));
  }
}
