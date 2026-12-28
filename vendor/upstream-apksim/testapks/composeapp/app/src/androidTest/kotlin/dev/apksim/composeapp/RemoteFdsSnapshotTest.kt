package dev.apksim.composeapp

import java.nio.file.Files
import java.nio.file.Path
import java.io.RandomAccessFile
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
    val sourceHandle = RandomAccessFile(source.toFile(), "rw").apply {
      write("payload-from-sender".toByteArray())
      seek(0)
    }
    val previousRoot = System.getProperty("apksim.cacheRoot")
    val previousSharedRoot = System.getProperty("apksim.sharedRoot")
    val previousTmp = System.getProperty("java.io.tmpdir")
    val storageScratch = Class.forName("dev.apksim.Storage").getDeclaredField("scratch")
      .apply { isAccessible = true }
    val previousScratch = storageScratch.get(null)
    try {
      storageScratch.set(null, senderScratch)
      System.setProperty("apksim.cacheRoot", root.resolve("work/cache").toString())
      System.setProperty("java.io.tmpdir", senderScratch.toString())

      val remoteFds = Class.forName("dev.apksim.RemoteFds")
      val snapshotFromHandle = remoteFds.getDeclaredMethod("snapshotForReturn", RandomAccessFile::class.java)
        .apply { isAccessible = true }
      sourceHandle.seek(7)
      val snapshot = snapshotFromHandle.invoke(null, sourceHandle) as Path
      assertEquals("snapshotting must preserve the sender descriptor offset", 7L, sourceHandle.filePointer)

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

      // Separate containers use a mounted directory, not their private /opt/apksim/work trees.
      val mountedSharedRoot = root.resolve("mounted-shared")
      System.setProperty("apksim.sharedRoot", mountedSharedRoot.toString())
      val mountedDirectory = remoteFds.getDeclaredMethod("sharedSnapshotDirectory")
        .apply { isAccessible = true }.invoke(null) as Path
      assertEquals(mountedSharedRoot.resolve("remote-pfd").toAbsolutePath().normalize(), mountedDirectory)
      // Read-only argument PFDs also need a shared path: the source app's private
      // /opt/apksim/work/tmp/... path is not visible in a separate peer container.
      System.setProperty("apksim.sharedRoot", mountedSharedRoot.toString())
      val sharedArgumentHandoff = remoteFds.getDeclaredMethod(
        "pathForHandoff", RandomAccessFile::class.java, String::class.java, String::class.java, Boolean::class.javaPrimitiveType,
      ).apply { isAccessible = true }
      sourceHandle.seek(3)
      val argumentSnapshot = Path.of(sharedArgumentHandoff.invoke(null, sourceHandle, source.toString(), "r", false) as String)
      assertEquals(mountedSharedRoot.resolve("remote-pfd").toAbsolutePath().normalize(), argumentSnapshot.parent)
      assertEquals(3L, sourceHandle.filePointer)
      assertEquals("payload-from-sender", Files.readString(argumentSnapshot))
      assertTrue("read-only argument handoff must use a shared path", argumentSnapshot != source)
      Files.deleteIfExists(argumentSnapshot)
      System.clearProperty("apksim.sharedRoot")

      val fallbackSnapshot = snapshotFromHandle.invoke(null, sourceHandle) as Path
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

      // Forwarding an already-received return snapshot as an argument must create a new file:
      // closing the sender's received descriptor must not unlink the path the next receiver will open.
      val sourceSnapshot = snapshotFromHandle.invoke(null, sourceHandle) as Path
      val pathForHandoff = remoteFds.getDeclaredMethod(
        "pathForHandoff", String::class.java, String::class.java, Boolean::class.javaPrimitiveType,
      ).apply { isAccessible = true }
      val forwardedSnapshot = Path.of(pathForHandoff.invoke(null, sourceSnapshot.toString(), "r", false) as String)
      assertTrue(sourceSnapshot != forwardedSnapshot)
      assertEquals(sourceSnapshot.parent, forwardedSnapshot.parent)
      assertEquals("payload-from-sender", Files.readString(forwardedSnapshot))
      val sourceSnapshotRef = refConstructor.newInstance(sourceSnapshot.toString(), "r", 0L, false)
      remoteFds.getDeclaredMethod("cleanupSnapshot", refType).apply { isAccessible = true }
        .invoke(null, sourceSnapshotRef)
      assertFalse("sender close must release its old snapshot", Files.exists(sourceSnapshot))
      assertTrue("forwarded argument snapshot must survive sender close", Files.isRegularFile(forwardedSnapshot))
      assertEquals("payload-from-sender", Files.readString(forwardedSnapshot))
      val forwardedRef = refConstructor.newInstance(forwardedSnapshot.toString(), "r", 0L, false)
      remoteFds.getDeclaredMethod("cleanupSnapshot", refType).apply { isAccessible = true }
        .invoke(null, forwardedRef)
      assertFalse("next receiver close must release forwarded snapshot", Files.exists(forwardedSnapshot))

      val ref = refConstructor.newInstance(snapshot.toString(), "r", 0L, false)
      val cleanup = remoteFds.getDeclaredMethod("cleanupSnapshot", refType).apply { isAccessible = true }
      cleanup.invoke(null, ref)
      assertFalse("receiver close must release its owned shared snapshot", Files.exists(snapshot))
      val fallbackRef = refConstructor.newInstance(fallbackSnapshot.toString(), "r", 0L, false)
      cleanup.invoke(null, fallbackRef)
      assertFalse("fallback snapshot must also be released by its receiver", Files.exists(fallbackSnapshot))
    } finally {
      sourceHandle.close()
      storageScratch.set(null, previousScratch)
      if (previousRoot == null) System.clearProperty("apksim.cacheRoot")
      else System.setProperty("apksim.cacheRoot", previousRoot)
      if (previousSharedRoot == null) System.clearProperty("apksim.sharedRoot")
      else System.setProperty("apksim.sharedRoot", previousSharedRoot)
      if (previousTmp == null) System.clearProperty("java.io.tmpdir")
      else System.setProperty("java.io.tmpdir", previousTmp)
      root.toFile().deleteRecursively()
    }
  }
}
