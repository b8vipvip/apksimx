package dev.apksim.composeapp

import android.os.Environment
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.apksim.TestActivities
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** The instrumentation's own context is the test APK's, as on a device: its package and its assets (JSON fixtures). */
@RunWith(AndroidJUnit4::class)
class TestApkContextTest {
  private val instrumentation = InstrumentationRegistry.getInstrumentation()

  @Test
  fun theTestApksAssetsAreItsContexts() {
    val text = instrumentation.context.assets.open("test_fixture.json").bufferedReader().readText()
    assertTrue(text, text.contains("from the test APK"))
  }

  @Test
  fun theTestApksResourcesAreItsContexts() {
    val res = instrumentation.context.resources
    val id = res.getIdentifier("test_apk_greeting", "string", instrumentation.context.packageName)
    assertTrue("the test APK's string resource", id != 0)
    assertEquals("from the test APK's resources", res.getString(id))
  }

  @Test
  fun itsPackageIsTheTestApks() {
    assertEquals(instrumentation.targetContext.packageName + ".test", instrumentation.context.packageName)
  }
  @Test
  fun appSpecificDirectoriesAreStableAndScopedToTheirPackage() {
    val target = instrumentation.targetContext
    val samePackage = target.createPackageContext(target.packageName, 0)
    val internal = listOf(target.filesDir, target.cacheDir, target.codeCacheDir, target.noBackupFilesDir)
    for (dir in internal) {
      assertTrue("directory exists: " + dir, dir.isDirectory)
      assertTrue(
        dir.toString() + " is beneath " + target.dataDir,
        dir.getCanonicalFile().toPath().startsWith(target.dataDir.getCanonicalFile().toPath())
      )
    }

    assertEquals(target.filesDir.getCanonicalFile(), samePackage.filesDir.getCanonicalFile())
    assertEquals(target.cacheDir.getCanonicalFile(), samePackage.cacheDir.getCanonicalFile())
    assertEquals(target.codeCacheDir.getCanonicalFile(), samePackage.codeCacheDir.getCanonicalFile())
    assertEquals(target.noBackupFilesDir.getCanonicalFile(), samePackage.noBackupFilesDir.getCanonicalFile())

    // Robolectric's process-wide monitor intentionally keeps its own getContext() bound to the target app.
    // APKSIM translates APK-side Instrumentation.getContext() calls through this compatibility bridge.
    val testApk = TestActivities.instrumentationContext(instrumentation)
    assertEquals("Instrumentation.getTargetContext() remains the target APK", target.packageName, instrumentation.targetContext.packageName)
    assertEquals("translated Instrumentation.getContext() is the test APK", target.packageName + ".test", testApk.packageName)
    assertNotEquals("test APK and target APK have separate data roots",
      target.dataDir.getCanonicalFile(), testApk.dataDir.getCanonicalFile())
    assertEquals(testApk.dataDir.absolutePath, testApk.applicationInfo.dataDir)
    assertTrue(
      "test APK data root is not explicitly isolated: " + testApk.dataDir.getCanonicalPath(),
      testApk.dataDir.name == "instrumentation-" + testApk.packageName + "-dataDir"
    )
    assertTrue(
      "test APK code path is not an APK path: " + testApk.packageCodePath,
      testApk.packageCodePath.endsWith(".apk")
    )
    assertNotEquals("test APK and target APK have separate files directories",
      target.filesDir.getCanonicalFile(), testApk.filesDir.getCanonicalFile())
    assertTrue(
      "test APK files dir " + testApk.filesDir.getCanonicalPath() + " must be beneath data dir " + testApk.dataDir.getCanonicalPath(),
      testApk.filesDir.getCanonicalFile().toPath().startsWith(testApk.dataDir.getCanonicalFile().toPath())
    )
    assertTrue(
      "test APK code cache " + testApk.codeCacheDir.getCanonicalPath() + " must be beneath data dir " + testApk.dataDir.getCanonicalPath(),
      testApk.codeCacheDir.getCanonicalFile().toPath().startsWith(testApk.dataDir.getCanonicalFile().toPath())
    )

    val externalFiles = target.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS)
    val externalCache = target.externalCacheDir
    val testExternalFiles = testApk.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS)
    assertNotNull("test APK external files directory is mounted", testExternalFiles)
    assertNotEquals("test APK and target APK have separate external files directories",
      externalFiles!!.getCanonicalFile(), testExternalFiles!!.getCanonicalFile())
    assertTrue(
      "test APK external files path " + testExternalFiles!!.getCanonicalPath() + " must be scoped to " + testApk.packageName,
      testExternalFiles!!.getCanonicalPath().contains("/Android/data/" + testApk.packageName + "/files")
    )
    assertNotNull("external files directory is mounted", externalFiles)
    assertNotNull("external cache directory is mounted", externalCache)
    val externalRoot = Environment.getExternalStorageDirectory().getCanonicalFile().toPath()
    assertTrue(
      "target external files path " + externalFiles!!.getCanonicalPath() + " is not beneath external root " + externalRoot,
      externalFiles.getCanonicalFile().toPath().startsWith(externalRoot)
    )
    assertTrue(
      "target external cache path " + externalCache!!.getCanonicalPath() + " is not beneath external root " + externalRoot,
      externalCache.getCanonicalFile().toPath().startsWith(externalRoot)
    )
    assertTrue(
      "target external files path is not package scoped: " + externalFiles.path,
      externalFiles.path.contains("/Android/data/" + target.packageName + "/")
    )
  }

  @Test
  fun appFilesCanBeWrittenAndReadThroughAnotherContextForTheSamePackage() {
    val target = instrumentation.targetContext
    val samePackage = target.createPackageContext(target.packageName, 0)
    val marker = File(target.filesDir, "context-storage-contract.txt")
    val value = "package=" + target.packageName + ";dataDir=" + target.dataDir.name
    try {
      marker.writeText(value)
      assertEquals(value, File(samePackage.filesDir, marker.name).readText())
    } finally {
      marker.delete()
    }
  }

}
