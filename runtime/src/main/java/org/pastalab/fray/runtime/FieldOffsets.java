package org.pastalab.fray.runtime;

/**
 * Looks up field offsets through the JDK-internal Unsafe.
 *
 * <p>This only works inside Fray's instrumented JDK, where the runtime classes are part of {@code
 * java.base} and may therefore use {@code jdk.internal.misc}. Elsewhere the call fails with an
 * {@link IllegalAccessError}.
 */
public final class FieldOffsets {
  private FieldOffsets() {}

  /** Returns the offset of the instance field {@code name} declared by {@code clazz}. */
  public static long objectFieldOffset(Class<?> clazz, String name) {
    return jdk.internal.misc.Unsafe.getUnsafe().objectFieldOffset(clazz, name);
  }
}
