package dev.apksim.composeapp

import android.app.Application
import android.content.Intent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** stopService must be delivered to the child JVM that owns the started Service instance. */
@RunWith(AndroidJUnit4::class)
class StartedServiceProcessStopTest {
  private fun startBackgroundWork(app: Application): Any {
    // Match Host.run's startup ordering: establish the persistent app data slot before
    // LocalProviderProcesses derives the shared slot name and creates child endpoints.
    Class.forName("dev.apksim.Host")
      .getDeclaredMethod("usePersistentDataDir", Application::class.java)
      .apply { isAccessible = true }
      .invoke(null, app)
    val processes = Class.forName("dev.apksim.LocalProviderProcesses")
    processes.getDeclaredMethod("install", Application::class.java).apply { isAccessible = true }
      .invoke(null, app)
    val type = Class.forName("dev.apksim.BackgroundWork")
    return type.getDeclaredConstructor(Application::class.java).apply { isAccessible = true }.newInstance(app)
  }

  private fun tick(work: Any) {
    work.javaClass.getDeclaredMethod("tick").apply { isAccessible = true }.invoke(work)
  }

  private fun ensureOtherProcessReady() {
    // Start the real child Host before enqueueing Service work. This separates process bootstrap
    // failures from Binder dispatch / Service lifecycle failures.
    val processes = Class.forName("dev.apksim.LocalProviderProcesses")
    processes.getDeclaredMethod("ensureReady", String::class.java)
      .apply { isAccessible = true }
      .invoke(null, "dev.apksim.composeapp:other")
  }

  private fun closeBackgroundWork() {
    Class.forName("dev.apksim.LocalProviderProcesses")
      .getDeclaredMethod("close").apply { isAccessible = true }.invoke(null)
  }

  @Test
  fun startedServiceStartIdsIncreaseAndStopDestroysTheChildInstance() {
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    val app = context.applicationContext as Application
    val work = startBackgroundWork(app)
    try {
      ensureOtherProcessReady()
      val hostDataDir = Class.forName("dev.apksim.Host").getDeclaredMethod("dataDir")
        .apply { isAccessible = true }.invoke(null) as java.nio.file.Path
      val started = hostDataDir.resolve("files/other-process-service-started").toFile()
      val stopped = hostDataDir.resolve("files/other-process-service-stopped").toFile()
      started.delete()
      stopped.delete()
      val first = Intent(context, OtherProcessStartedService::class.java).putExtra("marker", "first")
      val second = Intent(context, OtherProcessStartedService::class.java).putExtra("marker", "second")
      assertTrue(context.startService(first) != null)
      assertTrue(context.startService(second) != null)
      tick(work)
      waitFor("both child start callbacks", { "started=${describe(started)}; targetFilesDir=${context.filesDir.absolutePath}; hostDataDir=${hostDataDir}; childLogs=${childProcessLogs()}" }) {
        started.isFile && started.readLines().containsAll(listOf("first|1", "second|2"))
      }
      // Robolectric removes the consumed start request from its startedServices list, so its
      // stopService boolean is not Android's system-server "was running" result. The stop
      // request is still queued and must be delivered to the child-owned Service instance.
      context.stopService(first)
      tick(work)
      waitFor("child Service onDestroy", { "stopped=${describe(stopped)}; childLogs=${childProcessLogs()}" }) {
        stopped.isFile && stopped.readText() == "destroyed"
      }
    } finally {
      closeBackgroundWork()
    }
  }

  @Test
  fun startIdsAreIndependentForDifferentServiceInstancesInTheSameChildProcess() {
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    val app = context.applicationContext as Application
    val work = startBackgroundWork(app)
    try {
      ensureOtherProcessReady()
      val hostDataDir = Class.forName("dev.apksim.Host").getDeclaredMethod("dataDir")
        .apply { isAccessible = true }.invoke(null) as java.nio.file.Path
      val firstMarker = hostDataDir.resolve("files/other-process-service-started").toFile()
      val secondMarker = hostDataDir.resolve("files/other-process-second-service-started").toFile()
      firstMarker.delete()
      secondMarker.delete()

      assertTrue(context.startService(Intent(context, OtherProcessStartedService::class.java)
        .putExtra("marker", "first-instance")) != null)
      assertTrue(context.startService(Intent(context, OtherProcessSecondStartedService::class.java)) != null)
      tick(work)

      waitFor("both child Service instances to receive their first start", {
        "first=${describe(firstMarker)}; second=${describe(secondMarker)}; childLogs=${childProcessLogs()}"
      }) {
        firstMarker.isFile && firstMarker.readLines().contains("first-instance|1")
          && secondMarker.isFile && secondMarker.readText().trim() == "1"
      }
      assertEquals("each Service instance must begin with startId 1",
        "first-instance|1", firstMarker.readLines().last())
      assertEquals("a different Service instance must have its own startId sequence",
        "1", secondMarker.readText().trim())
    } finally {
      closeBackgroundWork()
    }
  }

  private fun describe(file: File): String =
    if (file.isFile) file.readText() else "<missing>"

  private fun childProcessLogs(): String = try {
    val cacheRoot = File(System.getProperty("apksim.cacheRoot"))
    val host = Class.forName("dev.apksim.Host")
    val dataDir = host.getDeclaredMethod("dataDir").apply { isAccessible = true }.invoke(null) as java.nio.file.Path
    val slot = dataDir.fileName.toString()
    val logs = File(cacheRoot, "work/provider-processes/dev.apksim.composeapp/$slot")
    logs.listFiles()?.filter { it.isFile && it.extension == "log" }
      ?.joinToString("\\n") { "${it.name}: ${it.readText().takeLast(4000)}" }
      ?: "<no child process logs at ${logs.absolutePath}>"
  } catch (failure: Exception) {
    "<unable to read child process logs: $failure>"
  }

  private fun waitFor(description: String, diagnostics: () -> String, condition: () -> Boolean) {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    // ARM64 QEMU is substantially slower than the native x86_64 runner; child process
    // bootstrap and Binder-to-main-loop dispatch must have a realistic but bounded budget.
    repeat(1000) {
      instrumentation.waitForIdleSync()
      if (condition()) return
      Thread.sleep(20)
    }
    assertTrue("timed out waiting for " + description + "; " + diagnostics(), condition())
  }
}
