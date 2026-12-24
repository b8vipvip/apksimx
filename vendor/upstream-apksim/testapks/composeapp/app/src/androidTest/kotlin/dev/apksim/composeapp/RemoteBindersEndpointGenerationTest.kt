package dev.apksim.composeapp

import android.os.Binder
import android.os.Parcel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** A restarted child may reuse an OS port; its fresh endpoint key must still get a new BinderProxy. */
class RemoteBindersEndpointGenerationTest {
  @Test
  fun proxyIdentityIncludesEndpointKeyAndHandle() {
    val type = Class.forName("dev.apksim.RemoteBinders")
    val get = type.getDeclaredMethod("get", String::class.java, Int::class.javaPrimitiveType).apply {
      isAccessible = true
    }
    val first = get.invoke(null, "1:1111111111111111", 7)
    val same = get.invoke(null, "1:1111111111111111", 7)
    val restarted = get.invoke(null, "1:2222222222222222", 7)
    val otherHandle = get.invoke(null, "1:2222222222222222", 8)

    assertSame("same endpoint generation and handle must reuse one proxy", first, same)
    assertNotSame("a restarted process with a new endpoint key must not reuse the stale proxy", first, restarted)
    assertNotSame("different exported Binder handles must have different proxies", restarted, otherHandle)
  }

  @Test
  fun unsupportedProviderBinderOperationMustNotLookLikeSuccess() {
    // Reflection exercises the actual Stub, whose binder onTransact rejects an unknown code.
    // A cross-process caller must never interpret an unimplemented operation as an empty reply.
    val ctx = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
    val authority = "${ctx.packageName}.lifecycle"
    val uri = android.net.Uri.parse("content://$authority")
    val shadows = Class.forName("org.robolectric.shadows.ShadowContentResolver")
    val provider = shadows.getMethod("getProvider", android.net.Uri::class.java).invoke(null, uri)
    assertTrue("test provider must exist", provider != null)
    val info = ctx.packageManager.resolveContentProvider(authority, 0)
    assertTrue("provider info must be available", info != null)
    val cls = Class.forName("dev.apksim.RemoteProviders\$Stub")
    val ctor = cls.getDeclaredConstructor(android.content.ContentProvider::class.java,
      android.content.pm.ProviderInfo::class.java).apply { isAccessible = true }
    val binder = ctor.newInstance(provider, info) as Binder
    val data = Parcel.obtain()
    val reply = Parcel.obtain()
    try {
      data.writeInterfaceToken("dev.apksim.IRemoteProvider")
      data.writeString(uri.toString())
      data.setDataPosition(0)
      // Binder's default path used to return false, which callers could misread as empty success.
      var rejected = false
      try {
        val accepted = binder.transact(987654, data, reply, 0)
        if (!accepted) rejected = true
        else {
          reply.setDataPosition(0)
          reply.readException()
        }
      } catch (e: UnsupportedOperationException) {
        rejected = true
      }
      assertTrue("unknown provider transactions must fail closed", rejected)
    } finally {
      data.recycle()
      reply.recycle()
    }
  }

  @Test
  fun oldEndpointDeathDoesNotInvalidateAReusedPortWithANewKey() {
    val type = Class.forName("dev.apksim.RemoteBinders")
    val get = type.getDeclaredMethod("get", String::class.java, Int::class.javaPrimitiveType).apply {
      isAccessible = true
    }
    val old = get.invoke(null, "1:3333333333333333", 9)
    val current = get.invoke(null, "1:4444444444444444", 9)
    val died = type.getDeclaredMethod("died", Int::class.javaPrimitiveType, Long::class.javaPrimitiveType).apply {
      isAccessible = true
    }
    died.invoke(null, 1, java.lang.Long.parseUnsignedLong("3333333333333333", 16))

    assertFalse("the old endpoint's proxy must be marked dead", old.javaClass.getMethod("isBinderAlive").invoke(old) as Boolean)
    assertTrue("death of the old generation must not invalidate the new endpoint", current.javaClass.getMethod("isBinderAlive").invoke(current) as Boolean)
    assertSame("the current generation remains cached", current,
      get.invoke(null, "1:4444444444444444", 9))
  }
}
