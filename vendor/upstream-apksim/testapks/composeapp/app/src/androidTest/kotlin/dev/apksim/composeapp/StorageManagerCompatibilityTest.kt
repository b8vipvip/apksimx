package dev.apksim.composeapp

import android.os.Environment
import android.os.storage.StorageManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
    assertTrue("the emulated internal volume is primary", volume.isPrimary)
    assertTrue("the primary internal volume is emulated", volume.isEmulated)
    assertFalse("the primary internal volume is not removable", volume.isRemovable)
    assertEquals(Environment.MEDIA_MOUNTED, volume.state)
    assertNull("internal app data is not a shared storage volume", storage.getStorageVolume(context.dataDir))
    assertEquals(storage.getUuidForPath(context.dataDir), storage.getUuidForPath(root))
  }

  @Test
  fun appDataAndCacheResolveToTheDefaultStorageVolume() {
    val dataUuid = storage.getUuidForPath(context.dataDir)
    assertEquals(dataUuid, storage.getUuidForPath(context.cacheDir))
    assertEquals(dataUuid, storage.getUuidForPath(context.codeCacheDir))
    assertEquals(dataUuid, storage.getUuidForPath(context.noBackupFilesDir))
    assertEquals(dataUuid, storage.getUuidForPath(context.getExternalFilesDir(null)!!))
    assertEquals(dataUuid, storage.getUuidForPath(context.externalCacheDir!!))
    assertEquals(dataUuid, storage.getUuidForPath(Environment.getExternalStorageDirectory()))
  }

  @Test
  fun cacheQuotaAndSizeAreConsistentWithFilesWrittenByTheApp() {
    val marker = File(context.cacheDir, "storage-manager-accounting.bin")
    val payload = ByteArray(8193) { (it % 251).toByte() }
    try {
      marker.writeBytes(payload)
      val storageUuid = storage.getUuidForPath(context.dataDir)
      assertTrue("the cache quota is positive", storage.getCacheQuotaBytes(storageUuid) > 0L)
      assertTrue(
        "cache accounting includes the file written by this app",
        storage.getCacheSizeBytes(storageUuid) >= payload.size.toLong()
      )
      assertTrue("allocatable bytes cannot be negative", storage.getAllocatableBytes(storageUuid) >= 0L)
    } finally {
      marker.delete()
    }
  }
}
