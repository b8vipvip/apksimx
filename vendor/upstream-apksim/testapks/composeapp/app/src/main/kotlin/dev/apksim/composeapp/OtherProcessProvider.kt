package dev.apksim.composeapp

import android.content.ContentProvider
import android.content.ContentValues
import android.content.res.AssetFileDescriptor
import android.os.ParcelFileDescriptor
import java.io.FileNotFoundException
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.OperationCanceledException

/**
 * A provider declared with android:process=":other" in the manifest (issue 799). On a device its onCreate runs only
 * in that other process, never in the app's main process, even when the main process calls its authority.
 */
class OtherProcessProvider : ContentProvider() {
  override fun onCreate(): Boolean {
    created = true
    // The parent test process cannot observe this JVM's statics. Persist a process/PID marker
    // in the shared app data slot so the integration test can prove this provider ran here.
    context?.filesDir?.resolve("other-process-provider-ready")?.writeText(
      "${android.os.Process.myProcessName()}|${android.os.Process.myPid()}"
    )
    return true
  }

  private var value: String? = "ready"

  override fun query(uri: Uri, projection: Array<String>?, selection: String?, selectionArgs: Array<String>?, sortOrder: String?): Cursor {
    if (uri.lastPathSegment == "notifycursor") {
      return MatrixCursor(arrayOf("value")).apply {
        addRow(arrayOf("notify-cursor"))
        setNotificationUri(context!!.contentResolver, uri)
      }
    }
    if (uri.lastPathSegment == "paged") {
      return object : MatrixCursor(arrayOf("index", "label", "nullable", "payload", "ratio"), 257) {
        init {
          for (index in 0 until 257) {
            addRow(arrayOf<Any?>(
              index,
              "row-$index",
              if (index % 2 == 0) null else "value-$index",
              byteArrayOf(index.toByte(), (index + 1).toByte(), (index + 2).toByte()),
              index.toDouble() / 10.0,
            ))
          }
          setExtras(Bundle().apply { putString("cursor-extra", "preserved") })
        }

        override fun close() {
          super.close()
          context?.filesDir?.resolve("other-process-cursor-closed")?.writeText("closed")
        }
      }
    }
    return MatrixCursor(arrayOf("value", "pid", "process")).apply {
      val current = value
      if (current != null) addRow(arrayOf<Any?>(current, android.os.Process.myPid(), android.os.Process.myProcessName()))
    }
  }

  override fun query(
    uri: Uri,
    projection: Array<String>?,
    queryArgs: Bundle?,
    cancellationSignal: CancellationSignal?,
  ): Cursor {
    if (uri.lastPathSegment == "slow") {
      val started = context?.filesDir?.resolve("other-process-slow-query-started")
      val cancelled = context?.filesDir?.resolve("other-process-slow-query-cancelled")
      started?.writeText("started")
      try {
        while (true) {
          cancellationSignal?.throwIfCanceled()
          Thread.sleep(10)
        }
      } catch (e: OperationCanceledException) {
        cancelled?.writeText("cancelled")
        throw e
      } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
        throw OperationCanceledException("query thread interrupted")
      }
    }
    val sql = queryArgs ?: Bundle.EMPTY
    return query(
      uri,
      projection,
      sql.getString(android.content.ContentResolver.QUERY_ARG_SQL_SELECTION),
      sql.getStringArray(android.content.ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS),
      sql.getString(android.content.ContentResolver.QUERY_ARG_SQL_SORT_ORDER),
    )
  }

  override fun getType(uri: Uri): String = "vnd.android.cursor.item/vnd.apksim.process"

  override fun insert(uri: Uri, values: ContentValues?): Uri {
    value = values?.getAsString("value") ?: ""
    return uri.buildUpon().appendPath("1").build()
  }

  override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?): Int {
    if (value == null) return 0
    value = null
    return 1
  }

  override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<String>?): Int {
    if (value == null) return 0
    value = values?.getAsString("value") ?: ""
    return 1
  }
  override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
    context?.filesDir?.resolve("other-process-provider-call")?.writeText(
      "$method|${android.os.Process.myProcessName()}|${android.os.Process.myPid()}"
    )
    if (method == "notify") {
      val changed = Uri.parse(extras?.getString("uri") ?: ("content://" + context?.packageName + ".otherprocess"))
      val notifyFlags = extras?.getInt("flags", 0) ?: 0
      context?.contentResolver?.notifyChange(changed, null, notifyFlags)
    }
    return Bundle().apply {
      putInt("pid", android.os.Process.myPid())
      putString("process", android.os.Process.myProcessName())
    }
  }

  // Android's authority-aware call overload must receive the *requested* alias,
  // not the first authority declared in the manifest.
  override fun call(authority: String, method: String, arg: String?, extras: Bundle?): Bundle? {
    return call(method, arg, extras)?.apply { putString("authority", authority) }
  }

  override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
    val output = context?.filesDir?.resolve("other-process-open-file-${uri.lastPathSegment}.bin")
      ?: throw FileNotFoundException("child provider has no files directory")
    when (uri.lastPathSegment) {
      "large" -> output.writeBytes(ByteArray(2 * 1024 * 1024) { (it % 251).toByte() })
      "write" -> if (!output.exists()) output.writeText("old-content")
    }
    return ParcelFileDescriptor.open(output, ParcelFileDescriptor.parseMode(mode))
  }

  override fun openAssetFile(uri: Uri, mode: String): AssetFileDescriptor {
    if (uri.lastPathSegment != "slice") {
      return AssetFileDescriptor(openFile(uri, mode), 0, AssetFileDescriptor.UNKNOWN_LENGTH)
    }
    val output = context?.filesDir?.resolve("other-process-open-asset-slice.txt")
      ?: throw FileNotFoundException("child provider has no files directory")
    output.writeText("0123456789ABCDEFGHIJ")
    return AssetFileDescriptor(
      ParcelFileDescriptor.open(output, ParcelFileDescriptor.parseMode(mode)), 5, 9
    )
  }

  override fun openTypedAssetFile(uri: Uri, mimeTypeFilter: String, opts: Bundle?): AssetFileDescriptor {
    if (mimeTypeFilter != "text/plain") throw FileNotFoundException("unsupported MIME: $mimeTypeFilter")
    val output = context?.filesDir?.resolve("other-process-typed-asset.txt")
      ?: throw FileNotFoundException("child provider has no files directory")
    // Deliberately use a file-backed descriptor: payload bytes must not go into the Binder Parcel.
    output.writeText("typed-asset:$mimeTypeFilter:" + (opts?.getString("tag") ?: "none"))
    return AssetFileDescriptor(
      ParcelFileDescriptor.open(output, ParcelFileDescriptor.MODE_READ_ONLY), 0, output.length()
    )
  }

  companion object {
    @Volatile var created = false
  }
}
