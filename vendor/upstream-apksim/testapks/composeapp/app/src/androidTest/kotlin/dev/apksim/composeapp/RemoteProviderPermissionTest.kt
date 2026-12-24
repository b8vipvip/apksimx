package dev.apksim.composeapp

import android.content.pm.ProviderInfo
import android.net.Uri
import android.os.PatternMatcher
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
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
  @Test
  fun uriGrantPatternsAllowOnlyMatchingPathsUnlessProviderAllowsAll() {
    val info = ProviderInfo().apply {
      packageName = "dev.apksim.composeapp"
      authority = "dev.apksim.composeapp.grant-pattern-test"
      grantUriPermissions = false
      uriPermissionPatterns = arrayOf(
        PatternMatcher("/shared", PatternMatcher.PATTERN_PREFIX),
        PatternMatcher("/exact/item", PatternMatcher.PATTERN_LITERAL),
      )
    }
    val grantable = Class.forName("dev.apksim.RemoteProviders")
      .getDeclaredMethod("grantable", ProviderInfo::class.java, Uri::class.java)
      .apply { isAccessible = true }
    fun allowed(path: String): Boolean =
      grantable.invoke(null, info, Uri.parse("content://${info.authority}$path")) as Boolean

    assertTrue("matching prefix grant path must be grantable", allowed("/shared/item"))
    assertTrue("matching literal grant path must be grantable", allowed("/exact/item"))
    assertFalse("literal grant path must not cover descendants", allowed("/exact/item/child"))
    assertFalse("unlisted provider path must not be grantable", allowed("/private/item"))

    info.grantUriPermissions = true
    assertTrue("provider-wide grant permission allows all paths", allowed("/private/item"))
  }

}
