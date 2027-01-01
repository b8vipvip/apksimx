package dev.apksim.composeapp

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import java.io.File

/** Manifest-owned :other-process service used to verify a Binder really crosses the child JVM boundary. */
class OtherProcessBoundService : Service() {
  private val binder = object : Binder() {
    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
      if (code != IBinder.FIRST_CALL_TRANSACTION || reply == null) return super.onTransact(code, data, reply, flags)
      reply.writeNoException()
      reply.writeString("child-bound-service-pong")
      return true
    }
  }

  override fun onCreate() {
    File(filesDir, "other-process-bound-service-created-count").appendText("created\n")
    super.onCreate()
  }

  override fun onBind(intent: Intent?): IBinder {
    File(filesDir, "other-process-bound-service-bound").writeText("bound")
    return binder
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    File(filesDir, "other-process-bound-service-started").appendText(
      "${intent?.getStringExtra("marker") ?: "missing"}|$startId\n"
    )
    val requestedMode = intent?.getIntExtra("requestedStartMode", START_STICKY) ?: START_STICKY
    File(filesDir, "other-process-bound-service-start-modes").appendText("$startId|$requestedMode\n")
    File(filesDir, "other-process-bound-service-start-flags").appendText("$startId|$flags\n")
    if (intent?.getBooleanExtra("stopSelfImmediately", false) == true) stopSelf()
    return requestedMode
  }

  override fun onUnbind(intent: Intent?): Boolean {
    File(filesDir, "other-process-bound-service-unbound").writeText("unbound")
    return false
  }

  override fun onDestroy() {
    File(filesDir, "other-process-bound-service-destroyed").writeText("destroyed")
    File(filesDir, "other-process-bound-service-destroy-count").appendText("destroyed\n")
    super.onDestroy()
  }
}
