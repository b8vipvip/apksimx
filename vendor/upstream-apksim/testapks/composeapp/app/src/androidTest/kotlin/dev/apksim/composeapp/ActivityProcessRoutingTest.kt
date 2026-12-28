package dev.apksim.composeapp

import android.content.pm.ActivityInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Activities assigned to another manifest process must not be constructed in the current JVM. */
class ActivityProcessRoutingTest {
  private fun plan(): Any {
    val componentType = Class.forName("dev.apksim.ProcessExecutionPlan\$Component")
    val components = listOf(
      componentType.getConstructor(String::class.java, String::class.java, String::class.java)
        .newInstance("activity", "com.example.app.MainActivity", null),
      componentType.getConstructor(String::class.java, String::class.java, String::class.java)
        .newInstance("activity", "com.example.app.SecondaryActivity", ":remote"),
    )
    return Class.forName("dev.apksim.ProcessExecutionPlan")
      .getConstructor(String::class.java, String::class.java, java.util.List::class.java)
      .newInstance("com.example.app", null, components)
  }

  private fun ensure(info: ActivityInfo, current: String) {
    val type = Class.forName("dev.apksim.TestActivities")
    val method = type.getDeclaredMethod(
      "ensureActivityProcess",
      ActivityInfo::class.java,
      Class.forName("dev.apksim.ProcessExecutionPlan"),
      String::class.java,
    ).apply { isAccessible = true }
    try {
      method.invoke(null, info, plan(), current)
    } catch (error: java.lang.reflect.InvocationTargetException) {
      throw error.targetException
    }
  }

  @Test
  fun mainProcessActivityRemainsAllowedWhenProcessNameIsImplicit() {
    val info = ActivityInfo().apply {
      name = "com.example.app.MainActivity"
      packageName = "com.example.app"
    }
    ensure(info, "com.example.app")
  }

  @Test
  fun secondaryProcessActivityIsRejectedBeforeConstruction() {
    val info = ActivityInfo().apply {
      name = "com.example.app.SecondaryActivity"
      packageName = "com.example.app"
      processName = "com.example.app:remote"
    }
    try {
      ensure(info, "com.example.app")
      throw AssertionError("secondary-process Activity must fail closed")
    } catch (expected: UnsupportedOperationException) {
      assertTrue(expected.message!!.contains("SecondaryActivity"))
      assertTrue(expected.message!!.contains("com.example.app:remote"))
      assertTrue(expected.message!!.contains("cross-process same-APK Activity dispatch"))
    }
  }

  @Test
  fun manifestPlanWinsWhenPackageManagerProcessMetadataDisagrees() {
    val info = ActivityInfo().apply {
      name = "com.example.app.SecondaryActivity"
      packageName = "com.example.app"
      processName = "com.example.app"
    }
    try {
      ensure(info, "com.example.app")
      throw AssertionError("inconsistent PackageManager metadata must fail closed")
    } catch (expected: IllegalStateException) {
      assertTrue(expected.message!!.contains("manifest=com.example.app:remote"))
      assertTrue(expected.message!!.contains("PackageManager=com.example.app"))
    }
  }

  @Test
  fun processNameFromManifestIsComparedToCurrentProcessExactly() {
    val info = ActivityInfo().apply {
      name = "com.example.app.SecondaryActivity"
      packageName = "com.example.app"
      processName = "com.example.app:remote"
    }
    try {
      ensure(info, "com.example.app:other")
      throw AssertionError("a different process must not construct this Activity")
    } catch (expected: UnsupportedOperationException) {
      assertEquals(true, expected.message!!.contains("com.example.app:remote"))
    }
  }
}
