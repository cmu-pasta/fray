package org.pastalab.fray.junit.internal;

import static org.junit.jupiter.api.Assertions.assertFalse;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import org.junit.jupiter.api.extension.ExtendWith;
import org.pastalab.fray.core.scheduler.ReplayScheduler;
import org.pastalab.fray.junit.junit5.FrayTestExtension;
import org.pastalab.fray.junit.junit5.annotations.FrayTest;
import sun.misc.Unsafe;

@ExtendWith(FrayTestExtension.class)
public class ConcurrentHashMapIsEmptyTest {
  public static final String FALSE_EMPTY_MESSAGE =
      "isEmpty() returned true while key 0 was present";

  /**
   * Searches for the false result with the counter cells installed up front. The map only creates
   * them after a contended CAS on {@code baseCount}, and with that step left to the scheduler the
   * failing interleaving is too rare to find reliably.
   */
  @FrayTest(iterations = 10_000)
  public void isEmptyWhileAKeyIsPresent() throws Exception {
    ConcurrentHashMap<Integer, Integer> map = new ConcurrentHashMap<>();
    installCounterCells(map);
    scenario(map);
  }

  /**
   * Replays one known failing interleaving of the unmodified scenario, in which the map creates its
   * counter cells itself. The recording holds, as thread index and number of steps:
   *
   * <ol>
   *   <li>adder, 18: put(1), add(1), put(2) up to its CAS on baseCount
   *   <li>remover, 14: take(), remove(1), whose CAS on baseCount wins
   *   <li>adder, 18: the stale CAS fails and creates the cells; add(2); put(3) up to its cell CAS
   *   <li>remover, 20: take(), remove(2) creates the second cell; blocks in take()
   *   <li>main, 3: isEmpty() reads counterCells, baseCount (1) and the first cell (1)
   *   <li>adder, 7: put(3) updates the first cell; add(3)
   *   <li>remover, 14: take(), remove(3) takes the second cell to -2, which main reads last
   * </ol>
   *
   * <p>{@code random.json} fixes Fray's random choices: its first three integers are the
   * counter-cell probes of main, adder and remover (even selects cell 0, odd cell 1), and the rest
   * are odd so that Fray injects no spurious wakeups.
   */
  @FrayTest(
      scheduler = ReplayScheduler.class,
      replay = "classpath:org/pastalab/fray/junit/internal/ConcurrentHashMapIsEmptyTest/replay/")
  public void replayIsEmptyWhileAKeyIsPresent() throws Exception {
    scenario(new ConcurrentHashMap<>());
  }

  private static void scenario(ConcurrentHashMap<Integer, Integer> map)
      throws InterruptedException {
    map.put(0, 0); // Key 0 stays present throughout the test.
    LinkedBlockingQueue<Integer> added = new LinkedBlockingQueue<>();

    Thread adder =
        new Thread(
            () -> {
              for (int k = 1; k <= 3; k++) {
                map.put(k, k);
                added.add(k);
              }
            });
    Thread remover =
        new Thread(
            () -> {
              try {
                for (int i = 1; i <= 3; i++) {
                  map.remove(added.take());
                }
              } catch (InterruptedException e) {
                throw new RuntimeException(e);
              }
            });

    adder.start();
    remover.start();
    boolean empty = map.isEmpty();
    adder.join();
    remover.join();
    assertFalse(empty, FALSE_EMPTY_MESSAGE);
  }

  private static void installCounterCells(ConcurrentHashMap<?, ?> map) throws Exception {
    Field theUnsafe = Unsafe.class.getDeclaredField("theUnsafe");
    theUnsafe.setAccessible(true);
    Unsafe unsafe = (Unsafe) theUnsafe.get(null);
    Class<?> cellClass = Class.forName("java.util.concurrent.ConcurrentHashMap$CounterCell");
    Object[] cells = (Object[]) Array.newInstance(cellClass, 2);
    cells[0] = unsafe.allocateInstance(cellClass);
    cells[1] = unsafe.allocateInstance(cellClass);
    long offset =
        unsafe.objectFieldOffset(ConcurrentHashMap.class.getDeclaredField("counterCells"));
    unsafe.putObjectVolatile(map, offset, cells);
  }
}
