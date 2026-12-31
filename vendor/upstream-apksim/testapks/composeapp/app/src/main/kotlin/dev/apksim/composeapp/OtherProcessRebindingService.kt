package dev.apksim.composeapp

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import java.io.File

/** Keeps its :other process instance alive across one client's unbind so a later bind must call onRebind. */
class OtherProcessRebindingService : Service() {
  private val binder = Binder()

  override fun onCreate() {
    events("create")
  }

  override fun onBind(intent: Intent?): IBinder {
    val action = intent?.action ?: "none"
    events("bind:$action")
    return binder
  }

  override fun onUnbind(intent: Intent?): Boolean {
    val action = intent?.action ?: "none"
    events("unbind:$action")
    return true
  }

  override fun onRebind(intent: Intent?) {
    val action = intent?.action ?: "none"
    events("rebind:$action")
  }

  override fun onDestroy() {
    events("destroy")
    super.onDestroy()
  }

  private fun events(event: String) {
    File(filesDir, "other-process-rebind-events").let { file ->
      file.appendText("$event\n")
    }
  }
}
