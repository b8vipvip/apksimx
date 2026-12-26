package dev.apksim.composeapp

import android.content.pm.PackageInfo
import android.content.pm.PathPermission
import android.content.pm.Signature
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
  fun signaturePermissionRejectsDifferentOrMissingSignerCertificates() {
    val compare = Class.forName("dev.apksim.RemoteProviders").getDeclaredMethod(
      "sameSigningCertificates", PackageInfo::class.java, PackageInfo::class.java,
    ).apply { isAccessible = true }
    fun packageWithSigner(bytes: ByteArray) = PackageInfo().apply {
      signatures = arrayOf(Signature(bytes))
    }
    val owner = packageWithSigner(byteArrayOf(1, 2, 3, 4))
    val differentCaller = packageWithSigner(byteArrayOf(4, 3, 2, 1))
    assertFalse(
      "a different APK signing certificate must not satisfy a signature permission",
      compare.invoke(null, owner, differentCaller) as Boolean,
    )
    assertFalse(
      "missing signer metadata must fail closed",
      compare.invoke(null, PackageInfo(), PackageInfo()) as Boolean,
    )
  }

  @Test
  fun matchingSigningCertificatesSatisfySignaturePermissionComparison() {
    val compare = Class.forName("dev.apksim.RemoteProviders").getDeclaredMethod(
      "sameSigningCertificates", PackageInfo::class.java, PackageInfo::class.java,
    ).apply { isAccessible = true }
    fun packageWithSigner(bytes: ByteArray) = PackageInfo().apply {
      signatures = arrayOf(Signature(bytes))
    }
    val owner = packageWithSigner(byteArrayOf(1, 2, 3, 4))
    val caller = packageWithSigner(byteArrayOf(1, 2, 3, 4))
    assertTrue(
      "a caller APK with the defining package's signer must pass the signature comparison",
      compare.invoke(null, owner, caller) as Boolean,
    )
  }


  @Test
  fun prefixUriGrantsRespectSchemeAuthorityAndEncodedPathBoundaries() {
    val remoteType = Class.forName("dev.apksim.RemoteProviders")
    val grantType = remoteType.declaredClasses.single { it.simpleName == "Grant" }
    val constructor = grantType.getDeclaredConstructor(
      String::class.java, Uri::class.java, Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType,
    ).apply { isAccessible = true }
    val base = Uri.parse("content://dev.apksim.composeapp.grants/shared")
    val grant = constructor.newInstance(
      "com.example.receiver", base, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION, true,
    )
    val covers = grantType.getDeclaredMethod("covers", Uri::class.java).apply { isAccessible = true }

    fun covered(value: String): Boolean = covers.invoke(grant, Uri.parse(value)) as Boolean

    assertTrue(covered("content://dev.apksim.composeapp.grants/shared"))
    assertTrue(covered("content://dev.apksim.composeapp.grants/shared/child/item"))
    assertFalse(covered("content://dev.apksim.composeapp.grants/sharedish/item"))
    assertFalse(covered("content://other.package.grants/shared/child"))
    assertFalse(covered("https://dev.apksim.composeapp.grants/shared/child"))
    assertFalse(covered("content://dev.apksim.composeapp.grants/shared%2Fchild"))

    val exact = constructor.newInstance(
      "com.example.receiver", base, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION, false,
    )
    assertFalse(covers.invoke(exact, Uri.parse("content://dev.apksim.composeapp.grants/shared/child")) as Boolean)
  }

  @Test
  fun revokingOneUriGrantModePreservesTheOtherModeAndOtherPackages() {
    val remoteType = Class.forName("dev.apksim.RemoteProviders")
    val grantType = remoteType.declaredClasses.single { it.simpleName == "Grant" }
    val constructor = grantType.getDeclaredConstructor(
      String::class.java, Uri::class.java, Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType,
    ).apply { isAccessible = true }
    val grantsField = remoteType.getDeclaredField("grants").apply { isAccessible = true }
    @Suppress("UNCHECKED_CAST")
    val grants = grantsField.get(null) as MutableList<Any>
    val previous = grants.toList()
    val uri = Uri.parse("content://dev.apksim.composeapp.grant-revoke/item")
    val receiver = "com.example.receiver"
    val read = android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
    val write = android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    val both = constructor.newInstance(receiver, uri, read or write, true)
    val granted = remoteType.getDeclaredMethod(
      "granted", List::class.java, String::class.java, Uri::class.java, Int::class.javaPrimitiveType,
    ).apply { isAccessible = true }
    val revoke = remoteType.getDeclaredMethod(
      "revoke", android.content.Context::class.java, String::class.java, Uri::class.java, Int::class.javaPrimitiveType,
    ).apply { isAccessible = true }

    try {
      grants.clear()
      grants.add(both)
      revoke.invoke(null, null, "com.example.other", uri, read)
      assertTrue(granted.invoke(null, grants, receiver, uri, read) as Boolean)
      assertTrue(granted.invoke(null, grants, receiver, uri, write) as Boolean)

      revoke.invoke(null, null, receiver, uri, read)
      assertFalse(granted.invoke(null, grants, receiver, uri, read) as Boolean)
      assertTrue("write grant must survive a read-only revoke", granted.invoke(null, grants, receiver, uri, write) as Boolean)
      assertFalse("a revoked read grant must not be recreated by the remaining write grant",
        granted.invoke(null, grants, receiver, uri, read or write) as Boolean)
    } finally {
      grants.clear()
      grants.addAll(previous)
    }
  }



  @Test
  fun revokeDescendantsUsesAuthorityAndPathSegmentBoundaries() {
    val remoteType = Class.forName("dev.apksim.RemoteProviders")
    val grantType = remoteType.declaredClasses.single { it.simpleName == "Grant" }
    val constructor = grantType.getDeclaredConstructor(
      String::class.java, Uri::class.java, Int::class.javaPrimitiveType, Boolean::class.javaPrimitiveType,
    ).apply { isAccessible = true }
    val grantsField = remoteType.getDeclaredField("grants").apply { isAccessible = true }
    @Suppress("UNCHECKED_CAST")
    val grants = grantsField.get(null) as MutableList<Any>
    val previous = grants.toList()
    val receiver = "com.example.receiver"
    val other = "com.example.other"
    val read = android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
    val base = Uri.parse("content://dev.apksim.composeapp.revoke-boundary/shared")
    val child = Uri.parse("content://dev.apksim.composeapp.revoke-boundary/shared/child/item")
    val sibling = Uri.parse("content://dev.apksim.composeapp.revoke-boundary/sharedish/item")
    val foreign = Uri.parse("content://other.authority/revoke-boundary/shared/child")
    val revoke = remoteType.getDeclaredMethod(
      "revoke", android.content.Context::class.java, String::class.java, Uri::class.java, Int::class.javaPrimitiveType,
    ).apply { isAccessible = true }
    val granted = remoteType.getDeclaredMethod(
      "granted", List::class.java, String::class.java, Uri::class.java, Int::class.javaPrimitiveType,
    ).apply { isAccessible = true }

    try {
      grants.clear()
      grants.add(constructor.newInstance(receiver, child, read, false))
      grants.add(constructor.newInstance(receiver, sibling, read, false))
      grants.add(constructor.newInstance(receiver, foreign, read, false))
      grants.add(constructor.newInstance(other, child, read, false))

      revoke.invoke(null, null, receiver, base, read)

      assertFalse("same-authority descendant grant must be revoked",
        granted.invoke(null, grants, receiver, child, read) as Boolean)
      assertTrue("a sibling path must not be revoked",
        granted.invoke(null, grants, receiver, sibling, read) as Boolean)
      assertTrue("a different authority must not be revoked",
        granted.invoke(null, grants, receiver, foreign, read) as Boolean)
      assertTrue("another package's grant must remain",
        granted.invoke(null, grants, other, child, read) as Boolean)
    } finally {
      grants.clear()
      grants.addAll(previous)
    }
  }

}
