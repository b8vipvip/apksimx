package dev.apksim.composeapp

import android.app.Service
import android.content.Intent
import android.os.IBinder

/** Test fixture: declared in :apksim_remote_test to exercise same-APK process ownership. */
class SecondaryProcessService : Service() {
  override fun onBind(intent: Intent?): IBinder? = null
}
