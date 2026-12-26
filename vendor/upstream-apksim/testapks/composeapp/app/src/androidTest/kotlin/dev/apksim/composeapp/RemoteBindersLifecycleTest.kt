package dev.apksim.composeapp

import android.os.IBinder
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Regression tests for connection shutdown and frame validation in the cross-app Binder transport. */
class RemoteBindersLifecycleTest {
  private data class PairOfSockets(val connection: Any, val peer: Socket)

  private fun connection(): PairOfSockets {
    val listener = ServerSocket(0)
    val peer = Socket("127.0.0.1", listener.localPort)
    val accepted = listener.accept()
    listener.close()
    val type = Class.forName("dev.apksim.RemoteBinders")
    val connType = type.declaredClasses.single { it.simpleName == "Conn" }
    val ctor = connType.getDeclaredConstructor(Socket::class.java, Int::class.javaPrimitiveType,
      Long::class.javaPrimitiveType).apply { isAccessible = true }
    return PairOfSockets(ctor.newInstance(accepted, -1, 0L), peer)
  }

  private fun field(target: Any, name: String) =
    target.javaClass.getDeclaredField(name).apply { isAccessible = true }

  private fun method(target: Any, name: String, vararg types: Class<*>) =
    target.javaClass.getDeclaredMethod(name, *types).apply { isAccessible = true }

  @Test
  fun closeCompletesAndRemovesEveryPendingReply() {
    val pair = connection()
    try {
      @Suppress("UNCHECKED_CAST")
      val waiting = field(pair.connection, "waiting").get(pair.connection) as MutableMap<Int, CompletableFuture<Any>>
      val pending = CompletableFuture<Any>()
      waiting[41] = pending
      method(pair.connection, "close").invoke(pair.connection)

      assertTrue("close must remove pending transaction registrations", waiting.isEmpty())
      assertTrue("close must wake a synchronous caller", pending.isCompletedExceptionally)
      try {
        pending.join()
        throw AssertionError("pending reply should fail after connection close")
      } catch (_: CompletionException) {
        // Expected: the remote endpoint is gone.
      }
    } finally {
      pair.peer.close()
    }
  }

  @Test
  fun unknownFrameTypeClosesTheConnection() {
    val pair = connection()
    try {
      val out = java.io.DataOutputStream(pair.peer.getOutputStream())
      // The accepted side first reads the caller identity, then framed messages.
      out.writeInt(10001)
      out.writeInt(20002)
      out.writeUTF("dev.apksim.peer")
      out.writeByte(99)
      out.writeInt(1)
      out.writeInt(0)
      out.writeInt(0)
      out.writeInt(0)
      out.writeInt(0) // payload length follows the four transaction header fields
      out.flush()
      method(pair.connection, "start").invoke(pair.connection)

      val closed = field(pair.connection, "closed")
      val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
      while (!(closed.getBoolean(pair.connection)) && System.nanoTime() < deadline) Thread.sleep(10)
      assertTrue("an unknown wire frame must fail closed", closed.getBoolean(pair.connection))
    } finally {
      pair.peer.close()
    }
  }

  @Test
  fun outboundFrameLargerThanLimitIsRejectedBeforeWrite() {
    val pair = connection()
    try {
      val send = method(pair.connection, "send", Int::class.javaPrimitiveType!!,
        Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!,
        Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!, ByteArray::class.java)
      val oversized = ByteArray((16 shl 20) + 1)
      try {
        send.invoke(pair.connection, 1, 1, 0, 0, 0, oversized)
        throw AssertionError("oversized Binder frame must be rejected")
      } catch (e: java.lang.reflect.InvocationTargetException) {
        assertTrue("expected an IOException", e.cause is java.io.IOException)
        assertTrue(e.cause!!.message!!.contains("too large"))
      }
    } finally {
      pair.peer.close()
    }
  }

  @Test
  fun deathRecipientsAreNotNotifiedTwice() {
    val type = Class.forName("dev.apksim.RemoteBinders")
    val proxyType = type.declaredClasses.single { it.simpleName == "Proxy" }
    val ctor = proxyType.getDeclaredConstructor(Int::class.javaPrimitiveType,
      Long::class.javaPrimitiveType, Int::class.javaPrimitiveType).apply { isAccessible = true }
    val proxy = ctor.newInstance(1, 0x1234L, 7)
    val recipients = field(proxy, "recipients")
    @Suppress("UNCHECKED_CAST")
    val list = recipients.get(proxy) as MutableList<IBinder.DeathRecipient>
    val calls = AtomicInteger()
    val done = CountDownLatch(1)
    list.add(IBinder.DeathRecipient {
      calls.incrementAndGet()
      done.countDown()
    })

    method(proxy, "die").invoke(proxy)
    method(proxy, "die").invoke(proxy)

    assertTrue("death callback should be delivered", done.await(3, TimeUnit.SECONDS))
    Thread.sleep(30)
    assertEquals("one endpoint death must notify each recipient once", 1, calls.get())
    assertFalse(proxyType.getMethod("isBinderAlive").invoke(proxy) as Boolean)
  }
}
