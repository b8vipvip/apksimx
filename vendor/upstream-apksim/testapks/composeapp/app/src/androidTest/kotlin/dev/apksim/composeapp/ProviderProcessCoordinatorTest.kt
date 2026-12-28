package dev.apksim.composeapp

import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Single-flight startup, observable lifecycle and restart contract for secondary provider processes. */
class ProviderProcessCoordinatorTest {
  private data class Harness(
    val coordinator: Any,
    val coordinatorType: Class<*>,
    val starterCalls: AtomicInteger,
    val alive: AtomicBoolean,
  )

  private fun harness(failStart: Boolean = false, startDelayMs: Long = 100L, readyDelayMs: Long = 0L): Harness {
    val loader = javaClass.classLoader
    val planType = Class.forName("dev.apksim.ProcessExecutionPlan", true, loader)
    val componentType = Class.forName("dev.apksim.ProcessExecutionPlan\$Component", true, loader)
    val component = componentType.getConstructor(String::class.java, String::class.java, String::class.java)
      .newInstance("provider", "com.example.app.RemoteProvider", ":remote")
    val plan = planType.getConstructor(String::class.java, String::class.java, java.util.List::class.java)
      .newInstance("com.example.app", "com.example.app", listOf(component))

    val coordinatorType = Class.forName("dev.apksim.ProviderProcessCoordinator", true, loader)
    val childType = Class.forName("dev.apksim.ProviderProcessCoordinator\$ChildProcess", true, loader)
    val starterType = Class.forName("dev.apksim.ProviderProcessCoordinator\$Starter", true, loader)
    val calls = AtomicInteger()
    val alive = AtomicBoolean(false)
    val child = Proxy.newProxyInstance(loader, arrayOf(childType)) { _, method, _ ->
      when (method.name) {
        "pid" -> 4242L
        "isAlive" -> alive.get()
        "stop" -> { alive.set(false); null }
        "toString" -> "fake-child-process"
        else -> null
      }
    }
    val starter = Proxy.newProxyInstance(loader, arrayOf(starterType)) { _, method, _ ->
      when (method.name) {
        "start" -> {
          calls.incrementAndGet()
          if (failStart) throw IllegalStateException("synthetic launch failure")
          alive.set(true)
          Thread.sleep(startDelayMs)
          child
        }
        "awaitReady" -> { if (readyDelayMs > 0) Thread.sleep(readyDelayMs); null }
        "toString" -> "fake-provider-starter"
        else -> null
      }
    }
    val coordinator = coordinatorType.getConstructor(planType, starterType).newInstance(plan, starter)
    return Harness(coordinator, coordinatorType, calls, alive)
  }

  @Test
  fun concurrentFirstRequestsShareOneProcessStartupAndDeadChildCanRestart() {
    val h = harness()
    val ensure = h.coordinatorType.getMethod("ensureReady", String::class.java, Duration::class.java)
    val executor = Executors.newFixedThreadPool(8)
    try {
      val tasks = (1..8).map {
        CompletableFuture.supplyAsync({
          ensure.invoke(h.coordinator, "com.example.app:remote", Duration.ofSeconds(5))
        }, executor)
      }
      val statuses = tasks.map { it.get(10, TimeUnit.SECONDS) }
      assertEquals("only one child should be launched for concurrent first use", 1, h.starterCalls.get())
      statuses.forEach { status ->
        assertEquals("READY", status.javaClass.getMethod("state").invoke(status).toString())
        assertEquals(4242L, status.javaClass.getMethod("pid").invoke(status))
      }

      h.alive.set(false)
      val statusMethod = h.coordinatorType.getMethod("status", String::class.java)
      val crashed = statusMethod.invoke(h.coordinator, "com.example.app:remote")
      assertEquals("CRASHED", crashed.javaClass.getMethod("state").invoke(crashed).toString())

      val restarted = ensure.invoke(h.coordinator, "com.example.app:remote", Duration.ofSeconds(5))
      assertEquals("READY", restarted.javaClass.getMethod("state").invoke(restarted).toString())
      assertEquals("crashed process should be started again", 2, h.starterCalls.get())
      assertEquals(2L, restarted.javaClass.getMethod("generation").invoke(restarted))
    } finally {
      executor.shutdownNow()
      (h.coordinator as AutoCloseable).close()
    }
  }

