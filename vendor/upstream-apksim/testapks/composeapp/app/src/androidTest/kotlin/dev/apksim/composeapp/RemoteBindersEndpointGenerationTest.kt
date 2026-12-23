package dev.apksim.composeapp

import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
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
}
