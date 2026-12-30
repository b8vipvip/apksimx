package dev.apksim.composeapp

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
  @Test
  fun stopServiceDestroysTheServiceInItsDeclaredChildProcess() {
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    val started = File(context.filesDir, "other-process-service-started")
    val stopped = File(context.filesDir, "other-process-service-stopped")
    started.delete()
    stopped.delete()
    val intent = Intent(context, OtherProcessStartedService::class.java).putExtra("marker", "stop-test")
    assertTrue(context.startService(intent) != null)
    waitFor { started.isFile && started.readText().startsWith("stop-test|") }
    assertTrue(context.stopService(intent))
    waitFor { stopped.isFile && stopped.readText() == "destroyed" }
  }


  @Test
  fun startIdsIncreasePerServiceAndStopTargetsTheOwningChild() {
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    val started = File(context.filesDir, "other-process-service-started")
    val stopped = File(context.filesDir, "other-process-service-stopped")
    started.delete()
    stopped.delete()
    val first = Intent(context, OtherProcessStartedService::class.java).putExtra("marker", "first")
    val second = Intent(context, OtherProcessStartedService::class.java).putExtra("marker", "second")
    assertTrue(context.startService(first) != null)
    assertTrue(context.startService(second) != null)
    waitFor {
      started.isFile && started.readLines().containsAll(listOf("first|1", "second|2"))
    }
    assertTrue(context.stopService(first))
    waitFor { stopped.isFile && stopped.readText() == "destroyed" }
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
