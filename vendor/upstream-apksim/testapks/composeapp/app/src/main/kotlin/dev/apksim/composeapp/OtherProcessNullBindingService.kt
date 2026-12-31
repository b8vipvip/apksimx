package dev.apksim.composeapp

import android.app.Service
import android.content.Intent
import android.os.IBinder
import java.io.File

/** A :other process Service that deliberately returns null from onBind for callback parity tests. */
class OtherProcessNullBindingService : Service() {
  override fun onBind(intent: Intent?): IBinder? {
    File(filesDir, "other-process-null-binding-bound").writeText("bound")
    return null
  }

  override fun onUnbind(intent: Intent?): Boolean {
    File(filesDir, "other-process-null-binding-unbound").writeText("unbound")
    return false
  }

  override fun onDestroy() {
    File(filesDir, "other-process-null-binding-destroyed").writeText("destroyed")
    super.onDestroy()
  }
}
