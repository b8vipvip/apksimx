package dev.apksim.composeapp

import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.function.Consumer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Single-flight startup, observable lifecycle and restart contract for secondary provider processes. */
class ProviderProcessCoordinatorTest {
  private data class Harness(
    val coordinator: Any,
    val coordinatorType: Class<*>,
    val starterCalls: AtomicInteger,
    val lastStartedGeneration: AtomicLong,
    val alive: AtomicBoolean,
    val exitListener: AtomicReference<Consumer<String>?>,
  )

  private fun harness(
    componentKind: String = "provider",
    failStart: Boolean = false,
    startDelayMs: Long = 100L,
    startEntered: CountDownLatch? = null,
    releaseStart: CountDownLatch? = null,
    readyDelayMs: Long = 0L,
    readyEntered: CountDownLatch? = null,
    releaseReady: CountDownLatch? = null,
    stopEntered: CountDownLatch? = null,
    releaseStop: CountDownLatch? = null,
    failReady: Boolean = false,
    failStop: AtomicBoolean? = null,
  ): Harness {
    val loader = javaClass.classLoader
    val planType = Class.forName("dev.apksim.ProcessExecutionPlan", true, loader)
    val componentType = Class.forName("dev.apksim.ProcessExecutionPlan\$Component", true, loader)
    val component = componentType.getConstructor(String::class.java, String::class.java, String::class.java)
      .newInstance(componentKind, "com.example.app.Remote${componentKind.replaceFirstChar { it.uppercase() }}", ":remote")
    val plan = planType.getConstructor(String::class.java, String::class.java, java.util.List::class.java)
      .newInstance("com.example.app", "com.example.app", listOf(component))

    val coordinatorType = Class.forName("dev.apksim.ProviderProcessCoordinator", true, loader)
    val childType = Class.forName("dev.apksim.ProviderProcessCoordinator\$ChildProcess", true, loader)
    val starterType = Class.forName("dev.apksim.ProviderProcessCoordinator\$Starter", true, loader)
    val calls = AtomicInteger()
    val lastStartedGeneration = AtomicLong()
    val alive = AtomicBoolean(false)
    val exitListener = AtomicReference<Consumer<String>?>(null)
    val child = Proxy.newProxyInstance(loader, arrayOf(childType)) { _, method, args ->
      when (method.name) {
        "pid" -> 4242L
        "isAlive" -> alive.get()
        "stop" -> {
          stopEntered?.countDown()
          releaseStop?.await(10, TimeUnit.SECONDS)
          if (failStop?.get() == true) throw IllegalStateException("synthetic stop failure")
          alive.set(false)
          exitListener.get()?.accept("synthetic stop exit")
          null
        }
        "onExit" -> {
          @Suppress("UNCHECKED_CAST")
          exitListener.set(args!![0] as Consumer<String>)
          null
        }
        "toString" -> "fake-child-process"
        else -> null
      }
    }
    val starter = Proxy.newProxyInstance(loader, arrayOf(starterType)) { _, method, args ->
      when (method.name) {
        "start" -> {
          calls.incrementAndGet()
          if (args != null && args.size > 1 && args[1] is Long) lastStartedGeneration.set(args[1] as Long)
          if (failStart) throw IllegalStateException("synthetic launch failure")
          alive.set(true)
          startEntered?.countDown()
          if (releaseStart != null) {
            try { releaseStart.await(10, TimeUnit.SECONDS) }
            catch (_: InterruptedException) { releaseStart.await(10, TimeUnit.SECONDS) }
          }
          if (startDelayMs > 0) Thread.sleep(startDelayMs)
          child
        }
        "awaitReady" -> {
          readyEntered?.countDown()
          releaseReady?.await(10, TimeUnit.SECONDS)
          if (readyDelayMs > 0) Thread.sleep(readyDelayMs)
          if (failReady) throw IllegalStateException("synthetic READY failure")
          null
        }
        "toString" -> "fake-provider-starter"
        else -> null
      }
    }
    val coordinator = coordinatorType.getConstructor(planType, starterType).newInstance(plan, starter)
    return Harness(coordinator, coordinatorType, calls, lastStartedGeneration, alive, exitListener)
  }

