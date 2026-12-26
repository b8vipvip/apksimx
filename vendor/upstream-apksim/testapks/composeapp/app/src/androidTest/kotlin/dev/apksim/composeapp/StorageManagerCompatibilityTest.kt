package dev.apksim.composeapp

import android.os.Environment
import android.os.storage.StorageManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** StorageManager reports the emulated primary volume and the current app's storage accounting. */
@RunWith(AndroidJUnit4::class)
class StorageManagerCompatibilityTest {
  private val context = InstrumentationRegistry.getInstrumentation().targetContext
  private val storage = context.getSystemService(StorageManager::class.java)

  @Test
  fun primaryVolumeDescribesSharedExternalStorage() {
    val root = Environment.getExternalStorageDirectory()
    val volumes = storage.storageVolumes
    assertTrue("at least the emulated primary volume is present", volumes.isNotEmpty())

    val volume = storage.getStorageVolume(root)
    assertNotNull("the external storage root belongs to a volume", volume)
    assertEquals(root.canonicalFile, volume!!.directory!!.canonicalFile)
    assertEquals(StorageManager.UUID_DEFAULT, storage.getUuidForPath(root))
  }

  @Test
  fun appDataAndCacheResolveToTheDefaultStorageVolume() {
    assertEquals(StorageManager.UUID_DEFAULT, storage.getUuidForPath(context.dataDir))
    assertEquals(StorageManager.UUID_DEFAULT, storage.getUuidForPath(context.cacheDir))
    assertEquals(StorageManager.UUID_DEFAULT, storage.getUuidForPath(context.codeCacheDir))
  }

  @Test
  fun cacheQuotaAndSizeAreConsistentWithFilesWrittenByTheApp() {
    val marker = File(context.cacheDir, "storage-manager-accounting.bin")
    val payload = ByteArray(8193) { (it % 251).toByte() }
    try {
      marker.writeBytes(payload)
      assertTrue("the cache quota is positive", storage.getCacheQuotaBytes(UUID_DEFAULT) > 0L)
      assertTrue(
        "cache accounting includes the file written by this app",
        storage.getCacheSizeBytes(UUID_DEFAULT) >= payload.size.toLong()
      )
      assertTrue("allocatable bytes cannot be negative", storage.getAllocatableBytes(UUID_DEFAULT, 0) >= 0L)
    } finally {
      marker.delete()
    }
  }
}
