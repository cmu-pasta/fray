package org.pastalab.fray.junit.internal;

import static org.junit.jupiter.api.Assertions.assertFalse;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import org.junit.jupiter.api.extension.ExtendWith;
import org.pastalab.fray.junit.junit5.FrayTestExtension;
import org.pastalab.fray.junit.junit5.annotations.ConcurrencyTest;
import sun.misc.Unsafe;

@ExtendWith(FrayTestExtension.class)
public class ConcurrentHashMapIsEmptyTest {
  public static final String FALSE_EMPTY_MESSAGE =
      "isEmpty() returned true while key 0 was present";

  @ConcurrencyTest(iterations = 10_000)
  public void isEmptyWhileAKeyIsPresent() throws Exception {
    ConcurrentHashMap<Integer, Integer> map = new ConcurrentHashMap<>();
    map.put(0, 0); // Key 0 stays present throughout the test.
    installCounterCells(map);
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

  /**
   * Gives the map its two counter cells up front. The map only creates them after a contended CAS
   * on {@code baseCount}, and {@code isEmpty()} can only miscount once they exist, so without this
   * the failing interleaving is too rare to find reliably.
   */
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