  @Test
  fun coordinatorStartsASecondaryServiceProcessWithoutProviderMetadata() {
    val h = harness(componentKind = "service")
    try {
      val status = h.coordinatorType.getMethod("ensureReady", String::class.java, Duration::class.java)
        .invoke(h.coordinator, "com.example.app:remote", Duration.ofSeconds(5))
      assertEquals("READY", status.javaClass.getMethod("state").invoke(status).toString())
      assertEquals(1, h.starterCalls.get())
    } finally {
      (h.coordinator as AutoCloseable).close()
    }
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

      val firstExitListener = h.exitListener.get() ?: throw AssertionError("first generation exit callback missing")
      h.alive.set(false)
      val statusMethod = h.coordinatorType.getMethod("status", String::class.java)
      val crashed = statusMethod.invoke(h.coordinator, "com.example.app:remote")
      assertEquals("CRASHED", crashed.javaClass.getMethod("state").invoke(crashed).toString())

      val restarted = ensure.invoke(h.coordinator, "com.example.app:remote", Duration.ofSeconds(5))
      assertEquals("READY", restarted.javaClass.getMethod("state").invoke(restarted).toString())
      assertEquals("crashed process should be started again", 2, h.starterCalls.get())
      assertEquals(2L, restarted.javaClass.getMethod("generation").invoke(restarted))
      // A delayed exit notification from generation one cannot invalidate generation two.
      firstExitListener.accept("stale exit")
      val afterStaleExit = statusMethod.invoke(h.coordinator, "com.example.app:remote")
      assertEquals("READY", afterStaleExit.javaClass.getMethod("state").invoke(afterStaleExit).toString())
      assertEquals(2L, afterStaleExit.javaClass.getMethod("generation").invoke(afterStaleExit))
    } finally {
      executor.shutdownNow()
      (h.coordinator as AutoCloseable).close()
    }
  }

  @Test
  fun observedChildExitIsPublishedOutsideSlotLockAndStaleGenerationIsIgnored() {
    val h = harness(startDelayMs = 0)
    val ensure = h.coordinatorType.getMethod("ensureReady", String::class.java, Duration::class.java)
    val events = java.util.concurrent.CopyOnWriteArrayList<Any>()
    val eventType = Class.forName("dev.apksim.ProviderProcessCoordinator\$ExitEvent")
    val listenerType = java.util.function.Consumer::class.java
    val listener = java.util.function.Consumer<Any> { event ->
      events.add(event)
      // Calling status from inside the observer must not deadlock on the slot monitor.
      val status = h.coordinatorType.getMethod("status", String::class.java)
        .invoke(h.coordinator, "com.example.app:remote")
      assertEquals("CRASHED", status.javaClass.getMethod("state").invoke(status).toString())
    }
    val registration = h.coordinatorType.getMethod("addExitListener", listenerType)
      .invoke(h.coordinator, listener) as AutoCloseable
    try {
      ensure.invoke(h.coordinator, "com.example.app:remote", Duration.ofSeconds(5))
      val firstExit = h.exitListener.get() ?: throw AssertionError("child exit callback missing")
      h.alive.set(false)
      firstExit.accept("child process crashed")
      assertEquals("one active generation exit must be published", 1, events.size)
      val event = events.single()
      assertEquals("com.example.app:remote", event.javaClass.getMethod("processName").invoke(event))
      assertEquals(1L, event.javaClass.getMethod("generation").invoke(event))
      assertEquals("child process crashed", event.javaClass.getMethod("reason").invoke(event))

      ensure.invoke(h.coordinator, "com.example.app:remote", Duration.ofSeconds(5))
      firstExit.accept("late stale-generation callback")
      assertEquals("late exit from a replaced generation must not be published", 1, events.size)
    } finally {
      registration.close()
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
  fun lateReadyReturnIsNotPublishedEvenWhenStarterIgnoresItsTimeout() {
    val entered = CountDownLatch(1)
    val release = CountDownLatch(1)
    val h = harness(startDelayMs = 0, readyEntered = entered, releaseReady = release)
    val ensure = h.coordinatorType.getMethod("ensureReady", String::class.java, Duration::class.java)
    val executor = Executors.newSingleThreadExecutor()
    try {
      val pending = CompletableFuture.supplyAsync({
        ensure.invoke(h.coordinator, "com.example.app:remote", Duration.ofSeconds(1))
      }, executor)
      assertTrue("startup must enter awaitReady", entered.await(2, TimeUnit.SECONDS))
      try {
        pending.get(3, TimeUnit.SECONDS)
        throw AssertionError("late READY must not satisfy the original request")
      } catch (expected: java.util.concurrent.ExecutionException) {
        assertTrue((expected.cause as? InvocationTargetException)?.cause is java.util.concurrent.TimeoutException)
      }
      release.countDown()
      val statusMethod = h.coordinatorType.getMethod("status", String::class.java)
      val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
      var status = statusMethod.invoke(h.coordinator, "com.example.app:remote")
      while (status.javaClass.getMethod("state").invoke(status).toString() == "STARTING" &&
          System.nanoTime() < deadline) {
        Thread.sleep(5)
        status = statusMethod.invoke(h.coordinator, "com.example.app:remote")
      }
      assertEquals("CRASHED", status.javaClass.getMethod("state").invoke(status).toString())
      assertTrue("cleanup exit callback must not overwrite the startup deadline diagnostic",
        (status.javaClass.getMethod("lastError").invoke(status) as String).contains("deadline expired"))
      assertEquals(-1L, status.javaClass.getMethod("pid").invoke(status))
      assertTrue("late READY child must be stopped", !h.alive.get())
    } finally {
      release.countDown()
      (h.coordinator as AutoCloseable).close()
      executor.shutdownNow()
    }
  }

  @Test
  fun observedExitDuringStartupFailsWaiterBeforeReadyWaitReturns() {
    val entered = CountDownLatch(1)
    val release = CountDownLatch(1)
    val h = harness(startDelayMs = 0, readyEntered = entered, releaseReady = release)
    val ensure = h.coordinatorType.getMethod("ensureReady", String::class.java, Duration::class.java)
    val executor = Executors.newSingleThreadExecutor()
    try {
      val pending = CompletableFuture.supplyAsync({
        ensure.invoke(h.coordinator, "com.example.app:remote", Duration.ofSeconds(8))
      }, executor)
      assertTrue(entered.await(2, TimeUnit.SECONDS))
      h.alive.set(false)
      val listener = h.exitListener.get() ?: throw AssertionError("startup did not register child exit callback")
      listener.accept("synthetic supervised exit")
      try {
        pending.get(2, TimeUnit.SECONDS)
        throw AssertionError("an observed exit must wake the startup waiter")
      } catch (expected: java.util.concurrent.ExecutionException) {
        val failure = (expected.cause as? InvocationTargetException)?.cause
        assertTrue(failure is IllegalStateException)
        assertTrue(failure!!.message!!.contains("synthetic supervised exit"))
      }
      val status = h.coordinatorType.getMethod("status", String::class.java)
        .invoke(h.coordinator, "com.example.app:remote")
      assertEquals("CRASHED", status.javaClass.getMethod("state").invoke(status).toString())
      assertEquals("synthetic supervised exit", status.javaClass.getMethod("lastError").invoke(status))
    } finally {
      release.countDown()
      (h.coordinator as AutoCloseable).close()
      executor.shutdownNow()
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
  fun closingSlowChildDoesNotHoldSlotMonitorOrDelayStoppedState() {
    val stopEntered = CountDownLatch(1)
    val releaseStop = CountDownLatch(1)
    val h = harness(startDelayMs = 0, stopEntered = stopEntered, releaseStop = releaseStop)
    val ensure = h.coordinatorType.getMethod("ensureReady", String::class.java, Duration::class.java)
    val statusMethod = h.coordinatorType.getMethod("status", String::class.java)
    val executor = Executors.newFixedThreadPool(2)
    try {
      ensure.invoke(h.coordinator, "com.example.app:remote", Duration.ofSeconds(5))
      val closing = CompletableFuture.runAsync({ (h.coordinator as AutoCloseable).close() }, executor)
      assertTrue("close must attempt to stop the child", stopEntered.await(2, TimeUnit.SECONDS))
      assertTrue("slow stop is still in progress", !closing.isDone)
      val status = CompletableFuture.supplyAsync({
        statusMethod.invoke(h.coordinator, "com.example.app:remote")
      }, executor).get(2, TimeUnit.SECONDS)
      assertEquals("STOPPED", status.javaClass.getMethod("state").invoke(status).toString())
      assertEquals(-1L, status.javaClass.getMethod("pid").invoke(status))
      releaseStop.countDown()
      closing.get(2, TimeUnit.SECONDS)
      assertTrue(!h.alive.get())
    } finally {
      releaseStop.countDown()
      (h.coordinator as AutoCloseable).close()
      executor.shutdownNow()
    }
  }

  @Test
  fun closeFailsStartupWaiterBeforeSlowChildStopCompletes() {
    val readyEntered = CountDownLatch(1)
    val releaseReady = CountDownLatch(1)
    val stopEntered = CountDownLatch(1)
    val releaseStop = CountDownLatch(1)
    val h = harness(startDelayMs = 0, readyEntered = readyEntered, releaseReady = releaseReady,
      stopEntered = stopEntered, releaseStop = releaseStop)
    val ensure = h.coordinatorType.getMethod("ensureReady", String::class.java, Duration::class.java)
    val executor = Executors.newFixedThreadPool(2)
    try {
      val pending = CompletableFuture.supplyAsync({
        ensure.invoke(h.coordinator, "com.example.app:remote", Duration.ofSeconds(10))
      }, executor)
      assertTrue(readyEntered.await(2, TimeUnit.SECONDS))
      val closing = CompletableFuture.runAsync({ (h.coordinator as AutoCloseable).close() }, executor)
      assertTrue(stopEntered.await(2, TimeUnit.SECONDS))
      assertTrue(!closing.isDone)
      try {
        pending.get(2, TimeUnit.SECONDS)
        throw AssertionError("close must fail startup while child stop is still blocked")
      } catch (expected: java.util.concurrent.ExecutionException) {
        val cause = (expected.cause as? InvocationTargetException)?.cause
        assertTrue(cause is IllegalStateException)
        assertTrue(cause!!.message!!.contains("closed"))
      }
      releaseStop.countDown()
      closing.get(2, TimeUnit.SECONDS)
    } finally {
      releaseReady.countDown()
      releaseStop.countDown()
      (h.coordinator as AutoCloseable).close()
      executor.shutdownNow()
    }
  }

  @Test
  fun failedStopRetainsLiveChildAndPreventsOverlappingReplacement() {
    val stopFails = AtomicBoolean(true)
    val h = harness(startDelayMs = 0, failReady = true, failStop = stopFails)
    val ensure = h.coordinatorType.getMethod("ensureReady", String::class.java, Duration::class.java)
    val statusMethod = h.coordinatorType.getMethod("status", String::class.java)
    try {
      try {
        ensure.invoke(h.coordinator, "com.example.app:remote", Duration.ofSeconds(5))
        throw AssertionError("synthetic READY failure must be propagated")
      } catch (expected: InvocationTargetException) {
        assertTrue(expected.cause!!.message!!.contains("synthetic READY failure"))
      }
      val failed = statusMethod.invoke(h.coordinator, "com.example.app:remote")
      assertEquals("FAILED", failed.javaClass.getMethod("state").invoke(failed).toString())
      assertEquals(4242L, failed.javaClass.getMethod("pid").invoke(failed))
      assertTrue("unreaped child must remain observable", h.alive.get())
      try {
        ensure.invoke(h.coordinator, "com.example.app:remote", Duration.ofSeconds(2))
        throw AssertionError("must not start a second child while failed child is still alive")
      } catch (expected: InvocationTargetException) {
        assertTrue(expected.cause!!.message!!.contains("still alive"))
      }
      assertEquals(1, h.starterCalls.get())
      stopFails.set(false)
      (h.coordinator as AutoCloseable).close()
      assertTrue("close must retry termination of previously unreaped child", !h.alive.get())
    } finally {
      stopFails.set(false)
      (h.coordinator as AutoCloseable).close()
    }
  }

  @Test
  fun rejectedStartupSubmissionCompletesTheSharedAttempt() {
    val h = harness()
    try {
      // Deterministically simulate the executor half of concurrent close(), before the
      // coordinator's slot cleanup has run. No worker may be submitted to this executor.
      val field = h.coordinatorType.getDeclaredField("startupExecutor")
      field.isAccessible = true
      (field.get(h.coordinator) as java.util.concurrent.ExecutorService).shutdownNow()
      val ensure = h.coordinatorType.getMethod("ensureReady", String::class.java, Duration::class.java)
      try {
        ensure.invoke(h.coordinator, "com.example.app:remote", Duration.ofSeconds(2))
        throw AssertionError("rejected startup must fail explicitly")
      } catch (expected: InvocationTargetException) {
        assertTrue(expected.cause is IllegalStateException)
        assertTrue(expected.cause!!.message!!.contains("coordinator closed"))
      }
      val status = h.coordinatorType.getMethod("status", String::class.java)
        .invoke(h.coordinator, "com.example.app:remote")
      assertEquals("STOPPED", status.javaClass.getMethod("state").invoke(status).toString())
      assertEquals(0, h.starterCalls.get())
    } finally {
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
  @Test
  fun closeRacingWithChildLaunchStopsTheLateReturnedHandle() {
    val entered = CountDownLatch(1)
    val release = CountDownLatch(1)
    val h = harness(startDelayMs = 0, startEntered = entered, releaseStart = release)
    val ensure = h.coordinatorType.getMethod("ensureReady", String::class.java, Duration::class.java)
    val executor = Executors.newSingleThreadExecutor()
    try {
      val pending = CompletableFuture.supplyAsync({
        try { ensure.invoke(h.coordinator, "com.example.app:remote", Duration.ofSeconds(8)) }
        catch (error: Exception) { throw RuntimeException(error) }
      }, executor)
      assertTrue("starter must enter its child launch", entered.await(2, TimeUnit.SECONDS))
      assertTrue("child process exists before its handle is returned", h.alive.get())
      (h.coordinator as AutoCloseable).close()
      release.countDown()
      val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
      while (h.alive.get() && System.nanoTime() < deadline) Thread.sleep(5)
      assertTrue("late child handle must be stopped after close", !h.alive.get())
      try {
        pending.get(2, TimeUnit.SECONDS)
        throw AssertionError("a launch racing with close must never publish READY")
      } catch (_: java.util.concurrent.ExecutionException) { }
      val status = h.coordinatorType.getMethod("status", String::class.java)
        .invoke(h.coordinator, "com.example.app:remote")
      assertEquals("STOPPED", status.javaClass.getMethod("state").invoke(status).toString())
    } finally {
      release.countDown()
      executor.shutdownNow()
      (h.coordinator as AutoCloseable).close()
    }
  }


  @Test
  fun coordinatorPassesEachMonotonicGenerationToTheChildStarter() {
    val h = harness(startDelayMs = 0)
    val ensure = h.coordinatorType.getMethod("ensureReady", String::class.java, Duration::class.java)
    val process = "com.example.app:remote"
    try {
      ensure.invoke(h.coordinator, process, Duration.ofSeconds(5))
      assertEquals(1L, h.lastStartedGeneration.get())
      h.alive.set(false)
      h.coordinatorType.getMethod("status", String::class.java).invoke(h.coordinator, process)
      ensure.invoke(h.coordinator, process, Duration.ofSeconds(5))
      assertEquals(2L, h.lastStartedGeneration.get())
    } finally {
      (h.coordinator as AutoCloseable).close()
    }
  }

}
