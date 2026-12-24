package dev.apksim.composeapp

import android.content.pm.ProviderInfo
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.InvocationTargetException

/** Permission checks at the remote ContentProvider transport boundary. */
class RemoteProviderPermissionTest {
  @Test
  fun readAndWriteOperationsRequireTheirDeclaredPermissions() {
    val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    val provider = OtherProcessProvider()
    val info = ProviderInfo().apply {
      name = OtherProcessProvider::class.java.name
      packageName = context.packageName
      applicationInfo = context.applicationInfo
      processName = context.packageName
      authority = "${context.packageName}.permission-check-test"
      exported = true
      readPermission = "${context.packageName}.permission.READ"
      writePermission = "${context.packageName}.permission.WRITE"
    }
    provider.attachInfo(context, info)
    val stubType = Class.forName("dev.apksim.RemoteProviders\$Stub")
    val constructor = stubType.getDeclaredConstructor(android.content.ContentProvider::class.java, ProviderInfo::class.java)
      .apply { isAccessible = true }
    val stub = constructor.newInstance(provider, info)
    val check = stubType.getDeclaredMethod("check", String::class.java, Uri::class.java, java.lang.Boolean.TYPE)
      .apply { isAccessible = true }
    val caller = "com.example.unprivileged.caller"
    val uri = Uri.parse("content://${info.authority}/private/item")

    fun denied(write: Boolean, permission: String) {
      val failure = try {
        check.invoke(stub, caller, uri, write)
        throw AssertionError("operation unexpectedly bypassed $permission")
      } catch (e: InvocationTargetException) {
        e.targetException
      }
      assertTrue("missing $permission must be rejected as SecurityException", failure is SecurityException)
      assertTrue("denial must identify $permission", failure.message?.contains(permission) == true)
    }

    try {
      denied(write = false, permission = info.readPermission)
      denied(write = true, permission = info.writePermission)
      info.readPermission = null
      info.writePermission = null
      // An exported provider without a declared permission remains accessible.
      check.invoke(stub, caller, uri, false)
      check.invoke(stub, caller, uri, true)
    } finally {
      provider.shutdown()
    }
  }
}
