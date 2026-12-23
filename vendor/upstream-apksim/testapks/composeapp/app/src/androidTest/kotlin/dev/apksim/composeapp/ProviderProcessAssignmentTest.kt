package dev.apksim.composeapp

import android.content.pm.ApplicationInfo
import android.content.pm.ProviderInfo
import android.content.pm.ServiceInfo
import org.junit.Assert.assertEquals
import org.junit.Test

/** Process assignment contract used by PackageParser before Robolectric installs providers. */
class ProviderProcessAssignmentTest {
  @Test
  fun preservesManifestAssignmentsAndMovesMultiprocessProvidersIntoCurrentJvm() {
    val app = ApplicationInfo().apply {
      packageName = "com.example.app"
      processName = "com.example.app:main"
    }
    val mainProvider = ProviderInfo().apply { name = "com.example.app.MainProvider" }
    val remoteProvider = ProviderInfo().apply {
      name = "com.example.app.RemoteProvider"
      processName = "com.example.app:remote"
    }
    val multiProvider = ProviderInfo().apply {
      name = "com.example.app.MultiProvider"
      multiprocess = true
    }
    val service = ServiceInfo().apply { name = "com.example.app.SyncService" }
    val components = listOf(mainProvider, remoteProvider, multiProvider, service)

    val type = Class.forName("dev.apksim.ShadowSimPackageParser")
    val method = type.getDeclaredMethod(
      "applyProcessIdentity",
      ApplicationInfo::class.java,
      java.util.List::class.java,
      String::class.java,
    )
    method.isAccessible = true
    method.invoke(null, app, components, "com.example.app:remote")

    // ApplicationInfo describes this JVM's active app process.
    assertEquals("com.example.app:remote", app.processName)
    // Components without android:process keep the app's manifest default, not the child process.
    assertEquals("com.example.app:main", mainProvider.processName)
    assertEquals("com.example.app:main", service.processName)
    // Explicitly assigned providers stay in their declared process.
    assertEquals("com.example.app:remote", remoteProvider.processName)
    // android:multiprocess providers are installed in each app process that loads the package.
    assertEquals("com.example.app:remote", multiProvider.processName)
  }

  @Test
  fun leavesManifestProcessIdentityUnchangedWhenNoRuntimeOverrideExists() {
    val app = ApplicationInfo().apply {
      packageName = "com.example.app"
      processName = "com.example.app:main"
    }
    val provider = ProviderInfo().apply { name = "com.example.app.Provider" }
    val type = Class.forName("dev.apksim.ShadowSimPackageParser")
    val method = type.getDeclaredMethod(
      "applyProcessIdentity",
      ApplicationInfo::class.java,
      java.util.List::class.java,
      String::class.java,
    )
    method.isAccessible = true
    method.invoke(null, app, listOf(provider), null)

    assertEquals("com.example.app:main", app.processName)
    assertEquals("com.example.app:main", provider.processName)
  }
}
