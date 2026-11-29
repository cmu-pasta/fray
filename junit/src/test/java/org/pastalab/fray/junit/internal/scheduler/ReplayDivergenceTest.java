package org.pastalab.fray.junit.internal.scheduler;

import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.extension.ExtendWith;
import org.pastalab.fray.core.scheduler.ReplayScheduler;
import org.pastalab.fray.junit.junit5.FrayTestExtension;
import org.pastalab.fray.junit.junit5.annotations.FrayTest;

@ExtendWith(FrayTestExtension.class)
public class ReplayDivergenceTest {
  @FrayTest(
      scheduler = ReplayScheduler.class,
      replay =
          "classpath:org/pastalab/fray/junit/internal/scheduler/ReplayDivergenceTest/diverged/")
  public void replayDiverges() throws InterruptedException {
    // Divergence can only show up where the scheduler has a choice between threads.
    AtomicInteger counter = new AtomicInteger();
    Thread thread = new Thread(counter::incrementAndGet);
    thread.start();
    counter.incrementAndGet();
    thread.join();
  }

  @FrayTest(
      scheduler = ReplayScheduler.class,
      replay = "classpath:org/pastalab/fray/junit/internal/scheduler/ReplayDivergenceTest/matched/")
  public void replayMatches() {}
}
