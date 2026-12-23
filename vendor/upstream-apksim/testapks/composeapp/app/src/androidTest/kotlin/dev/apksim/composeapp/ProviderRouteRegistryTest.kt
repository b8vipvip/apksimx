package dev.apksim.composeapp

import android.content.pm.ProviderInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Manifest authority routing metadata; this test does not claim cross-process transport exists. */
class ProviderRouteRegistryTest {
  @Test
  fun indexesAliasesAndNormalizesManifestProcessNames() {
    val main = ProviderInfo().apply {
      name = "com.example.app.MainProvider"
      authority = "com.example.app.main; com.example.app.alias"
      processName = "com.example.app"
      exported = false
      readPermission = "com.example.app.READ"
      writePermission = "com.example.app.WRITE"
      grantUriPermissions = true
    }
    val remote = ProviderInfo().apply {
      name = "com.example.app.RemoteProvider"
      authority = "com.example.app.remote"
      processName = ":remote"
      exported = true
      multiprocess = false
    }
    val multi = ProviderInfo().apply {
      name = "com.example.app.MultiProvider"
      authority = "com.example.app.multi"
      processName = "com.example.app"
      multiprocess = true
    }

    val type = Class.forName("dev.apksim.ProviderRouteRegistry")
    val registry = type.getMethod(
      "fromProviderInfos",
      String::class.java,
      String::class.java,
      java.util.List::class.java,
    ).invoke(null, "com.example.app", "com.example.app", listOf(main, remote, multi))

    val find = type.getMethod("find", String::class.java)
    val mainRoute = find.invoke(registry, "com.example.app.alias")
    val remoteRoute = find.invoke(registry, "com.example.app.remote")
    assertNotNull(mainRoute)
    assertNotNull(remoteRoute)
    assertNull(find.invoke(registry, "missing.authority"))

    assertEquals("com.example.app.MainProvider", mainRoute.javaClass.getMethod("className").invoke(mainRoute))
    assertEquals("com.example.app", mainRoute.javaClass.getMethod("processName").invoke(mainRoute))
    assertEquals("com.example.app:remote", remoteRoute.javaClass.getMethod("processName").invoke(remoteRoute))
    assertFalse(mainRoute.javaClass.getMethod("exported").invoke(mainRoute) as Boolean)
    assertTrue(mainRoute.javaClass.getMethod("grantUriPermissions").invoke(mainRoute) as Boolean)
    assertEquals("com.example.app.READ", mainRoute.javaClass.getMethod("readPermission").invoke(mainRoute))
    assertEquals("com.example.app.WRITE", mainRoute.javaClass.getMethod("writePermission").invoke(mainRoute))

    val routesForProcess = type.getMethod("routesForProcess", String::class.java)
    val remoteRoutes = routesForProcess.invoke(registry, "com.example.app:remote") as List<*>
    assertTrue(
      "android:multiprocess providers must be visible in every app process",
      remoteRoutes.any { it!!.javaClass.getMethod("authority").invoke(it) == "com.example.app.multi" },
    )
    assertTrue(
      "providers explicitly assigned to another process must not be routed into this process",
      remoteRoutes.none { it!!.javaClass.getMethod("authority").invoke(it) == "com.example.app.alias" },
    )
  }

  @Test
  fun activeApkManifestPublishesLifecycleAndSecondaryProcessAuthorities() {
    val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
    val appInfo = Class.forName("dev.apksim.AppInfo")
    val getter = appInfo.getDeclaredMethod("providerRouteRegistry").apply { isAccessible = true }
    val registry = getter.invoke(null)
    val find = registry.javaClass.getMethod("find", String::class.java)
    val lifecycle = find.invoke(registry, "${context.packageName}.lifecycle")
    val secondary = find.invoke(registry, "${context.packageName}.otherprocess")
    assertNotNull("launch APK lifecycle provider must be registered", lifecycle)
    assertNotNull("launch APK secondary provider must be registered", secondary)
    assertEquals(context.packageName, lifecycle.javaClass.getMethod("processName").invoke(lifecycle))
    assertEquals("${context.packageName}:other", secondary.javaClass.getMethod("processName").invoke(secondary))
    assertFalse(secondary.javaClass.getMethod("exported").invoke(secondary) as Boolean)
  }

  @Test
  fun rejectsDuplicateAuthoritiesInsteadOfSilentlyRoutingToWrongProvider() {
    val first = ProviderInfo().apply {
      name = "com.example.app.FirstProvider"
      authority = "com.example.app.shared"
      processName = "com.example.app"
    }
    val second = ProviderInfo().apply {
      name = "com.example.app.SecondProvider"
      authority = "com.example.app.shared"
      processName = ":remote"
    }
    val type = Class.forName("dev.apksim.ProviderRouteRegistry")
    val factory = type.getMethod(
      "fromProviderInfos",
      String::class.java,
      String::class.java,
      java.util.List::class.java,
    )
    val error = assertThrows(java.lang.reflect.InvocationTargetException::class.java) {
      factory.invoke(null, "com.example.app", "com.example.app", listOf(first, second))
    }
    assertTrue(error.cause is IllegalArgumentException)
    assertTrue(error.cause!!.message!!.contains("duplicate ContentProvider authority"))
  }
}