  @Test
  fun startupTimeoutIncludesSlowProcessCreationAndStopsLateChild() {
    val h = harness(startDelayMs = 500)
    val ensure = h.coordinatorType.getMethod("ensureReady", String::class.java, Duration::class.java)
    val started = System.nanoTime()
    try {
      try {
        ensure.invoke(h.coordinator, "com.example.app:remote", Duration.ofMillis(50))
        throw AssertionError("slow process creation must respect the caller's startup deadline")
      } catch (expected: InvocationTargetException) {
        assertTrue(expected.cause is java.util.concurrent.TimeoutException)
      }
      val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
      assertTrue("ensureReady must not block in Starter.start beyond its timeout (elapsed=${elapsedMs}ms)", elapsedMs < 300)
      Thread.sleep(650)
      val status = h.coordinatorType.getMethod("status", String::class.java)
        .invoke(h.coordinator, "com.example.app:remote")
      assertEquals("a child that becomes available after its startup deadline must not become READY",
        "CRASHED", status.javaClass.getMethod("state").invoke(status).toString())
      assertTrue("late child must be stopped", !h.alive.get())
    } finally {
      (h.coordinator as AutoCloseable).close()
    }
  }

  @Test
  fun closeStopsAChildThatIsStillWaitingForApplicationReady() {
    val h = harness(readyDelayMs = 5_000)
    val ensure = h.coordinatorType.getMethod("ensureReady", String::class.java, Duration::class.java)
    val executor = Executors.newSingleThreadExecutor()
    try {
      val pending = CompletableFuture.supplyAsync({
        try {
          ensure.invoke(h.coordinator, "com.example.app:remote", Duration.ofSeconds(10))
        } catch (e: Exception) {
          throw RuntimeException(e)
        }
      }, executor)
      val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
      while (h.starterCalls.get() == 0 && System.nanoTime() < deadline) Thread.sleep(5)
      assertEquals(1, h.starterCalls.get())
      // Wait until Starter.start has returned and the coordinator has published its ChildProcess
      // handle. Closing during the earlier start() call cannot stop a handle it has not received.
      val statusMethod = h.coordinatorType.getMethod("status", String::class.java)
      val childDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
      var publishedPid = -1L
      while (publishedPid < 0 && System.nanoTime() < childDeadline) {
        val status = statusMethod.invoke(h.coordinator, "com.example.app:remote")
        publishedPid = status.javaClass.getMethod("pid").invoke(status) as Long
        if (publishedPid < 0) Thread.sleep(5)
      }
      assertEquals("child handle must be published while startup is waiting for READY", 4242L, publishedPid)
      (h.coordinator as AutoCloseable).close()
      assertTrue("close must stop a child that has not reached READY", !h.alive.get())
      try {
        pending.get(2, TimeUnit.SECONDS)
        throw AssertionError("closing the coordinator must fail pending startup")
      } catch (_: java.util.concurrent.ExecutionException) {
        // Expected: close completes the shared startup future exceptionally.
      }
    } finally {
      executor.shutdownNow()
      (h.coordinator as AutoCloseable).close()
    }
  }

  @Test
  fun startupFailureIsObservableAndDoesNotBecomeReady() {
    val h = harness(failStart = true)
    val ensure = h.coordinatorType.getMethod("ensureReady", String::class.java, Duration::class.java)
    try {
      try {
        ensure.invoke(h.coordinator, "com.example.app:remote", Duration.ofSeconds(2))
        throw AssertionError("startup failure must be propagated")
      } catch (expected: InvocationTargetException) {
        assertTrue(expected.cause is IllegalStateException)
        assertTrue(expected.cause!!.message!!.contains("synthetic launch failure"))
      }
      val status = h.coordinatorType.getMethod("status", String::class.java)
        .invoke(h.coordinator, "com.example.app:remote")
      assertEquals("FAILED", status.javaClass.getMethod("state").invoke(status).toString())
      assertEquals(1, h.starterCalls.get())
    } finally {
      (h.coordinator as AutoCloseable).close()
    }
  }

  @Test
  fun rejectsMainAndUndeclaredProcessesAndClosesOwnedChild() {
    val h = harness()
    val ensure = h.coordinatorType.getMethod("ensureReady", String::class.java, Duration::class.java)
    try {
      for (name in listOf("com.example.app", "com.example.app:missing")) {
        try {
          ensure.invoke(h.coordinator, name, Duration.ofSeconds(1))
          throw AssertionError("invalid process must be rejected: $name")
        } catch (expected: InvocationTargetException) {
          assertTrue(expected.cause is IllegalArgumentException)
        }
      }
      assertEquals(0, h.starterCalls.get())
      ensure.invoke(h.coordinator, "com.example.app:remote", Duration.ofSeconds(5))
      (h.coordinator as AutoCloseable).close()
      assertTrue("close must stop the owned child", !h.alive.get())
      val status = h.coordinatorType.getMethod("status", String::class.java)
        .invoke(h.coordinator, "com.example.app:remote")
      assertEquals("STOPPED", status.javaClass.getMethod("state").invoke(status).toString())
    } finally {
      (h.coordinator as AutoCloseable).close()
    }
  }
}
