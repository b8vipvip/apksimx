package dev.apksim.composeapp

import org.junit.Assert.assertTrue
import org.junit.Test

/** Started, bound and JobService execution must never cross an APK manifest process boundary. */
class BackgroundWorkProcessRoutingTest {
  private fun plan(): Any {
    val componentType = Class.forName("dev.apksim.ProcessExecutionPlan\$Component")
    val components = listOf(
      componentType.getConstructor(
        String::class.java, String::class.java, String::class.java, Boolean::class.javaPrimitiveType!!,
      ).newInstance("service", "com.example.app.MainService", null, false),
      componentType.getConstructor(
        String::class.java, String::class.java, String::class.java, Boolean::class.javaPrimitiveType!!,
      ).newInstance("service", "com.example.app.SecondaryService", ":remote", false),
      componentType.getConstructor(
        String::class.java, String::class.java, String::class.java, Boolean::class.javaPrimitiveType!!,
      ).newInstance("service", "com.example.app.IsolatedService", ":isolated", true),
    )
    return Class.forName("dev.apksim.ProcessExecutionPlan")
      .getConstructor(String::class.java, String::class.java, java.util.List::class.java)
      .newInstance("com.example.app", null, components)
  }

  private fun ensure(className: String, current: String) {
    val type = Class.forName("dev.apksim.BackgroundWork")
    val method = type.getDeclaredMethod(
      "ensureServiceProcess",
      Class.forName("dev.apksim.ProcessExecutionPlan"),
      String::class.java,
      String::class.java,
    ).apply { isAccessible = true }
    try {
      method.invoke(null, plan(), className, current)
    } catch (error: java.lang.reflect.InvocationTargetException) {
      throw error.targetException
    }
  }

  @Test
  fun mainProcessServiceIsAllowed() {
    ensure("com.example.app.MainService", "com.example.app")
  }

  @Test
  fun secondaryServiceIsAllowedInsideItsDeclaredChildProcess() {
    ensure("com.example.app.SecondaryService", "com.example.app:remote")
  }

  @Test
  fun undeclaredServiceFailsClosedInsteadOfDefaultingToMainProcess() {
    try {
      ensure("com.example.app.UnknownService", "com.example.app")
      throw AssertionError("unknown service must not be treated as a main-process component")
    } catch (expected: IllegalArgumentException) {
      assertTrue(expected.message!!.contains("not declared by the APK"))
    }
  }

  @Test
  fun startedServiceAssignedToAnotherProcessFailsClosed() {
    try {
      ensure("com.example.app.SecondaryService", "com.example.app")
      throw AssertionError("secondary Service must not run in the main JVM")
    } catch (expected: UnsupportedOperationException) {
      assertTrue(expected.message!!.contains("com.example.app:remote"))
      assertTrue(expected.message!!.contains("cross-process same-APK Service dispatch"))
    }
  }

  @Test
  fun isolatedServiceRequiresSeparateUidAndFailsClosed() {
    try {
      ensure("com.example.app.IsolatedService", "com.example.app")
      throw AssertionError("isolatedProcess Service must not run in an ordinary child JVM")
    } catch (expected: UnsupportedOperationException) {
      assertTrue(expected.message!!.contains("separate Android UID"))
    }
  }
}
