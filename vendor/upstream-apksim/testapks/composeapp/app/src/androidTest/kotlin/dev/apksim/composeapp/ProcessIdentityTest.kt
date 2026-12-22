package dev.apksim.composeapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * The runtime is loaded by the APKSIM host rather than compiled into this APK's test sources,
 * so access its small process-identity contract reflectively.
 */
class ProcessIdentityTest {
  private fun resolve(pkg: String, manifest: String?, requested: String?): String {
    val type = Class.forName("dev.apksim.ProcessIdentity")
    val method = type.getMethod("resolve", String::class.java, String::class.java, String::class.java)
    return method.invoke(null, pkg, manifest, requested) as String
  }

  @Test
  fun defaultsToTheManifestApplicationProcess() {
    assertEquals("com.example.app:main", resolve("com.example.app", ":main", null))
  }

  @Test
  fun defaultsToThePackageWhenManifestHasNoProcess() {
    assertEquals("com.example.app", resolve("com.example.app", null, null))
  }

  @Test
  fun explicitChildJvmIdentityOverridesManifestProcess() {
    assertEquals("com.example.app:remote", resolve("com.example.app", "com.example.app:main", "com.example.app:remote"))
  }

  @Test
  fun shortExplicitProcessNameExpandsAgainstPackage() {
    assertEquals("com.example.app:remote", resolve("com.example.app", null, ":remote"))
  }

  @Test
  fun rejectsMissingPackageIdentity() {
    val type = Class.forName("dev.apksim.ProcessIdentity")
    val method = type.getMethod("resolve", String::class.java, String::class.java, String::class.java)
    val error = assertThrows(java.lang.reflect.InvocationTargetException::class.java) {
      method.invoke(null, " ", null, null)
    }
    assertEquals(IllegalArgumentException::class.java, error.cause!!::class.java)
  }
}
