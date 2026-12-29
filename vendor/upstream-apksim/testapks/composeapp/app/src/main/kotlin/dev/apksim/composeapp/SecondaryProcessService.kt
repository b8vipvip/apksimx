package dev.apksim.composeapp

import android.app.Service
import android.content.Intent
import android.os.IBinder
import java.io.File

/** Test fixture: declared in :apksim_remote_test to exercise same-APK process ownership. */
class SecondaryProcessService : Service() {
  override fun onBind(intent: Intent?): IBinder? = null

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    File(filesDir, "secondary-process-service-started").writeText(
      "${intent?.getStringExtra("marker") ?: "missing"}|$startId"
    )
    return START_NOT_STICKY
  }
}
