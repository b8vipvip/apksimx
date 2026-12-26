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
    try {
      System.setProperty("apksim.cacheRoot", root.toString())
      System.setProperty("java.io.tmpdir", senderScratch.toString())

      val remoteFds = Class.forName("dev.apksim.RemoteFds")
      val snapshot = remoteFds.getDeclaredMethod("snapshotForReturn", String::class.java)
        .apply { isAccessible = true }.invoke(null, source.toString()) as Path

      assertEquals(root.resolve("work/remote-pfd").toAbsolutePath().normalize(), snapshot.parent)
      assertFalse("snapshot must not be inside the sender's process scratch", snapshot.startsWith(senderScratch))
      assertTrue(Files.isRegularFile(snapshot))
      assertEquals("payload-from-sender", Files.readString(snapshot))

      // Simulate the sender process exiting and sweeping its own scratch after handing off the descriptor.
      senderScratch.toFile().deleteRecursively()
      assertTrue("receiver must still be able to open the returned snapshot", Files.isRegularFile(snapshot))
      assertEquals("payload-from-sender", Files.readString(snapshot))

      val isSnapshot = remoteFds.getDeclaredMethod("isReturnSnapshot", String::class.java)
        .apply { isAccessible = true }
      assertTrue(isSnapshot.invoke(null, snapshot.toString()) as Boolean)
      assertFalse(isSnapshot.invoke(null, source.toString()) as Boolean)
      Files.deleteIfExists(snapshot)
    } finally {
      if (previousRoot == null) System.clearProperty("apksim.cacheRoot")
      else System.setProperty("apksim.cacheRoot", previousRoot)
      if (previousTmp == null) System.clearProperty("java.io.tmpdir")
      else System.setProperty("java.io.tmpdir", previousTmp)
      root.toFile().deleteRecursively()
    }
  }
}
