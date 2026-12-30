package dev.apksim.composeapp

import android.app.Application
import android.content.Intent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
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

  private fun closeBackgroundWork() {
    Class.forName("dev.apksim.LocalProviderProcesses")
      .getDeclaredMethod("close").apply { isAccessible = true }.invoke(null)
  }

  @Test
  fun stopServiceDestroysTheServiceInItsDeclaredChildProcess() {
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    val app = context.applicationContext as Application
    val work = startBackgroundWork(app)
    try {
      val started = File(context.filesDir, "other-process-service-started")
      val stopped = File(context.filesDir, "other-process-service-stopped")
      started.delete()
      stopped.delete()
      val intent = Intent(context, OtherProcessStartedService::class.java).putExtra("marker", "stop-test")
      assertTrue(context.startService(intent) != null)
      tick(work)
      waitFor { started.isFile && started.readText().startsWith("stop-test|") }
      assertTrue(context.stopService(intent))
      tick(work)
      waitFor { stopped.isFile && stopped.readText() == "destroyed" }
    } finally {
      closeBackgroundWork()
    }
  }

  @Test
  fun startIdsIncreasePerServiceAndStopTargetsTheOwningChild() {
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    val app = context.applicationContext as Application
    val work = startBackgroundWork(app)
    try {
      val started = File(context.filesDir, "other-process-service-started")
      val stopped = File(context.filesDir, "other-process-service-stopped")
      started.delete()
      stopped.delete()
      val first = Intent(context, OtherProcessStartedService::class.java).putExtra("marker", "first")
      val second = Intent(context, OtherProcessStartedService::class.java).putExtra("marker", "second")
      assertTrue(context.startService(first) != null)
      assertTrue(context.startService(second) != null)
      tick(work)
      waitFor {
        started.isFile && started.readLines().containsAll(listOf("first|1", "second|2"))
      }
      assertTrue(context.stopService(first))
      tick(work)
      waitFor { stopped.isFile && stopped.readText() == "destroyed" }
    } finally {
      closeBackgroundWork()
    }
  }

  private fun waitFor(condition: () -> Boolean) {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    repeat(150) {
      instrumentation.waitForIdleSync()
      if (condition()) return
      Thread.sleep(20)
    }
    assertTrue("timed out waiting for child Service lifecycle marker", condition())
  }
}
