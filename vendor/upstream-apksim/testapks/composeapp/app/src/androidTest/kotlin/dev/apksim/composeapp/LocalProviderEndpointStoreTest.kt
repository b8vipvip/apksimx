package dev.apksim.composeapp

import java.nio.file.Files
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Atomic and identity-bound endpoint publication contract shared by the parent and APK child processes. */
class LocalProviderEndpointStoreTest {
  @Test
  fun publishesAndReadsMultipleAuthoritiesForExactPackageAndProcess() {
    val root = Files.createTempDirectory("apksim-provider-endpoints-")
    try {
      val type = Class.forName("dev.apksim.LocalProviderEndpointStore")
      val endpointType = Class.forName("dev.apksim.LocalProviderEndpointStore\$Endpoint")
      val ctor = endpointType.getConstructor(String::class.java, Int::class.javaPrimitiveType)
      val entries = linkedMapOf(
        "com.example.app.settings" to ctor.newInstance("43121:0123456789abcdef", 7),
        "com.example.app.files" to ctor.newInstance("43121:0123456789abcdef", 8),
      )
      type.getMethod("publish", java.nio.file.Path::class.java, String::class.java,
        String::class.java, java.util.Map::class.java)
        .invoke(null, root, "com.example.app", "com.example.app:remote", entries)

      val manifest = type.getMethod("manifest", java.nio.file.Path::class.java, String::class.java, String::class.java)
        .invoke(null, root, "com.example.app", "com.example.app:remote") as java.nio.file.Path
      assertTrue(Files.isRegularFile(manifest))
      val read = type.getMethod("read", java.nio.file.Path::class.java, String::class.java, String::class.java)
        .invoke(null, root, "com.example.app", "com.example.app:remote") as Map<*, *>
      assertEquals(2, read.size)
      assertEquals("43121:0123456789abcdef", endpointType.getMethod("endpoint").invoke(read["com.example.app.settings"]))
      assertEquals(8, endpointType.getMethod("handle").invoke(read["com.example.app.files"]))
    } finally {
      Files.walk(root).use { it.sorted(java.util.Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
    }
  }

  @Test
  fun refusesWrongIdentityAndDoesNotExposePartialManifest() {
    val root = Files.createTempDirectory("apksim-provider-endpoints-invalid-")
    try {
      val type = Class.forName("dev.apksim.LocalProviderEndpointStore")
      val endpointType = Class.forName("dev.apksim.LocalProviderEndpointStore\$Endpoint")
      val endpoint = endpointType.getConstructor(String::class.java, Int::class.javaPrimitiveType)
        .newInstance("43122:abcdef0123456789", 3)
      type.getMethod("publish", java.nio.file.Path::class.java, String::class.java,
        String::class.java, java.util.Map::class.java)
        .invoke(null, root, "com.example.app", "com.example.app:remote", mapOf("com.example.app.provider" to endpoint))
      val read = type.getMethod("read", java.nio.file.Path::class.java, String::class.java, String::class.java)
      try {
        read.invoke(null, root, "com.example.other", "com.example.app:remote")
        throw AssertionError("wrong package identity was accepted")
      } catch (expected: java.lang.reflect.InvocationTargetException) {
        assertTrue(expected.cause is java.io.IOException)
      }
      try {
        read.invoke(null, root, "com.example.app", "com.example.app:missing")
        throw AssertionError("unpublished process was accepted")
      } catch (expected: java.lang.reflect.InvocationTargetException) {
        assertTrue(expected.cause is java.io.IOException)
      }
      val manifest = type.getMethod("manifest", java.nio.file.Path::class.java, String::class.java, String::class.java)
        .invoke(null, root, "com.example.app", "com.example.app:remote") as java.nio.file.Path
      assertFalse(Files.list(root).use { it.anyMatch { p -> p.fileName.toString().endsWith(".tmp") } })
      Files.writeString(manifest, "format=1\npackage=com.example.app\nprocess=com.example.app:remote\ncount=2\n")
      try {
        read.invoke(null, root, "com.example.app", "com.example.app:remote")
        throw AssertionError("incomplete endpoint manifest was accepted")
      } catch (expected: java.lang.reflect.InvocationTargetException) {
        assertTrue(expected.cause is java.io.IOException)
      }
    } finally {
      Files.walk(root).use { it.sorted(java.util.Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
    }
  }

  @Test
  fun sameUidBinderCallsResolveToTheCurrentApkPackage() {
    val type = Class.forName("dev.apksim.RemoteBinders")
    val method = type.getDeclaredMethod("packageOf", Int::class.javaPrimitiveType).apply { isAccessible = true }
    val actual = method.invoke(null, android.os.Process.myUid()) as String
    assertEquals(android.app.ApplicationProvider.getApplicationContext<android.content.Context>().packageName, actual)
  }
}
