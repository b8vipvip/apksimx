package dev.apksim.composeapp

import java.nio.file.Files
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Verifies that the runtime can create and supervise a real OS child JVM (not Android component semantics yet). */
class ChildJvmLauncherTest {
  @Test
  fun startsDistinctJvmWithExplicitProcessIdentityAndReapsIt() {
    val launcherType = Class.forName("dev.apksim.ChildJvmLauncher")
    val launcher = launcherType.getDeclaredConstructor().newInstance()
    val log = Files.createTempFile("apksim-child-jvm-", ".log")
    try {
      val start = launcherType.getMethod(
        "start",
        String::class.java,
        String::class.java,
        java.util.List::class.java,
        java.nio.file.Path::class.java,
      )
      val managed = start.invoke(launcher, "com.example.app:remote", "dev.apksim.ChildJvmProbe", emptyList<String>(), log)
      val pid = managed.javaClass.getMethod("pid").invoke(managed) as Long
      assertNotEquals("child JVM must have a distinct OS PID", ProcessHandle.current().pid(), pid)
      val wait = managed.javaClass.getMethod("waitFor", Long::class.javaPrimitiveType, TimeUnit::class.java)
      assertTrue("child JVM should exit promptly", wait.invoke(managed, 10L, TimeUnit.SECONDS) as Boolean)
      val output = Files.readString(log)
      assertTrue(output, output.contains("pid=$pid"))
      assertTrue(output, output.contains("processName=com.example.app:remote"))
      assertTrue(output, output.contains("child=true"))
      assertFalse(managed.javaClass.getMethod("isAlive").invoke(managed) as Boolean)
    } finally {
      Files.deleteIfExists(log)
    }
  }

  @Test
  fun rejectsDuplicateLiveProcessName() {
    val launcherType = Class.forName("dev.apksim.ChildJvmLauncher")
    val launcher = launcherType.getDeclaredConstructor().newInstance()
    val start = launcherType.getMethod(
      "start",
      String::class.java,
      String::class.java,
      java.util.List::class.java,
      java.nio.file.Path::class.java,
    )
    val log = Files.createTempFile("apksim-child-jvm-live-", ".log")
    try {
      val managed = start.invoke(launcher, "com.example.app:remote", "dev.apksim.ChildJvmProbe", listOf("sleep"), log)
      try {
        start.invoke(launcher, "com.example.app:remote", "dev.apksim.ChildJvmProbe", emptyList<String>(), log)
        throw AssertionError("duplicate process name should be rejected")
      } catch (expected: java.lang.reflect.InvocationTargetException) {
        assertTrue(expected.cause is IllegalStateException)
      } finally {
        managed.javaClass.getMethod("destroyForcibly").invoke(managed)
      }
    } finally {
      Files.deleteIfExists(log)
    }
  }
  @Test
  fun closingLauncherStopsOwnedChildrenAndRejectsNewLaunches() {
    val type = Class.forName("dev.apksim.ChildJvmLauncher")
    val launcher = type.getDeclaredConstructor().newInstance() as AutoCloseable
    val start = type.getMethod("start", String::class.java, String::class.java,
      java.util.List::class.java, java.nio.file.Path::class.java)
    val log = Files.createTempFile("apksim-child-close-", ".log")
    try {
      val child = start.invoke(launcher, "com.example.app:remote", "dev.apksim.ChildJvmProbe", listOf("sleep"), log)
      launcher.close()
      assertFalse("close must not return while an owned child is alive", child.javaClass.getMethod("isAlive").invoke(child) as Boolean)
      val wait = child.javaClass.getMethod("waitFor", Long::class.javaPrimitiveType, TimeUnit::class.java)
      assertTrue(wait.invoke(child, 10L, TimeUnit.SECONDS) as Boolean)
      try {
        start.invoke(launcher, "com.example.app:remote", "dev.apksim.ChildJvmProbe", emptyList<String>(), log)
        throw AssertionError("closed launcher accepted a new child")
      } catch (expected: java.lang.reflect.InvocationTargetException) {
        assertTrue(expected.cause is IllegalStateException)
      }
    } finally {
      launcher.close()
      Files.deleteIfExists(log)
    }
  }
}
