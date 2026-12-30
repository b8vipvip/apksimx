package dev.apksim.composeapp

import android.app.Service
import android.content.Intent
import android.os.IBinder
import java.io.File

/** Started-Service fixture sharing the real :other child JVM used by provider bootstrap tests. */
class OtherProcessStartedService : Service() {
  override fun onBind(intent: Intent?): IBinder? = null

  override fun onDestroy() {
    System.err.println("[test-service] onDestroy process=" + android.os.Process.myPid() + " filesDir=" + filesDir.absolutePath)
    File(filesDir, "other-process-service-stopped").writeText("destroyed")
    super.onDestroy()
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    System.err.println("[test-service] onStartCommand process=" + android.os.Process.myPid() + " startId=" + startId + " filesDir=" + filesDir.absolutePath)
    File(filesDir, "other-process-service-started").appendText(
      "${intent?.getStringExtra("marker") ?: "missing"}|$startId\n"
    )
    return START_NOT_STICKY
  }
}
