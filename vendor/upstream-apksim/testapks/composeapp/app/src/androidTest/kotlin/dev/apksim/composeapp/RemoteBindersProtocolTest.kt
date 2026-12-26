package dev.apksim.composeapp

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.net.InetAddress
import java.lang.reflect.InvocationTargetException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Binder preamble rejects incompatible peers before caller identity or frames are consumed. */
class RemoteBindersProtocolTest {
  private val remote = Class.forName("dev.apksim.RemoteBinders")
  private val writeCurrent = remote.getDeclaredMethod(
    "writeProtocolHandshake", DataOutputStream::class.java,
  ).apply { isAccessible = true }
  private val writeVersion = remote.getDeclaredMethod(
    "writeProtocolHandshake", DataOutputStream::class.java,
    Integer.TYPE, Integer.TYPE, Integer.TYPE,
  ).apply { isAccessible = true }
  private val read = remote.getDeclaredMethod(
    "readProtocolHandshake", DataInputStream::class.java,
  ).apply { isAccessible = true }

  private fun encoded(writer: (DataOutputStream) -> Unit): ByteArray {
    val bytes = ByteArrayOutputStream()
    DataOutputStream(bytes).use(writer)
    return bytes.toByteArray()
  }

  private fun rejected(bytes: ByteArray, expected: Class<out Throwable> = IOException::class.java) {
    val failure = try {
      read.invoke(null, DataInputStream(ByteArrayInputStream(bytes)))
      throw AssertionError("incompatible Binder protocol was accepted")
    } catch (e: InvocationTargetException) {
      e.targetException
    }
    assertTrue("expected ${expected.name}, got ${failure.javaClass.name}", expected.isInstance(failure))
  }

  @Test
  fun currentAndForwardCompatibleMinorVersionsAreAccepted() {
    val current = encoded { writeCurrent.invoke(null, it) }
    val currentVersion = read.invoke(null, DataInputStream(ByteArrayInputStream(current)))
    assertEquals("ProtocolVersion[major=1, peerMinor=0, peerMinCompatibleMinor=0, negotiatedMinor=0]", currentVersion.toString())

    val newerCompatible = encoded { writeVersion.invoke(null, it, 1, 1, 0) }
    val peer = read.invoke(null, DataInputStream(ByteArrayInputStream(newerCompatible)))
    assertEquals("ProtocolVersion[major=1, peerMinor=1, peerMinCompatibleMinor=0, negotiatedMinor=0]", peer.toString())
  }

  @Test
  fun differentMajorAndNonOverlappingMinorRangesAreRejected() {
    rejected(encoded { writeVersion.invoke(null, it, 2, 0, 0) })
    rejected(encoded { writeVersion.invoke(null, it, 1, 1, 1) })
  }

  @Test
  fun invalidMagicAndTruncatedPreambleAreRejected() {
    val invalid = ByteArrayOutputStream().also { DataOutputStream(it).writeInt(0x12345678) }.toByteArray()
    rejected(invalid)
    val truncated = ByteArrayOutputStream().also { DataOutputStream(it).writeInt(0x41504252) }.toByteArray()
    rejected(truncated)
  }

  @Test
  fun malformedPeerRangeIsRejectedWhenReadingTheHandshake() {
    val bytes = ByteArrayOutputStream().also {
      DataOutputStream(it).apply {
        writeInt(0x41504252)
        writeShort(1)
        writeShort(0)
        writeShort(1)
      }
    }.toByteArray()
    rejected(bytes)
  }

  @Test
  fun peerCannotAdvertiseAnInvalidCompatibilityRange() {
    val failure = try {
      writeVersion.invoke(null, DataOutputStream(ByteArrayOutputStream()), 1, 0, 1)
      throw AssertionError("invalid compatibility range was encoded")
    } catch (e: InvocationTargetException) {
      e.targetException
    }
    assertTrue(failure is IllegalArgumentException)
  }

  @Test
  fun acceptedConnectionConsumesOneRequestPreambleAndRepliesWithItsOwn() {
    val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
    val client = Socket(InetAddress.getLoopbackAddress(), server.localPort)
    val accepted = server.accept()
    try {
      val key = remote.getDeclaredField("KEY").apply { isAccessible = true }.getLong(null)
      val output = DataOutputStream(client.getOutputStream())
      output.writeLong(key)
      writeCurrent.invoke(null, output)
      val callerType = Class.forName("dev.apksim.RemoteBinders\$Caller")
      val self = callerType.getDeclaredField("SELF").apply { isAccessible = true }.get(null)
      callerType.getDeclaredMethod("write", DataOutputStream::class.java).apply { isAccessible = true }
        .invoke(self, output)
      output.flush()

      remote.getDeclaredMethod("admit", Socket::class.java).apply { isAccessible = true }
        .invoke(null, accepted)

      val input = DataInputStream(client.getInputStream())
      val response = read.invoke(null, input)
      assertEquals("ProtocolVersion[major=1, peerMinor=0, peerMinCompatibleMinor=0, negotiatedMinor=0]",
        response.toString())
      // The accepted side sends its caller identity immediately after exactly one response preamble.
      assertTrue(input.readInt() >= 0)
      assertTrue(input.readInt() >= 0)
      assertTrue(input.readUTF().isNotEmpty())
    } finally {
      client.close()
      server.close()
    }
  }


  @Test
  fun legacyPeerWithoutPreambleIsClosedBeforeItsCallerIdentityIsAccepted() {
    val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
    val client = Socket(InetAddress.getLoopbackAddress(), server.localPort)
    val accepted = server.accept()
    try {
      val key = remote.getDeclaredField("KEY").apply { isAccessible = true }.getLong(null)
      val output = DataOutputStream(client.getOutputStream())
      output.writeLong(key)
      // A legacy peer sends caller identity immediately after the key, with no protocol preamble.
      val callerType = Class.forName("dev.apksim.RemoteBinders\\$Caller")
      val self = callerType.getDeclaredField("SELF").apply { isAccessible = true }.get(null)
      callerType.getDeclaredMethod("write", DataOutputStream::class.java).apply { isAccessible = true }
        .invoke(self, output)
      output.flush()

      remote.getDeclaredMethod("admit", Socket::class.java).apply { isAccessible = true }
        .invoke(null, accepted)

      assertEquals("legacy connection must be closed before identity is trusted", -1, client.getInputStream().read())
    } finally {
      client.close()
      server.close()
    }
  }


  @Test
  fun incompatibleMajorIsClosedBeforeCallerIdentityIsAccepted() {
    val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
    val client = Socket(InetAddress.getLoopbackAddress(), server.localPort)
    val accepted = server.accept()
    try {
      val key = remote.getDeclaredField("KEY").apply { isAccessible = true }.getLong(null)
      val output = DataOutputStream(client.getOutputStream())
      output.writeLong(key)
      writeVersion.invoke(null, output, 2, 0, 0)
      val callerType = Class.forName("dev.apksim.RemoteBinders\\$Caller")
      val self = callerType.getDeclaredField("SELF").apply { isAccessible = true }.get(null)
      callerType.getDeclaredMethod("write", DataOutputStream::class.java).apply { isAccessible = true }
        .invoke(self, output)
      output.flush()

      remote.getDeclaredMethod("admit", Socket::class.java).apply { isAccessible = true }
        .invoke(null, accepted)

      assertEquals("incompatible major must close the connection", -1, client.getInputStream().read())
    } finally {
      client.close()
      server.close()
    }
  }

}
