package dev.apksim.composeapp

import android.app.Service
import android.content.Intent
import android.os.IBinder
import java.io.File

/** A second Service in the same child process; startId must be independent from sibling instances. */
class OtherProcessSecondStartedService : Service() {
  override fun onBind(intent: Intent?): IBinder? = null

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    File(filesDir, "other-process-second-service-started").appendText("$startId\n")
    return START_NOT_STICKY
  }
}
