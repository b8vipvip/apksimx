package dev.apksim.composeapp

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.content.pm.ProviderInfo
import android.database.ContentObserver
import android.net.Uri
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** A provider can be observed by more than one caller process at the same time. */
class RemoteProviderObserverTest {
  @Test
  fun oneProviderNotificationFansOutToEveryLiveCallerCallback() {
    val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    val provider = object : ContentProvider() {
      override fun onCreate(): Boolean = true
      override fun query(uri: Uri, projection: Array<String>?, selection: String?, selectionArgs: Array<String>?, sortOrder: String?): Cursor? = null
      override fun getType(uri: Uri): String? = null
      override fun insert(uri: Uri, values: ContentValues?): Uri? = null
      override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?): Int = 0
      override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<String>?): Int = 0
    }
    val authority = "${context.packageName}.observer-fanout-test"
    val info = ProviderInfo().apply {
      name = provider.javaClass.name
      packageName = context.packageName
      applicationInfo = context.applicationInfo
      processName = context.packageName
      this.authority = authority
      exported = false
    }
    provider.attachInfo(context, info)

    val stubType = Class.forName("dev.apksim.RemoteProviders\$Stub")
    val constructor = stubType.getDeclaredConstructor(android.content.ContentProvider::class.java, ProviderInfo::class.java)
      .apply { isAccessible = true }
    val stub = constructor.newInstance(provider, info)
    val install = stubType.getDeclaredMethod("installNotificationCallback", IBinder::class.java).apply { isAccessible = true }
    val remove = stubType.getDeclaredMethod("removeNotificationCallback", IBinder::class.java).apply { isAccessible = true }
    val firstNotified = CountDownLatch(1)
    val secondNotified = CountDownLatch(1)
    fun callback(latch: CountDownLatch) = object : Binder() {
      override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code == IBinder.INTERFACE_TRANSACTION) {
          reply?.writeString("dev.apksim.IRemoteProviderObserver")
          return true
        }
        if (code != 1) return super.onTransact(code, data, reply, flags)
        data.enforceInterface("dev.apksim.IRemoteProviderObserver")
        data.readString()
        data.readInt()
        latch.countDown()
        return true
      }
    }
    val first = callback(firstNotified)
    val second = callback(secondNotified)
    try {
      install.invoke(stub, first)
      install.invoke(stub, second)
      val changed = Uri.parse("content://$authority/items/1")
      context.contentResolver.notifyChange(changed, null, 0)
      assertTrue("first caller callback must remain registered", firstNotified.await(5, TimeUnit.SECONDS))
      assertTrue("second caller callback must receive the same notification", secondNotified.await(5, TimeUnit.SECONDS))
    } finally {
      remove.invoke(stub, first)
      remove.invoke(stub, second)
      provider.shutdown()
    }
  }
}
