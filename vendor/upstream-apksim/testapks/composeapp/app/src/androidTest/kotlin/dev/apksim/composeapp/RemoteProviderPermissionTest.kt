package dev.apksim.composeapp

import android.Manifest
import android.content.pm.PathPermission
import android.content.pm.ProviderInfo
import android.os.PatternMatcher
import android.net.Uri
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
  fun pathPermissionsOverrideProviderPermissionsOnlyForMatchingPaths() {
    val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    val provider = OtherProcessProvider()
    val info = ProviderInfo().apply {
      name = OtherProcessProvider::class.java.name
      packageName = context.packageName
      applicationInfo = context.applicationInfo
      processName = context.packageName
      authority = "${context.packageName}.path-permission-test"
      exported = true
      readPermission = "${context.packageName}.permission.BASE_READ"
      writePermission = "${context.packageName}.permission.BASE_WRITE"
      pathPermissions = arrayOf(
        PathPermission("/private", PatternMatcher.PATTERN_PREFIX,
          "${context.packageName}.permission.PATH_READ",
          "${context.packageName}.permission.PATH_WRITE"),
      )
    }
    provider.attachInfo(context, info)
    val stubType = Class.forName("dev.apksim.RemoteProviders\$Stub")
    val constructor = stubType.getDeclaredConstructor(android.content.ContentProvider::class.java, ProviderInfo::class.java)
      .apply { isAccessible = true }
    val stub = constructor.newInstance(provider, info)
    val check = stubType.getDeclaredMethod("check", String::class.java, Uri::class.java, java.lang.Boolean.TYPE)
      .apply { isAccessible = true }
    val caller = "com.example.unprivileged.caller"

    fun denied(uri: Uri, write: Boolean, expectedPermission: String) {
      val failure = try {
        check.invoke(stub, caller, uri, write)
        throw AssertionError("operation unexpectedly bypassed $expectedPermission")
      } catch (e: InvocationTargetException) {
        e.targetException
      }
      assertTrue("missing $expectedPermission must be rejected", failure is SecurityException)
      assertTrue("denial must identify effective permission $expectedPermission",
        failure.message?.contains(expectedPermission) == true)
    }

    try {
      val privateUri = Uri.parse("content://${info.authority}/private/item")
      denied(privateUri, false, "${context.packageName}.permission.PATH_READ")
      denied(privateUri, true, "${context.packageName}.permission.PATH_WRITE")
      val publicUri = Uri.parse("content://${info.authority}/public/item")
      denied(publicUri, false, "${context.packageName}.permission.BASE_READ")
      denied(publicUri, true, "${context.packageName}.permission.BASE_WRITE")

      // A path permission with only a read override must retain the provider write default.
      info.pathPermissions = arrayOf(
        PathPermission("/read-only", PatternMatcher.PATTERN_PREFIX,
          "${context.packageName}.permission.READ_ONLY", null),
      )
      val readOnlyUri = Uri.parse("content://${info.authority}/read-only/item")
      denied(readOnlyUri, false, "${context.packageName}.permission.READ_ONLY")
      denied(readOnlyUri, true, "${context.packageName}.permission.BASE_WRITE")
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

  @Test
  fun aDeclaredSignaturePermissionRequiresTheDefiningPackagesSigner() {
    val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    val caller = context.packageName
    val peerType = Class.forName("dev.apksim.SystemLink\$Peer")
    val peer = peerType.declaredConstructors.single().apply { isAccessible = true }.newInstance(
      caller, context.applicationInfo.sourceDir, "", emptyList<Any>(), emptyList<Any>(), emptyList<String>(),
      emptyList<Any>(), listOf(Manifest.permission.WRITE_SECURE_SETTINGS),
    )
    val peersField = Class.forName("dev.apksim.SystemLink").getDeclaredField("PEERS").apply { isAccessible = true }
    @Suppress("UNCHECKED_CAST")
    val peers = peersField.get(null) as MutableMap<String, Any>
    val previous = peers.put(caller, peer)
    try {
      val permission = context.packageManager.getPermissionInfo(Manifest.permission.WRITE_SECURE_SETTINGS, 0)
      assertTrue("fixture must exercise a platform signature permission",
        (permission.protectionLevel and android.content.pm.PermissionInfo.PROTECTION_MASK_BASE)
          == android.content.pm.PermissionInfo.PROTECTION_SIGNATURE)
      val holds = Class.forName("dev.apksim.RemoteProviders").getDeclaredMethod(
        "holds", android.content.Context::class.java, String::class.java, String::class.java,
      ).apply { isAccessible = true }
      assertFalse(
        "the app's real APK signer must not satisfy Android's signature-only permission",
        holds.invoke(null, context, caller, Manifest.permission.WRITE_SECURE_SETTINGS) as Boolean,
      )
    } finally {
      if (previous == null) peers.remove(caller) else peers[caller] = previous
    }
  }
  @Test
  fun aCallerWithTheDefiningPackagesSignerCanHoldSignaturePermission() {
    val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    val caller = context.packageName
    val permissionName = "$caller.permission.SIGNATURE_TEST"
    val peerType = Class.forName("dev.apksim.SystemLink\$Peer")
    val peer = peerType.declaredConstructors.single().apply { isAccessible = true }.newInstance(
      caller, context.applicationInfo.sourceDir, "", emptyList<Any>(), emptyList<Any>(), emptyList<String>(),
      emptyList<Any>(), listOf(permissionName),
    )
    val peersField = Class.forName("dev.apksim.SystemLink").getDeclaredField("PEERS").apply { isAccessible = true }
    @Suppress("UNCHECKED_CAST")
    val peers = peersField.get(null) as MutableMap<String, Any>
    val previous = peers.put(caller, peer)
    try {
      val permission = context.packageManager.getPermissionInfo(permissionName, 0)
      assertTrue("fixture permission must be signature protected",
        (permission.protectionLevel and android.content.pm.PermissionInfo.PROTECTION_MASK_BASE)
          == android.content.pm.PermissionInfo.PROTECTION_SIGNATURE)
      val holds = Class.forName("dev.apksim.RemoteProviders").getDeclaredMethod(
        "holds", android.content.Context::class.java, String::class.java, String::class.java,
      ).apply { isAccessible = true }
      assertTrue(
        "the caller APK signed by the permission owner must satisfy the signature permission",
        holds.invoke(null, context, caller, permissionName) as Boolean,
      )
    } finally {
      if (previous == null) peers.remove(caller) else peers[caller] = previous
    }
  }

}
