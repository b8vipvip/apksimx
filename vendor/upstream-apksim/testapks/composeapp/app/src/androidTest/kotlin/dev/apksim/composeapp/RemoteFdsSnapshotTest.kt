package dev.apksim.composeapp

import java.nio.file.Files
import java.nio.file.Path
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Return-value descriptor snapshots must outlive the sender's per-process scratch directory. */
class RemoteFdsSnapshotTest {
  @Test
  fun returnedSnapshotsLiveInSharedStorageNotTheSenderScratchDirectory() {
    val root = Files.createTempDirectory("apksim-shared-pfd")
    val senderScratch = root.resolve("work/tmp/12345")
    Files.createDirectories(senderScratch)
    val source = senderScratch.resolve("source.bin")
    Files.writeString(source, "payload-from-sender")
    val previousRoot = System.getProperty("apksim.cacheRoot")
    val previousTmp = System.getProperty("java.io.tmpdir")
    val storageScratch = Class.forName("dev.apksim.Storage").getDeclaredField("scratch")
      .apply { isAccessible = true }
    val previousScratch = storageScratch.get(null)
    try {
      storageScratch.set(null, senderScratch)
      System.setProperty("apksim.cacheRoot", root.resolve("work/cache").toString())
      System.setProperty("java.io.tmpdir", senderScratch.toString())

      val remoteFds = Class.forName("dev.apksim.RemoteFds")
      val snapshot = remoteFds.getDeclaredMethod("snapshotForReturn", String::class.java)
        .apply { isAccessible = true }.invoke(null, source.toString()) as Path

      assertEquals(root.resolve("work/remote-pfd").toAbsolutePath().normalize(), snapshot.parent)
      assertFalse("snapshot must not be inside the sender's process scratch", snapshot.startsWith(senderScratch))
      assertTrue(Files.isRegularFile(snapshot))
      assertEquals("payload-from-sender", Files.readString(snapshot))

      // Without an explicit cacheRoot, derive the shared directory from work/tmp/PID and
      // create a real snapshot through that fallback path before the sender exits.
      System.clearProperty("apksim.cacheRoot")
      val sharedDirectory = remoteFds.getDeclaredMethod("sharedSnapshotDirectory")
        .apply { isAccessible = true }.invoke(null) as Path
      assertEquals(root.resolve("work/remote-pfd").toAbsolutePath().normalize(), sharedDirectory)
      val fallbackSnapshot = remoteFds.getDeclaredMethod("snapshotForReturn", String::class.java)
        .apply { isAccessible = true }.invoke(null, source.toString()) as Path
      assertEquals(sharedDirectory, fallbackSnapshot.parent)
      assertEquals("payload-from-sender", Files.readString(fallbackSnapshot))
      System.setProperty("apksim.cacheRoot", root.resolve("work/cache").toString())

      // Simulate the sender process exiting and sweeping its own scratch after handing off the descriptor.
      senderScratch.toFile().deleteRecursively()
      assertTrue("receiver must still be able to open the returned snapshot", Files.isRegularFile(snapshot))
      assertEquals("payload-from-sender", Files.readString(snapshot))
      assertTrue("fallback snapshot must also outlive sender scratch cleanup", Files.isRegularFile(fallbackSnapshot))
      assertEquals("payload-from-sender", Files.readString(fallbackSnapshot))

      // Exercise the same open-by-path operation used while decoding the receiving Parcel.
      val id = remoteFds.getDeclaredMethod("open", String::class.java, String::class.java, Long::class.javaPrimitiveType)
        .apply { isAccessible = true }.invoke(null, snapshot.toString(), "r", 0L) as Int
      val transit = remoteFds.getDeclaredMethod("transit").apply { isAccessible = true }
        .invoke(null) as MutableMap<Int, java.io.RandomAccessFile>
      val received = transit[id]!!
      val bytes = ByteArray("payload-from-sender".toByteArray().size)
      received.readFully(bytes)
      assertEquals("payload-from-sender", String(bytes))

      val isSnapshot = remoteFds.getDeclaredMethod("isReturnSnapshot", String::class.java)
        .apply { isAccessible = true }
      assertTrue(isSnapshot.invoke(null, snapshot.toString()) as Boolean)
      assertFalse(isSnapshot.invoke(null, source.toString()) as Boolean)
      transit.remove(id)
      received.close()
      val refType = remoteFds.declaredClasses.single { it.simpleName == "Ref" }
      val refConstructor = refType.getDeclaredConstructor(
        String::class.java, String::class.java, Long::class.javaPrimitiveType, Boolean::class.javaPrimitiveType,
      ).apply { isAccessible = true }
      val ref = refConstructor.newInstance(snapshot.toString(), "r", 0L, false)
      val cleanup = remoteFds.getDeclaredMethod("cleanupSnapshot", refType).apply { isAccessible = true }
      cleanup.invoke(null, ref)
      assertFalse("receiver close must release its owned shared snapshot", Files.exists(snapshot))
      val fallbackRef = refConstructor.newInstance(fallbackSnapshot.toString(), "r", 0L, false)
      cleanup.invoke(null, fallbackRef)
      assertFalse("fallback snapshot must also be released by its receiver", Files.exists(fallbackSnapshot))
    } finally {
      storageScratch.set(null, previousScratch)
      if (previousRoot == null) System.clearProperty("apksim.cacheRoot")
      else System.setProperty("apksim.cacheRoot", previousRoot)
      if (previousTmp == null) System.clearProperty("java.io.tmpdir")
      else System.setProperty("java.io.tmpdir", previousTmp)
      root.toFile().deleteRecursively()
    }
  }
}
