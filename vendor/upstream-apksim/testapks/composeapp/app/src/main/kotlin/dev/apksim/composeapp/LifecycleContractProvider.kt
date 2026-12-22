package dev.apksim.composeapp

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.Process

/**
 * Small in-app contract fixture for the Android ContentProvider attach/create/CRUD/call lifecycle.
 * It intentionally has no external dependencies so the same assertions run on APKSIM and Android.
 */
class LifecycleContractProvider : ContentProvider() {
  override fun attachInfo(context: Context, info: ProviderInfo) {
    attachedAuthority = info.authority
    attachedExported = info.exported
    super.attachInfo(context, info)
  }

  override fun onCreate(): Boolean {
    initializedPackage = context?.packageName
    createdPid = Process.myPid()
    val appContext = context
    filesDirAtCreate = appContext?.filesDir?.absolutePath
    cacheDirAtCreate = appContext?.cacheDir?.absolutePath
    externalFilesDirAtCreate = appContext?.getExternalFilesDir(null)?.absolutePath
    storageDirsReadyAtCreate =
      appContext != null &&
      appContext.filesDir.isDirectory &&
      appContext.cacheDir.isDirectory &&
      appContext.getExternalFilesDir(null)?.isDirectory == true
    return appContext != null
  }

  override fun query(
    uri: Uri,
    projection: Array<out String>?,
    selection: String?,
    selectionArgs: Array<out String>?,
    sortOrder: String?,
  ): Cursor {
    val cursor = MatrixCursor(arrayOf("value"))
    storedValue?.let { cursor.addRow(arrayOf(it)) }
    return cursor
  }

  override fun insert(uri: Uri, values: ContentValues?): Uri {
    storedValue = values?.getAsString("value")
    return Uri.withAppendedPath(uri, "1")
  }

  override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int {
    storedValue = values?.getAsString("value")
    return if (storedValue == null) 0 else 1
  }

  override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
    val existed = storedValue != null
    storedValue = null
    return if (existed) 1 else 0
  }

  override fun getType(uri: Uri): String = "vnd.android.cursor.item/vnd.apksim.lifecycle"

  override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
    check(method == "probe") { "Unknown lifecycle probe method: $method" }
    return Bundle().apply {
      putString("package", context?.packageName)
      putString("authority", attachedAuthority)
      putInt("pid", createdPid)
      putBoolean("created", createdPid > 0)
    }
  }

  companion object {
    @Volatile var attachedAuthority: String? = null
      private set
    @Volatile var attachedExported: Boolean? = null
      private set
    @Volatile var initializedPackage: String? = null
      private set
    @Volatile var createdPid: Int = -1
      private set
    @Volatile var filesDirAtCreate: String? = null
      private set
    @Volatile var cacheDirAtCreate: String? = null
      private set
    @Volatile var externalFilesDirAtCreate: String? = null
      private set
    @Volatile var storageDirsReadyAtCreate: Boolean = false
      private set
    @Volatile private var storedValue: String? = null
  }
}
