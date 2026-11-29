package org.pastalab.fray.core.utils

import java.util.concurrent.ConcurrentHashMap

/**
 * Resolves the memory offset of an instance field, so that a plain field access and an access to
 * the same field through `Unsafe` or a `VarHandle` (which Fray sees as object + offset) are
 * identified as the same resource.
 */
object FieldOffsets {
  private const val UNKNOWN = -1L
  private val offsets = ConcurrentHashMap<String, Long>()

  // False once the lookup turns out to be unavailable, i.e. outside Fray's instrumented JDK.
  @Volatile private var available = true

  /** Returns the offset of field [name] declared by [owner] (internal name), or null if unknown. */
  fun offsetOf(objClass: Class<*>, owner: String, name: String): Long? {
    if (!available) return null
    val offset = offsets.computeIfAbsent("$owner.$name") { resolve(objClass, owner, name) }
    return if (offset == UNKNOWN) null else offset
  }

  private fun resolve(objClass: Class<*>, owner: String, name: String): Long {
    val ownerName = owner.replace('/', '.')
    var clazz: Class<*>? = objClass
    while (clazz != null && clazz.name != ownerName) {
      clazz = clazz.superclass
    }
    // The field may be inherited by [owner], so look for the class that declares it.
    while (clazz != null) {
      try {
        return org.pastalab.fray.runtime.FieldOffsets.objectFieldOffset(clazz, name)
      } catch (e: LinkageError) {
        available = false
        return UNKNOWN
      } catch (e: Throwable) {
        // Not declared by this class.
        clazz = clazz.superclass
      }
    }
    return UNKNOWN
  }
}
