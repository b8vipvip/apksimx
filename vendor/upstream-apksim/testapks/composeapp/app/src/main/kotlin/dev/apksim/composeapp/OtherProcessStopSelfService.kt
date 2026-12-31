package dev.apksim.composeapp

import android.app.Service
import android.content.Intent
import android.os.IBinder
import java.io.File

/** Exercises Android's startId-aware stopSelfResult behavior in the manifest-owned child process. */
class OtherProcessStopSelfService : Service() {
  override fun onBind(intent: Intent?): IBinder? = null

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    File(filesDir, "other-process-stopself-starts").appendText("$startId\n")
    when (intent?.getStringExtra("action")) {
      "stop-stale" -> {
        val stopped = stopSelfResult(startId - 1)
        File(filesDir, "other-process-stopself-results").appendText("$stopped\n")
      }
      "stop-current" -> {
        val stopped = stopSelfResult(startId)
        File(filesDir, "other-process-stopself-results").appendText("$stopped\n")
      }
    }
    return START_NOT_STICKY
  }

  override fun onDestroy() {
    File(filesDir, "other-process-stopself-destroyed").writeText("destroyed")
    super.onDestroy()
  }
}
