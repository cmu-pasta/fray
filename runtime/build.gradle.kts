plugins { java }

dependencies {}

tasks.compileJava {
  // FieldOffsets uses jdk.internal.misc.Unsafe. At run time the runtime classes live in java.base
  // of the instrumented JDK, so no export is needed there.
  options.compilerArgs.addAll(
      listOf("--add-exports", "java.base/jdk.internal.misc=org.pastalab.fray.runtime")
  )
}

tasks.test { useJUnitPlatform() }
