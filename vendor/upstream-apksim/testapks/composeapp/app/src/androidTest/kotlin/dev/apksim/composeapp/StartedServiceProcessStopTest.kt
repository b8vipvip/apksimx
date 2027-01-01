package dev.apksim.composeapp

import android.app.Application
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** stopService must be delivered to the child JVM that owns the started Service instance. */
@RunWith(AndroidJUnit4::class)
class StartedServiceProcessStopTest {
  private fun startBackgroundWork(app: Application): Any {
    // Match Host.run's startup ordering: establish the persistent app data slot before
    // LocalProviderProcesses derives the shared slot name and creates child endpoints.
    Class.forName("dev.apksim.Host")
      .getDeclaredMethod("usePersistentDataDir", Application::class.java)
      .apply { isAccessible = true }
      .invoke(null, app)
    val processes = Class.forName("dev.apksim.LocalProviderProcesses")
    processes.getDeclaredMethod("install", Application::class.java).apply { isAccessible = true }
      .invoke(null, app)
    val type = Class.forName("dev.apksim.BackgroundWork")
    return type.getDeclaredConstructor(Application::class.java).apply { isAccessible = true }.newInstance(app)
  }

  private fun tick(work: Any) {
    work.javaClass.getDeclaredMethod("tick").apply { isAccessible = true }.invoke(work)
  }

  private fun ensureOtherProcessReady() {
    // Start the real child Host before enqueueing Service work. This separates process bootstrap
    // failures from Binder dispatch / Service lifecycle failures.
    val processes = Class.forName("dev.apksim.LocalProviderProcesses")
    processes.getDeclaredMethod("ensureReady", String::class.java)
      .apply { isAccessible = true }
      .invoke(null, "dev.apksim.composeapp:other")
  }

  private fun closeBackgroundWork() {
    Class.forName("dev.apksim.LocalProviderProcesses")
      .getDeclaredMethod("close").apply { isAccessible = true }.invoke(null)
  }

  @Test
  fun childStartCommandReturnsActualStartModeAndStartIdToParent() {
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    val app = context.applicationContext as Application
    startBackgroundWork(app)
    try {
      ensureOtherProcessReady()
      val component = ComponentName(context, OtherProcessBoundService::class.java)
      val processName = context.packageManager.getServiceInfo(component, 0).processName
      val processes = Class.forName("dev.apksim.LocalProviderProcesses")
      val control = processes.getDeclaredMethod("acquireServiceControl", String::class.java)
        .apply { isAccessible = true }.invoke(null, processName) as IBinder
      val controlType = Class.forName("dev.apksim.ChildServiceControlBinder")
      val start = controlType.getMethod("startService", IBinder::class.java, Intent::class.java)
      val stop = controlType.getMethod("stopService", IBinder::class.java, Intent::class.java)
      val modes = listOf(Service.START_NOT_STICKY, Service.START_STICKY, Service.START_REDELIVER_INTENT)
      val modeFile = Class.forName("dev.apksim.Host").getDeclaredMethod("dataDir")
        .apply { isAccessible = true }.invoke(null) as java.nio.file.Path
      val modeLog = modeFile.resolve("files/other-process-bound-service-start-modes").toFile()
      modeLog.delete()

      modes.forEachIndexed { index, expectedMode ->
        val intent = Intent(context, OtherProcessBoundService::class.java)
          .putExtra("requestedStartMode", expectedMode)
          .putExtra("marker", "mode-$expectedMode")
        val result = start.invoke(null, control, intent)
        assertEquals("the child must return the Service's onStartCommand mode", expectedMode,
          result.javaClass.getMethod("startMode").invoke(result) as Int)
        assertEquals("start IDs must remain monotonic across different return modes", index + 1,
          result.javaClass.getMethod("startId").invoke(result) as Int)
      }

      assertEquals(
        "the child Service must have received every start mode in order",
        modes.mapIndexed { index, mode -> "${index + 1}|$mode" },
        modeLog.readLines()
      )
      assertTrue("stopService must clear the started reference",
        stop.invoke(null, control, Intent(context, OtherProcessBoundService::class.java)) as Boolean)
    } finally {
      closeBackgroundWork()
    }
  }

  @Test
  fun childStopSelfClearsParentStickyRestartRecordEvenWhenItRacesStartReply() {
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    val app = context.applicationContext as Application
    val work = startBackgroundWork(app)
    try {
      ensureOtherProcessReady()
      val component = ComponentName(context, OtherProcessBoundService::class.java)
      val processName = context.packageManager.getServiceInfo(component, 0).processName
      val processes = Class.forName("dev.apksim.LocalProviderProcesses")
      val recordsField = processes.getDeclaredField("REMOTE_STARTED_SERVICES").apply { isAccessible = true }
      @Suppress("UNCHECKED_CAST")
      val records = recordsField.get(null) as MutableMap<String, Any>
      val key = "$processName|${component.flattenToString()}"
      records.remove(key)

      val sticky = Intent(context, OtherProcessBoundService::class.java)
        .putExtra("requestedStartMode", Service.START_STICKY)
        .putExtra("marker", "sticky-ledger")
      assertTrue(context.startService(sticky) != null)
      tick(work)
      waitFor("parent sticky restart record", { "records=$records; childLogs=${childProcessLogs()}" }) {
        records.containsKey(key)
      }
      val saved = records[key]!!
      assertEquals(Service.START_STICKY, saved.javaClass.getMethod("startMode").invoke(saved) as Int)

      // stopSelf runs inside onStartCommand, before the synchronous Binder start reply
      // reaches the parent. The callback must retain this event and apply it when armed.
      val selfStopping = Intent(context, OtherProcessBoundService::class.java)
        .putExtra("requestedStartMode", Service.START_STICKY)
        .putExtra("marker", "self-stop")
        .putExtra("stopSelfImmediately", true)
      assertTrue(context.startService(selfStopping) != null)
      tick(work)
      waitFor("stopSelf to remove the parent restart record", {
        "records=$records; childLogs=${childProcessLogs()}"
      }) { !records.containsKey(key) }
    } finally {
      closeBackgroundWork()
    }
  }

  @Test
  fun redeliverServiceRestartsInNewChildGenerationWithLastIntent() {
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    val app = context.applicationContext as Application
    val work = startBackgroundWork(app)
    try {
      ensureOtherProcessReady()
      val component = ComponentName(context, OtherProcessBoundService::class.java)
      val processName = context.packageManager.getServiceInfo(component, 0).processName
      val hostDataDir = Class.forName("dev.apksim.Host").getDeclaredMethod("dataDir")
        .apply { isAccessible = true }.invoke(null) as java.nio.file.Path
      val started = hostDataDir.resolve("files/other-process-bound-service-started").toFile()
      val flags = hostDataDir.resolve("files/other-process-bound-service-start-flags").toFile()
      started.delete()
      flags.delete()

      val redeliver = Intent(context, OtherProcessBoundService::class.java)
        .putExtra("requestedStartMode", Service.START_REDELIVER_INTENT)
        .putExtra("marker", "redelivery-proof")
      assertTrue(context.startService(redeliver) != null)
      tick(work)
      waitFor("initial redeliver start", { "started=${describe(started)}; childLogs=${childProcessLogs()}" }) {
        started.isFile && started.readLines().contains("redelivery-proof|1")
      }

      val processes = Class.forName("dev.apksim.LocalProviderProcesses")
      val session = processes.getDeclaredField("session").apply { isAccessible = true }.get(null)!!
      val coordinator = session.javaClass.getDeclaredMethod("coordinator").apply { isAccessible = true }
        .invoke(session)
      val statusMethod = coordinator.javaClass.getMethod("status", String::class.java)
      val firstGeneration = statusMethod.invoke(coordinator, processName)
        .javaClass.getMethod("generation").invoke(statusMethod.invoke(coordinator, processName)) as Long
      val slots = coordinator.javaClass.getDeclaredField("slots").apply { isAccessible = true }
        .get(coordinator) as Map<*, *>
      val slot = slots[processName]!!
      val child = slot.javaClass.getDeclaredField("process").apply { isAccessible = true }.get(slot)!!
      child.javaClass.getDeclaredMethod("stop").apply { isAccessible = true }.invoke(child)

      waitFor("START_REDELIVER_INTENT after child process death", {
        val status = statusMethod.invoke(coordinator, processName)
        "started=${describe(started)}; generation=${status.javaClass.getMethod("generation").invoke(status)}; " +
          "state=${status.javaClass.getMethod("state").invoke(status)}; childLogs=${childProcessLogs()}"
      }) {
        val status = statusMethod.invoke(coordinator, processName)
        val generation = status.javaClass.getMethod("generation").invoke(status) as Long
        started.isFile && started.readLines().count { it == "redelivery-proof|1" } >= 2
          && flags.isFile && flags.readLines().contains("1|${Service.START_FLAG_REDELIVERY}")
          && generation > firstGeneration
      }
    } finally {
      closeBackgroundWork()
    }
  }

  @Test
  fun stickyServiceRestartsWithComponentOnlyIntentAfterChildProcessDeath() {
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    val app = context.applicationContext as Application
    val work = startBackgroundWork(app)
    try {
      ensureOtherProcessReady()
      val component = ComponentName(context, OtherProcessBoundService::class.java)
      val processName = context.packageManager.getServiceInfo(component, 0).processName
      val hostDataDir = Class.forName("dev.apksim.Host").getDeclaredMethod("dataDir")
        .apply { isAccessible = true }.invoke(null) as java.nio.file.Path
      val started = hostDataDir.resolve("files/other-process-bound-service-started").toFile()
      started.delete()

      val sticky = Intent(context, OtherProcessBoundService::class.java)
        .putExtra("requestedStartMode", Service.START_STICKY)
        .putExtra("marker", "sticky-original")
      assertTrue(context.startService(sticky) != null)
      tick(work)
      waitFor("initial sticky start", { "started=${describe(started)}; childLogs=${childProcessLogs()}" }) {
        started.isFile && started.readLines().contains("sticky-original|1")
      }

      val processes = Class.forName("dev.apksim.LocalProviderProcesses")
      val session = processes.getDeclaredField("session").apply { isAccessible = true }.get(null)!!
      val coordinator = session.javaClass.getDeclaredMethod("coordinator").apply { isAccessible = true }
        .invoke(session)
      val statusMethod = coordinator.javaClass.getMethod("status", String::class.java)
      val before = statusMethod.invoke(coordinator, processName)
      val firstGeneration = before.javaClass.getMethod("generation").invoke(before) as Long
      val slots = coordinator.javaClass.getDeclaredField("slots").apply { isAccessible = true }
        .get(coordinator) as Map<*, *>
      val child = slots[processName]!!.let { slot ->
        slot.javaClass.getDeclaredField("process").apply { isAccessible = true }.get(slot)!!
      }
      child.javaClass.getDeclaredMethod("stop").apply { isAccessible = true }.invoke(child)

      waitFor("START_STICKY with empty Intent after child process death", {
        val status = statusMethod.invoke(coordinator, processName)
        "started=${describe(started)}; generation=${status.javaClass.getMethod("generation").invoke(status)}; " +
          "state=${status.javaClass.getMethod("state").invoke(status)}; childLogs=${childProcessLogs()}"
      }) {
        val status = statusMethod.invoke(coordinator, processName)
        val generation = status.javaClass.getMethod("generation").invoke(status) as Long
        started.isFile && started.readLines().any { it == "missing|1" } && generation > firstGeneration
      }
    } finally {
      closeBackgroundWork()
    }
  }

  @Test
  fun staleStopSelfCallbackCannotClearRecordFromReplacementGeneration() {
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    val component = ComponentName(context, OtherProcessBoundService::class.java)
    val processName = "dev.apksim.composeapp:other"
    val processes = Class.forName("dev.apksim.LocalProviderProcesses")
    val records = processes.getDeclaredField("REMOTE_STARTED_SERVICES").apply { isAccessible = true }
      .get(null) as MutableMap<String, Any>
    val key = "$processName|${component.flattenToString()}"
    val recordType = Class.forName("dev.apksim.LocalProviderProcesses" + 36.toChar() + "RemoteStartedService")
    val recordConstructor = recordType.declaredConstructors.single().apply { isAccessible = true }
    val replacement = recordConstructor.newInstance(
      processName, component, Intent(context, OtherProcessBoundService::class.java),
      Service.START_STICKY, 1, 2L
    )
    records[key] = replacement
    try {
      val callbackType = Class.forName("dev.apksim.LocalProviderProcesses" + 36.toChar() + "StartedServiceStateCallback")
      val callback = callbackType.getDeclaredConstructor(
        String::class.java, ComponentName::class.java, Long::class.javaPrimitiveType
      ).apply { isAccessible = true }.newInstance(processName, component, 1L) as android.os.IBinder
      callbackType.getDeclaredMethod("arm", Int::class.javaPrimitiveType)
        .apply { isAccessible = true }.invoke(callback, 1)
      val data = android.os.Parcel.obtain()
      try {
        data.writeInterfaceToken("dev.apksim.IChildStartedServiceState")
        data.writeString(component.flattenToString())
        data.writeInt(1)
        data.writeInt(0)
        assertTrue(callback.transact(
          android.os.IBinder.FIRST_CALL_TRANSACTION, data, null, android.os.IBinder.FLAG_ONEWAY
        ))
      } finally {
        data.recycle()
      }
      assertTrue("old generation callback must not clear replacement generation's start record",
        records[key] === replacement)
    } finally {
      records.remove(key)
    }
  }

  @Test
  fun startedServiceStartIdsIncreaseAndStopDestroysTheChildInstance() {
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    val app = context.applicationContext as Application
    val work = startBackgroundWork(app)
    try {
      ensureOtherProcessReady()
      val hostDataDir = Class.forName("dev.apksim.Host").getDeclaredMethod("dataDir")
        .apply { isAccessible = true }.invoke(null) as java.nio.file.Path
      val started = hostDataDir.resolve("files/other-process-service-started").toFile()
      val stopped = hostDataDir.resolve("files/other-process-service-stopped").toFile()
      started.delete()
      stopped.delete()
      val first = Intent(context, OtherProcessStartedService::class.java).putExtra("marker", "first")
      val second = Intent(context, OtherProcessStartedService::class.java).putExtra("marker", "second")
      assertTrue(context.startService(first) != null)
      assertTrue(context.startService(second) != null)
      tick(work)
      waitFor("both child start callbacks", { "started=${describe(started)}; targetFilesDir=${context.filesDir.absolutePath}; hostDataDir=${hostDataDir}; childLogs=${childProcessLogs()}" }) {
        started.isFile && started.readLines().containsAll(listOf("first|1", "second|2"))
      }
      // Robolectric removes the consumed start request from its startedServices list, so its
      // stopService boolean is not Android's system-server "was running" result. The stop
      // request is still queued and must be delivered to the child-owned Service instance.
      context.stopService(first)
      tick(work)
      waitFor("child Service onDestroy", { "stopped=${describe(stopped)}; childLogs=${childProcessLogs()}" }) {
        stopped.isFile && stopped.readText() == "destroyed"
      }
    } finally {
      closeBackgroundWork()
    }
  }

  @Test
  fun concurrentStartRequestsForSameChildServiceReceiveUniqueMonotonicStartIds() {
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    val app = context.applicationContext as Application
    val work = startBackgroundWork(app)
    try {
      ensureOtherProcessReady()
      val hostDataDir = Class.forName("dev.apksim.Host").getDeclaredMethod("dataDir")
        .apply { isAccessible = true }.invoke(null) as java.nio.file.Path
      val started = hostDataDir.resolve("files/other-process-service-started").toFile()
      started.delete()
      val markers = listOf("parallel-a", "parallel-b")
      val ready = java.util.concurrent.CountDownLatch(markers.size)
      val start = java.util.concurrent.CountDownLatch(1)
      val failures = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
      val accepted = java.util.concurrent.CopyOnWriteArrayList<String>()
      val callers = markers.map { marker ->
        Thread {
          ready.countDown()
          try {
            if (!start.await(5, java.util.concurrent.TimeUnit.SECONDS)) {
              throw AssertionError("concurrent start gate timed out")
            }
            val result = context.startService(
              Intent(context, OtherProcessStartedService::class.java).putExtra("marker", marker))
            if (result == null) throw AssertionError("startService returned null for $marker")
            accepted.add(marker)
          } catch (error: Throwable) {
            failures.add(error)
          }
        }.apply { start() }
      }
      assertTrue("both start callers must reach the gate",
        ready.await(5, java.util.concurrent.TimeUnit.SECONDS))
      start.countDown()
      callers.forEach { it.join(10_000) }
      assertTrue("concurrent start callers must finish", callers.none { it.isAlive })
      assertTrue("both starts must be accepted: $failures", failures.isEmpty())
      assertEquals("both distinct start requests must be accepted", 2, accepted.size)

      tick(work)
      waitFor("both concurrent child Service starts", {
        "started=${describe(started)}; childLogs=${childProcessLogs()}"
      }) {
        started.isFile && started.readLines().map { it.substringBefore('|') }.toSet() == markers.toSet()
      }
      val lines = started.readLines()
      assertEquals("each concurrent start must be delivered exactly once", 2, lines.size)
      val ids = lines.map { it.substringAfter('|').toInt() }
      assertEquals("start IDs must be unique and contiguous for one Service instance",
        listOf(1, 2), ids.sorted())
      assertEquals("child callbacks must preserve monotonically increasing start IDs",
        ids.sorted(), ids)
    } finally {
      closeBackgroundWork()
    }
  }

  @Test
  fun startIdsAreIndependentForDifferentServiceInstancesInTheSameChildProcess() {
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    val app = context.applicationContext as Application
    val work = startBackgroundWork(app)
    try {
      ensureOtherProcessReady()
      val hostDataDir = Class.forName("dev.apksim.Host").getDeclaredMethod("dataDir")
        .apply { isAccessible = true }.invoke(null) as java.nio.file.Path
      val firstMarker = hostDataDir.resolve("files/other-process-service-started").toFile()
      val secondMarker = hostDataDir.resolve("files/other-process-second-service-started").toFile()
      firstMarker.delete()
      secondMarker.delete()

      assertTrue(context.startService(Intent(context, OtherProcessStartedService::class.java)
        .putExtra("marker", "first-instance")) != null)
      assertTrue(context.startService(Intent(context, OtherProcessSecondStartedService::class.java)) != null)
      tick(work)

      waitFor("both child Service instances to receive their first start", {
        "first=${describe(firstMarker)}; second=${describe(secondMarker)}; childLogs=${childProcessLogs()}"
      }) {
        firstMarker.isFile && firstMarker.readLines().contains("first-instance|1")
          && secondMarker.isFile && secondMarker.readText().trim() == "1"
      }
      assertEquals("each Service instance must begin with startId 1",
        "first-instance|1", firstMarker.readLines().last())
      assertEquals("a different Service instance must have its own startId sequence",
        "1", secondMarker.readText().trim())
    } finally {
      closeBackgroundWork()
    }
  }

  @Test
  fun stopSelfResultIgnoresStaleStartIdAndStopsAtCurrentStartId() {
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    val app = context.applicationContext as Application
    val work = startBackgroundWork(app)
    try {
      ensureOtherProcessReady()
      val hostDataDir = Class.forName("dev.apksim.Host").getDeclaredMethod("dataDir")
        .apply { isAccessible = true }.invoke(null) as java.nio.file.Path
      val starts = hostDataDir.resolve("files/other-process-stopself-starts").toFile()
      val results = hostDataDir.resolve("files/other-process-stopself-results").toFile()
      val destroyed = hostDataDir.resolve("files/other-process-stopself-destroyed").toFile()
      starts.delete(); results.delete(); destroyed.delete()

      // The second start attempts to stop using the first startId. Android must reject it
      // because a newer start request (id 2) has already been delivered.
      assertTrue(context.startService(Intent(context, OtherProcessStopSelfService::class.java)
        .putExtra("action", "keep")) != null)
      assertTrue(context.startService(Intent(context, OtherProcessStopSelfService::class.java)
        .putExtra("action", "stop-stale")) != null)
      tick(work)
      waitFor("stale stopSelfResult to be evaluated", {
        "starts=${describe(starts)}; results=${describe(results)}; destroyed=${describe(destroyed)}; childLogs=${childProcessLogs()}"
      }) { starts.isFile && starts.readLines().containsAll(listOf("1", "2")) && results.isFile }
      assertEquals("a stale startId must not stop the running Service", "false", results.readLines().last())
      assertTrue("the Service must remain alive after a stale stopSelfResult", !destroyed.exists())

      // A later start uses its current startId and is allowed to stop the Service.
      assertTrue(context.startService(Intent(context, OtherProcessStopSelfService::class.java)
        .putExtra("action", "stop-current")) != null)
      tick(work)
      waitFor("current stopSelfResult to destroy the Service", {
        "starts=${describe(starts)}; results=${describe(results)}; destroyed=${describe(destroyed)}; childLogs=${childProcessLogs()}"
      }) {
        starts.readLines().contains("3") && results.readLines().last() == "true" && destroyed.isFile
      }
      assertEquals("destroyed", destroyed.readText())
    } finally {
      closeBackgroundWork()
    }
  }


  @Test
  fun bindServiceInChildProcessReturnsWorkingRemoteBinderAndUnbinds() {
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    val app = context.applicationContext as Application
    val work = startBackgroundWork(app)
    try {
      ensureOtherProcessReady()
      val hostDataDir = Class.forName("dev.apksim.Host").getDeclaredMethod("dataDir")
        .apply { isAccessible = true }.invoke(null) as java.nio.file.Path
      val bound = hostDataDir.resolve("files/other-process-bound-service-bound").toFile()
      val unbound = hostDataDir.resolve("files/other-process-bound-service-unbound").toFile()
      val destroyed = hostDataDir.resolve("files/other-process-bound-service-destroyed").toFile()
      bound.delete(); unbound.delete(); destroyed.delete()
      val connected = java.util.concurrent.atomic.AtomicReference<android.os.IBinder?>()
      val callbackError = java.util.concurrent.atomic.AtomicReference<String?>()
      val connection = object : android.content.ServiceConnection {
        override fun onServiceConnected(name: android.content.ComponentName, service: android.os.IBinder) {
          connected.set(service)
        }
        override fun onNullBinding(name: android.content.ComponentName) { callbackError.set("null binding: $name") }
        override fun onServiceDisconnected(name: android.content.ComponentName) { callbackError.set("disconnected: $name") }
        override fun onBindingDied(name: android.content.ComponentName) { callbackError.set("binding died: $name") }
      }
      assertTrue("bindService must accept a Service assigned to :other",
        context.bindService(Intent(context, OtherProcessBoundService::class.java), connection, android.content.Context.BIND_AUTO_CREATE))
      tick(work)
      waitFor("child ServiceConnection callback", {
        "bound=${describe(bound)}; connected=${connected.get()}; callbackError=${callbackError.get()}; childLogs=${childProcessLogs()}"
      }) { bound.isFile && connected.get() != null }
      val request = android.os.Parcel.obtain()
      val reply = android.os.Parcel.obtain()
      try {
        assertTrue("the returned Binder must transact across the process boundary",
          connected.get()!!.transact(android.os.IBinder.FIRST_CALL_TRANSACTION, request, reply, 0))
        reply.readException()
        assertEquals("child-bound-service-pong", reply.readString())
      } finally {
        reply.recycle()
        request.recycle()
      }
      context.unbindService(connection)
      tick(work)
      waitFor("child Service onUnbind and destruction", {
        "unbound=${describe(unbound)}; destroyed=${describe(destroyed)}; childLogs=${childProcessLogs()}"
      }) { unbound.isFile && destroyed.isFile }
      assertEquals("unbound", unbound.readText())
      assertEquals("destroyed", destroyed.readText())
    } finally {
      closeBackgroundWork()
    }
  }


  @Test
  fun boundAfterStartReusesStartedChildServiceAndLastUnbindDestroysIt() {
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    val app = context.applicationContext as Application
    val work = startBackgroundWork(app)
    try {
      ensureOtherProcessReady()
      val hostDataDir = Class.forName("dev.apksim.Host").getDeclaredMethod("dataDir")
        .apply { isAccessible = true }.invoke(null) as java.nio.file.Path
      val createdCount = hostDataDir.resolve("files/other-process-bound-service-created-count").toFile()
      val bound = hostDataDir.resolve("files/other-process-bound-service-bound").toFile()
      val started = hostDataDir.resolve("files/other-process-bound-service-started").toFile()
      val unbound = hostDataDir.resolve("files/other-process-bound-service-unbound").toFile()
      val destroyed = hostDataDir.resolve("files/other-process-bound-service-destroyed").toFile()
      val destroyCount = hostDataDir.resolve("files/other-process-bound-service-destroy-count").toFile()
      createdCount.delete(); bound.delete(); started.delete(); unbound.delete(); destroyed.delete(); destroyCount.delete()

      val intent = Intent(context, OtherProcessBoundService::class.java)
      assertTrue("startService must return the manifest component",
        context.startService(Intent(intent).putExtra("marker", "started-before-bind")) != null)
      tick(work)
      waitFor("started child Service before binding", {
        "started=${describe(started)}; createdCount=${describe(createdCount)}; childLogs=${childProcessLogs()}"
      }) { started.isFile && started.readLines().contains("started-before-bind|1") }
      assertEquals("start must create one Service instance", 1, createdCount.readLines().size)

      val connected = java.util.concurrent.atomic.AtomicReference<IBinder?>()
      val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) { connected.set(service) }
        override fun onNullBinding(name: ComponentName) { }
        override fun onServiceDisconnected(name: ComponentName) { }
        override fun onBindingDied(name: ComponentName) { }
      }
      assertTrue("the already-started child Service must accept BIND_AUTO_CREATE",
        context.bindService(intent, connection, Context.BIND_AUTO_CREATE))
      tick(work)
      waitFor("bind callback on the already-started child Service", {
        "bound=${describe(bound)}; connected=${connected.get()}; childLogs=${childProcessLogs()}"
      }) { bound.isFile && connected.get() != null }
      assertEquals("binding must reuse the started Service instance", 1, createdCount.readLines().size)

      context.stopService(intent)
      tick(work)
      assertTrue("stopping the started reference must not destroy a still-bound Service",
        !destroyed.exists() && connected.get()?.isBinderAlive() == true)

      context.unbindService(connection)
      tick(work)
      waitFor("last unbind destroys the service started before binding", {
        "unbound=${describe(unbound)}; destroyed=${describe(destroyed)}; childLogs=${childProcessLogs()}"
      }) { unbound.isFile && destroyed.isFile }
      assertEquals("one started Service instance must be destroyed exactly once", 1, destroyCount.readLines().size)
    } finally {
      closeBackgroundWork()
    }
  }

  @Test
  fun startedAndBoundChildServiceShareOneInstanceUntilBothReferencesEnd() {
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    val app = context.applicationContext as Application
    val work = startBackgroundWork(app)
    try {
      ensureOtherProcessReady()
      val hostDataDir = Class.forName("dev.apksim.Host").getDeclaredMethod("dataDir")
        .apply { isAccessible = true }.invoke(null) as java.nio.file.Path
      val createdCount = hostDataDir.resolve("files/other-process-bound-service-created-count").toFile()
      val bound = hostDataDir.resolve("files/other-process-bound-service-bound").toFile()
      val started = hostDataDir.resolve("files/other-process-bound-service-started").toFile()
      val unbound = hostDataDir.resolve("files/other-process-bound-service-unbound").toFile()
      val destroyed = hostDataDir.resolve("files/other-process-bound-service-destroyed").toFile()
      val destroyCount = hostDataDir.resolve("files/other-process-bound-service-destroy-count").toFile()
      createdCount.delete(); bound.delete(); started.delete(); unbound.delete(); destroyed.delete(); destroyCount.delete()

      val connected = java.util.concurrent.atomic.AtomicReference<IBinder?>()
      val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, service: IBinder) { connected.set(service) }
        override fun onNullBinding(name: ComponentName) { }
        override fun onServiceDisconnected(name: ComponentName) { }
        override fun onBindingDied(name: ComponentName) { }
      }
      val intent = Intent(context, OtherProcessBoundService::class.java)
      assertTrue("child Service must accept BIND_AUTO_CREATE",
        context.bindService(intent, connection, Context.BIND_AUTO_CREATE))
      tick(work)
      waitFor("child Service bind before start", {
        "bound=${describe(bound)}; connected=${connected.get()}; childLogs=${childProcessLogs()}"
      }) { bound.isFile && connected.get() != null }

      assertTrue("the already-bound child Service must also accept startService",
        context.startService(Intent(context, OtherProcessBoundService::class.java)
          .putExtra("marker", "started-while-bound")) != null)
      tick(work)
      waitFor("started callback on the already-bound child Service", {
        "started=${describe(started)}; createdCount=${describe(createdCount)}; childLogs=${childProcessLogs()}"
      }) { started.isFile && started.readLines().contains("started-while-bound|1") }
      assertEquals(
        "started and bound paths must reuse one Service instance",
        1, createdCount.readLines().size
      )

      // The Robolectric stopService boolean reflects its startedServices queue rather than
      // Android's system-server running-state result; assert the child lifecycle effects below.
      context.stopService(intent)
      tick(work)
      assertTrue(
        "stopping a started Service must not destroy it while BIND_AUTO_CREATE is still held; " +
          "destroyed=${describe(destroyed)}; unbound=${describe(unbound)}; childLogs=${childProcessLogs()}",
        !destroyed.exists()
      )
      assertTrue("the binding must remain connected after stopService", connected.get()?.isBinderAlive() == true)

      context.unbindService(connection)
      tick(work)
      waitFor("last unbind must destroy the now-unstarted child Service", {
        "unbound=${describe(unbound)}; destroyed=${describe(destroyed)}; childLogs=${childProcessLogs()}"
      }) { unbound.isFile && destroyed.isFile }
      assertEquals("destroy callback must happen once", "destroyed", destroyed.readText())
      assertEquals("one shared Service instance must be destroyed exactly once", 1, destroyCount.readLines().size)
    } finally {
      closeBackgroundWork()
    }
  }

  @Test
  fun nullBindingInChildProcessDeliversOnNullBindingWithoutConnectedCallback() {
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    val app = context.applicationContext as Application
    val work = startBackgroundWork(app)
    try {
      ensureOtherProcessReady()
      val hostDataDir = Class.forName("dev.apksim.Host").getDeclaredMethod("dataDir")
        .apply { isAccessible = true }.invoke(null) as java.nio.file.Path
      val bound = hostDataDir.resolve("files/other-process-null-binding-bound").toFile()
      val unbound = hostDataDir.resolve("files/other-process-null-binding-unbound").toFile()
      val destroyed = hostDataDir.resolve("files/other-process-null-binding-destroyed").toFile()
      bound.delete(); unbound.delete(); destroyed.delete()
      val connected = java.util.concurrent.atomic.AtomicBoolean(false)
      val nullBinding = java.util.concurrent.atomic.AtomicBoolean(false)
      val callbackError = java.util.concurrent.atomic.AtomicReference<String?>()
      val connection = object : android.content.ServiceConnection {
        override fun onServiceConnected(name: android.content.ComponentName, service: android.os.IBinder) {
          connected.set(true)
        }
        override fun onNullBinding(name: android.content.ComponentName) {
          nullBinding.set(true)
        }
        override fun onServiceDisconnected(name: android.content.ComponentName) {
          callbackError.set("disconnected: $name")
        }
        override fun onBindingDied(name: android.content.ComponentName) {
          callbackError.set("binding died: $name")
        }
      }

      assertTrue("child null-binding Service must accept BIND_AUTO_CREATE",
        context.bindService(Intent(context, OtherProcessNullBindingService::class.java),
          connection, android.content.Context.BIND_AUTO_CREATE))
      tick(work)
      waitFor("remote onNullBinding callback", {
        "bound=${describe(bound)}; nullBinding=${nullBinding.get()}; connected=${connected.get()}; " +
          "callbackError=${callbackError.get()}; childLogs=${childProcessLogs()}"
      }) { bound.isFile && nullBinding.get() }
      assertTrue("a null-binding Service must never deliver onServiceConnected", !connected.get())
      assertEquals("bound", bound.readText())

      context.unbindService(connection)
      tick(work)
      waitFor("null-binding Service unbind and destroy", {
        "unbound=${describe(unbound)}; destroyed=${describe(destroyed)}; childLogs=${childProcessLogs()}"
      }) { unbound.isFile && destroyed.isFile }
      assertEquals("unbound", unbound.readText())
      assertEquals("destroyed", destroyed.readText())
    } finally {
      closeBackgroundWork()
    }
  }

  @Test
  fun childProcessServiceRebindsAfterLastClientForAnIntentUnbinds() {
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    val app = context.applicationContext as Application
    val work = startBackgroundWork(app)
    try {
      ensureOtherProcessReady()
      val hostDataDir = Class.forName("dev.apksim.Host").getDeclaredMethod("dataDir")
        .apply { isAccessible = true }.invoke(null) as java.nio.file.Path
      val eventsFile = hostDataDir.resolve("files/other-process-rebind-events").toFile()
      eventsFile.delete()
      val actionA = "dev.apksim.composeapp.REBIND_A"
      val actionB = "dev.apksim.composeapp.REBIND_KEEPALIVE"
      val connectedA = java.util.concurrent.atomic.AtomicBoolean(false)
      val connectedB = java.util.concurrent.atomic.AtomicBoolean(false)
      val reconnectedA = java.util.concurrent.atomic.AtomicBoolean(false)
      fun connection(connected: java.util.concurrent.atomic.AtomicBoolean) =
        object : android.content.ServiceConnection {
          override fun onServiceConnected(name: android.content.ComponentName, service: android.os.IBinder) {
            connected.set(true)
          }
          override fun onNullBinding(name: android.content.ComponentName) {
            throw AssertionError("rebind fixture unexpectedly returned a null Binder")
          }
          override fun onServiceDisconnected(name: android.content.ComponentName) {}
          override fun onBindingDied(name: android.content.ComponentName) {
            throw AssertionError("rebind fixture binding unexpectedly died")
          }
        }
      val firstA = connection(connectedA)
      val keeper = connection(connectedB)
      assertTrue("first child binding must be accepted",
        context.bindService(Intent(context, OtherProcessRebindingService::class.java).setAction(actionA),
          firstA, android.content.Context.BIND_AUTO_CREATE))
      assertTrue("second intent binding must keep the same child Service alive",
        context.bindService(Intent(context, OtherProcessRebindingService::class.java).setAction(actionB),
          keeper, android.content.Context.BIND_AUTO_CREATE))
      tick(work)
      waitFor("initial child Service bindings", {
        "events=${describe(eventsFile)}; connectedA=${connectedA.get()}; connectedB=${connectedB.get()}; childLogs=${childProcessLogs()}"
      }) { connectedA.get() && connectedB.get() && eventsFile.isFile }

      context.unbindService(firstA)
      tick(work)
      waitFor("first intent onUnbind(true)", {
        "events=${describe(eventsFile)}; childLogs=${childProcessLogs()}"
      }) { eventsFile.isFile && eventsFile.readLines().contains("unbind:$actionA") }
      assertTrue("keeper intent must prevent premature Service destruction",
        !eventsFile.readLines().contains("destroy"))

      val secondA = connection(reconnectedA)
      assertTrue("rebinding the original intent must be accepted",
        context.bindService(Intent(context, OtherProcessRebindingService::class.java).setAction(actionA),
          secondA, android.content.Context.BIND_AUTO_CREATE))
      tick(work)
      waitFor("child Service onRebind callback", {
        "events=${describe(eventsFile)}; reconnectedA=${reconnectedA.get()}; childLogs=${childProcessLogs()}"
      }) { reconnectedA.get() && eventsFile.readLines().contains("rebind:$actionA") }

      context.unbindService(secondA)
      context.unbindService(keeper)
      tick(work)
      waitFor("final child Service destruction", {
        "events=${describe(eventsFile)}; childLogs=${childProcessLogs()}"
      }) { eventsFile.isFile && eventsFile.readLines().contains("destroy") }
      val events = eventsFile.readLines()
      assertEquals(
        listOf("create", "bind:$actionA", "bind:$actionB", "unbind:$actionA",
          "rebind:$actionA", "unbind:$actionA", "unbind:$actionB", "destroy"),
        events
      )
    } finally {
      closeBackgroundWork()
    }
  }

  @Test
  fun concurrentClientsShareChildServiceBindingUntilLastUnbind() {
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    val app = context.applicationContext as Application
    val work = startBackgroundWork(app)
    try {
      ensureOtherProcessReady()
      val hostDataDir = Class.forName("dev.apksim.Host").getDeclaredMethod("dataDir")
        .apply { isAccessible = true }.invoke(null) as java.nio.file.Path
      val eventsFile = hostDataDir.resolve("files/other-process-rebind-events").toFile()
      eventsFile.delete()
      val action = "dev.apksim.composeapp.CONCURRENT_SHARED_BIND"
      val connected = listOf(
        java.util.concurrent.atomic.AtomicReference<android.os.IBinder?>(),
        java.util.concurrent.atomic.AtomicReference<android.os.IBinder?>()
      )
      val callbackErrors = java.util.concurrent.CopyOnWriteArrayList<String>()
      val connections = connected.mapIndexed { index, binder ->
        object : android.content.ServiceConnection {
          override fun onServiceConnected(name: android.content.ComponentName, service: android.os.IBinder) {
            binder.set(service)
          }
          override fun onNullBinding(name: android.content.ComponentName) {
            callbackErrors.add("client $index received null binding")
          }
          override fun onServiceDisconnected(name: android.content.ComponentName) {
            callbackErrors.add("client $index disconnected before unbind")
          }
          override fun onBindingDied(name: android.content.ComponentName) {
            callbackErrors.add("client $index binding died before unbind")
          }
        }
      }
      val ready = java.util.concurrent.CountDownLatch(connections.size)
      val start = java.util.concurrent.CountDownLatch(1)
      val results = java.util.concurrent.atomic.AtomicInteger(0)
      val failures = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
      val bindThreads = connections.map { connection ->
        Thread {
          ready.countDown()
          try {
            if (!start.await(5, java.util.concurrent.TimeUnit.SECONDS)) {
              throw AssertionError("concurrent bind start gate timed out")
            }
            if (context.bindService(
                Intent(context, OtherProcessRebindingService::class.java).setAction(action),
                connection, android.content.Context.BIND_AUTO_CREATE)) {
              results.incrementAndGet()
            }
          } catch (error: Throwable) {
            failures.add(error)
          }
        }.apply { start() }
      }
      assertTrue("both bind callers must reach the start gate",
        ready.await(5, java.util.concurrent.TimeUnit.SECONDS))
      start.countDown()
      bindThreads.forEach { it.join(10_000) }
      assertTrue("both concurrent bind calls must finish", bindThreads.none { it.isAlive })
      assertTrue("both concurrent bind calls must succeed: $failures", failures.isEmpty())
      assertEquals("both clients must be registered", connections.size, results.get())

      tick(work)
      waitFor("both clients receive the shared child Service Binder", {
        "connected=${connected.map { it.get() != null }}; errors=$callbackErrors; events=${describe(eventsFile)}; childLogs=${childProcessLogs()}"
      }) { connected.all { it.get() != null } }
      assertTrue("neither client should receive an unexpected callback error: $callbackErrors",
        callbackErrors.isEmpty())
      assertEquals("the same Intent must instantiate and bind the child Service only once",
        listOf("create", "bind:$action"), eventsFile.readLines())

      connected.forEachIndexed { index, binder ->
        assertTrue("client $index must receive a live child Binder proxy", binder.get()!!.isBinderAlive())
        assertTrue("client $index Binder proxy must answer pingBinder", binder.get()!!.pingBinder())
      }

      // Releasing one of two clients must not call onUnbind or destroy the child Service.
      context.unbindService(connections[0])
      tick(work)
      assertEquals("one remaining client must keep the binding alive",
        listOf("create", "bind:$action"), eventsFile.readLines())
      assertTrue("the second client's Binder must remain alive", connected[1].get()!!.isBinderAlive())

      // Release the last client from a non-main caller thread. Exactly one final onUnbind
      // and onDestroy must be observed after the worker-thread unbind completes.
      val unbindReady = java.util.concurrent.CountDownLatch(1)
      val unbindFailures = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
      val lastUnbind = Thread {
        try {
          if (!unbindReady.await(5, java.util.concurrent.TimeUnit.SECONDS)) {
            throw AssertionError("last unbind start gate timed out")
          }
          context.unbindService(connections[1])
        } catch (error: Throwable) {
          unbindFailures.add(error)
        }
      }
      lastUnbind.start()
      unbindReady.countDown()
      lastUnbind.join(10_000)
      assertTrue("last unbind must finish", !lastUnbind.isAlive)
      assertTrue("last unbind must not fail: $unbindFailures", unbindFailures.isEmpty())
      tick(work)
      waitFor("last client triggers one unbind and destruction", {
        "events=${describe(eventsFile)}; childLogs=${childProcessLogs()}"
      }) { eventsFile.isFile && eventsFile.readLines().contains("destroy") }
      assertEquals("the shared child Service must be unbound and destroyed exactly once",
        listOf("create", "bind:$action", "unbind:$action", "destroy"), eventsFile.readLines())
    } finally {
      closeBackgroundWork()
    }
  }

  @Test
  fun repeatedChildBindsWithSameConnectionDeliverConnectedOnceAndUnbindAll() {
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    val app = context.applicationContext as Application
    val work = startBackgroundWork(app)
    try {
      ensureOtherProcessReady()
      val hostDataDir = Class.forName("dev.apksim.Host").getDeclaredMethod("dataDir")
        .apply { isAccessible = true }.invoke(null) as java.nio.file.Path
      val eventsFile = hostDataDir.resolve("files/other-process-rebind-events").toFile()
      eventsFile.delete()
      val action = "dev.apksim.composeapp.REPEATED_SAME_CONNECTION"
      val connectedCount = java.util.concurrent.atomic.AtomicInteger(0)
      val binder = java.util.concurrent.atomic.AtomicReference<android.os.IBinder?>()
      val callbackErrors = java.util.concurrent.CopyOnWriteArrayList<String>()
      val connection = object : android.content.ServiceConnection {
        override fun onServiceConnected(name: android.content.ComponentName, service: android.os.IBinder) {
          connectedCount.incrementAndGet()
          binder.set(service)
        }
        override fun onNullBinding(name: android.content.ComponentName) {
          callbackErrors.add("unexpected null binding")
        }
        override fun onServiceDisconnected(name: android.content.ComponentName) {
          callbackErrors.add("unexpected disconnect")
        }
        override fun onBindingDied(name: android.content.ComponentName) {
          callbackErrors.add("unexpected binding death")
        }
      }
      val intent = Intent(context, OtherProcessRebindingService::class.java).setAction(action)
      assertTrue("first bind with a shared ServiceConnection must succeed",
        context.bindService(intent, connection, android.content.Context.BIND_AUTO_CREATE))
      assertTrue("second bind with the same ServiceConnection must succeed",
        context.bindService(intent, connection, android.content.Context.BIND_AUTO_CREATE))
      tick(work)
      waitFor("shared ServiceConnection callback", {
        "connectedCount=${connectedCount.get()}; events=${describe(eventsFile)}; childLogs=${childProcessLogs()}"
      }) { connectedCount.get() >= 1 && eventsFile.isFile }
      Thread.sleep(100) // let the second child callback reach the parent callback queue
      InstrumentationRegistry.getInstrumentation().runOnMainSync { } // drain callbacks queued before this barrier
      assertEquals("one ServiceConnection must not receive duplicate onServiceConnected for the same Binder",
        1, connectedCount.get())
      assertTrue("no unexpected callbacks: $callbackErrors", callbackErrors.isEmpty())
      assertEquals("identical binds must share one child Service instance",
        listOf("create", "bind:$action"), eventsFile.readLines())
      assertTrue("the shared child Binder must remain alive", binder.get()!!.isBinderAlive())

      // Android requires only one unbind call for a ServiceConnection even if bindService
      // was called repeatedly with that same object. It must release both child-side tokens.
      context.unbindService(connection)
      tick(work)
      waitFor("all repeated child bindings released", {
        "events=${describe(eventsFile)}; childLogs=${childProcessLogs()}"
      }) { eventsFile.isFile && eventsFile.readLines().contains("destroy") }
      assertEquals("repeated binds must produce one final lifecycle teardown",
        listOf("create", "bind:$action", "unbind:$action", "destroy"), eventsFile.readLines())
      val registry = Class.forName("dev.apksim.LocalProviderProcesses")
        .getDeclaredField("REMOTE_SERVICE_BINDINGS").apply { isAccessible = true }
        .get(null) as Map<*, *>
      assertTrue("all parent-side binding tokens must be removed after one unbind",
        !registry.containsKey(connection))
    } finally {
      closeBackgroundWork()
    }
  }

  @Test
  fun childControlBinderDeathNotifiesConnectedParentOnceAndAllowsUnbind() {
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    val app = context.applicationContext as Application
    val work = startBackgroundWork(app)
    try {
      ensureOtherProcessReady()
      val connected = java.util.concurrent.atomic.AtomicBoolean(false)
      val disconnected = java.util.concurrent.atomic.AtomicInteger(0)
      val bindingDied = java.util.concurrent.atomic.AtomicInteger(0)
      val connection = object : android.content.ServiceConnection {
        override fun onServiceConnected(name: android.content.ComponentName, service: android.os.IBinder) {
          connected.set(true)
        }
        override fun onNullBinding(name: android.content.ComponentName) {
          throw AssertionError("expected a non-null child Service Binder")
        }
        override fun onServiceDisconnected(name: android.content.ComponentName) {
          disconnected.incrementAndGet()
        }
        override fun onBindingDied(name: android.content.ComponentName) {
          bindingDied.incrementAndGet()
        }
      }
      assertTrue(context.bindService(
        Intent(context, OtherProcessBoundService::class.java), connection,
        android.content.Context.BIND_AUTO_CREATE
      ))
      tick(work)
      waitFor("child Service connection before simulated endpoint death", {
        "connected=${connected.get()}; childLogs=${childProcessLogs()}"
      }) { connected.get() }

      val registry = Class.forName("dev.apksim.LocalProviderProcesses")
        .getDeclaredField("REMOTE_SERVICE_BINDINGS").apply { isAccessible = true }
        .get(null) as Map<*, *>
      val entries = registry[connection] as List<*>
      assertEquals("one child binding must be registered", 1, entries.size)
      val binding = entries.single()!!
      val control = binding.javaClass.getDeclaredMethod("control").invoke(binding) as android.os.IBinder
      // Simulate the transport's observed endpoint death without killing the test JVM.
      // The Proxy's real death-recipient path must notify the parent and become unusable.
      control.javaClass.getDeclaredMethod("die").apply { isAccessible = true }.invoke(control)
      waitFor("ordered child Service death callbacks", {
        "disconnected=${disconnected.get()}; bindingDied=${bindingDied.get()}"
      }) { disconnected.get() == 1 && bindingDied.get() == 1 }
      Thread.sleep(50)
      assertEquals("endpoint death must not duplicate onServiceDisconnected", 1, disconnected.get())
      assertEquals("endpoint death must not duplicate onBindingDied", 1, bindingDied.get())

      // Android requires the caller to unbind even after onBindingDied. This path must
      // clear the retained parent record without trying to transact on the dead endpoint.
      context.unbindService(connection)
      assertTrue("unbound connection must be removed from the parent registry",
        !registry.containsKey(connection))
      assertEquals(1, disconnected.get())
      assertEquals(1, bindingDied.get())
    } finally {
      closeBackgroundWork()
    }
  }

  @Test
  fun realChildProcessExitNotifiesParentAndNextBindUsesFreshGeneration() {
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    val app = context.applicationContext as Application
    val work = startBackgroundWork(app)
    try {
      ensureOtherProcessReady()
      val processes = Class.forName("dev.apksim.LocalProviderProcesses")
      val session = processes.getDeclaredField("session").apply { isAccessible = true }.get(null)!!
      val coordinator = session.javaClass.getDeclaredMethod("coordinator").apply { isAccessible = true }.invoke(session)
      val coordinatorType = coordinator.javaClass
      val statusMethod = coordinatorType.getMethod("status", String::class.java)
      val processName = app.packageName + ":other"
      val firstStatus = statusMethod.invoke(coordinator, processName)
      val firstGeneration = firstStatus.javaClass.getMethod("generation").invoke(firstStatus) as Long
      val firstPid = firstStatus.javaClass.getMethod("pid").invoke(firstStatus) as Long
      assertTrue("first child generation must be READY", firstPid > 0)

      val firstConnected = java.util.concurrent.atomic.AtomicBoolean(false)
      val firstServiceBinder = java.util.concurrent.atomic.AtomicReference<android.os.IBinder?>()
      val firstDisconnected = java.util.concurrent.atomic.AtomicInteger(0)
      val firstBindingDied = java.util.concurrent.atomic.AtomicInteger(0)
      val firstEvents = java.util.concurrent.CopyOnWriteArrayList<String>()
      val firstConnection = object : android.content.ServiceConnection {
        override fun onServiceConnected(name: android.content.ComponentName, service: android.os.IBinder) {
          firstConnected.set(true)
          firstServiceBinder.set(service)
          firstEvents.add("connected")
        }
        override fun onNullBinding(name: android.content.ComponentName) { throw AssertionError("unexpected null binding") }
        override fun onServiceDisconnected(name: android.content.ComponentName) {
          firstDisconnected.incrementAndGet()
          firstEvents.add("disconnected")
        }
        override fun onBindingDied(name: android.content.ComponentName) {
          firstBindingDied.incrementAndGet()
          firstEvents.add("bindingDied")
        }
      }
      assertTrue(context.bindService(Intent(context, OtherProcessBoundService::class.java),
        firstConnection, android.content.Context.BIND_AUTO_CREATE))
      tick(work)
      waitFor("first generation Service connected", {
        "connected=${firstConnected.get()}; pid=$firstPid; generation=$firstGeneration; childLogs=${childProcessLogs()}"
      }) { firstConnected.get() }

      // Stop the actual supervised child JVM. Its onExit hook must invalidate the generation,
      // and the RemoteBinders connection must report death to the parent-side ServiceConnection.
      val slots = coordinatorType.getDeclaredField("slots").apply { isAccessible = true }
        .get(coordinator) as Map<*, *>
      val slot = slots[processName]!!
      val child = slot.javaClass.getDeclaredField("process").apply { isAccessible = true }.get(slot)!!
      child.javaClass.getDeclaredMethod("stop").apply { isAccessible = true }.invoke(child)
      waitFor("actual child JVM exit callbacks", {
        "disconnected=${firstDisconnected.get()}; bindingDied=${firstBindingDied.get()}; status=${statusMethod.invoke(coordinator, processName)}; childLogs=${childProcessLogs()}"
      }) { firstDisconnected.get() == 1 && firstBindingDied.get() == 1 }

      val crashed = statusMethod.invoke(coordinator, processName)
      assertEquals("CRASHED", crashed.javaClass.getMethod("state").invoke(crashed).toString())
      val staleBinder = firstServiceBinder.get() ?: throw AssertionError("first generation did not expose a Service Binder")
      assertTrue("old generation Service Binder must be invalidated after child JVM exit",
        !staleBinder.isBinderAlive() && !staleBinder.pingBinder())
      context.unbindService(firstConnection)

      val secondConnected = java.util.concurrent.atomic.AtomicBoolean(false)
      val secondConnection = object : android.content.ServiceConnection {
        override fun onServiceConnected(name: android.content.ComponentName, service: android.os.IBinder) {
          secondConnected.set(true)
          val request = android.os.Parcel.obtain()
          val reply = android.os.Parcel.obtain()
          try {
            assertTrue("fresh-generation Binder must transact", service.transact(
              android.os.IBinder.FIRST_CALL_TRANSACTION, request, reply, 0))
            reply.readException()
            assertEquals("child-bound-service-pong", reply.readString())
          } finally {
            reply.recycle()
            request.recycle()
          }
        }
        override fun onNullBinding(name: android.content.ComponentName) { throw AssertionError("fresh generation returned null binding") }
        override fun onServiceDisconnected(name: android.content.ComponentName) { throw AssertionError("fresh generation disconnected unexpectedly") }
        override fun onBindingDied(name: android.content.ComponentName) { throw AssertionError("fresh generation binding died unexpectedly") }
      }
      assertTrue("a later bind must start a fresh child generation",
        context.bindService(Intent(context, OtherProcessBoundService::class.java),
          secondConnection, android.content.Context.BIND_AUTO_CREATE))
      tick(work)
      waitFor("fresh generation Service connected", {
        "connected=${secondConnected.get()}; status=${statusMethod.invoke(coordinator, processName)}; childLogs=${childProcessLogs()}"
      }) { secondConnected.get() }

      val secondStatus = statusMethod.invoke(coordinator, processName)
      val secondGeneration = secondStatus.javaClass.getMethod("generation").invoke(secondStatus) as Long
      val secondPid = secondStatus.javaClass.getMethod("pid").invoke(secondStatus) as Long
      assertTrue("replacement generation must strictly increase ($firstGeneration -> $secondGeneration)",
        secondGeneration > firstGeneration)
      assertTrue("replacement child must have a different OS PID ($firstPid -> $secondPid)",
        secondPid > 0 && secondPid != firstPid)
      assertEquals("old generation death callback must be delivered once", 1, firstDisconnected.get())
      assertEquals("old generation binding-death callback must be delivered once", 1, firstBindingDied.get())

      context.unbindService(secondConnection)
      tick(work)
    } finally {
      closeBackgroundWork()
    }
  }

  @Test
  fun childExitBeforeFirstQueuedConnectionCallbackSuppressesStaleCallbackAndAllowsUnbind() {
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    val app = context.applicationContext as Application
    val work = startBackgroundWork(app)
    try {
      ensureOtherProcessReady()
      val processes = Class.forName("dev.apksim.LocalProviderProcesses")
      val session = processes.getDeclaredField("session").apply { isAccessible = true }.get(null)!!
      val coordinator = session.javaClass.getDeclaredMethod("coordinator").apply { isAccessible = true }.invoke(session)
      val processName = app.packageName + ":other"
      val queued = java.util.concurrent.LinkedBlockingQueue<Runnable>()
      val delivered = java.util.concurrent.CopyOnWriteArrayList<String>()
      val connection = object : android.content.ServiceConnection {
        override fun onServiceConnected(name: android.content.ComponentName, service: android.os.IBinder) {
          delivered.add("connected")
        }
        override fun onNullBinding(name: android.content.ComponentName) { delivered.add("null") }
        override fun onServiceDisconnected(name: android.content.ComponentName) { delivered.add("disconnected") }
        override fun onBindingDied(name: android.content.ComponentName) { delivered.add("bindingDied") }
      }
      val bind = processes.getDeclaredMethod(
        "bindService", Intent::class.java, Int::class.javaPrimitiveType,
        java.util.concurrent.Executor::class.java, android.content.ServiceConnection::class.java
      ).apply { isAccessible = true }
      assertTrue("child bind must be accepted",
        bind.invoke(null, Intent(context, OtherProcessBoundService::class.java),
          android.content.Context.BIND_AUTO_CREATE, java.util.concurrent.Executor { queued.add(it) }, connection) as Boolean)
      tick(work)
      waitFor("connection callback queued but not delivered", {
        "queued=${queued.size}; delivered=$delivered; childLogs=${childProcessLogs()}"
      }) { queued.isNotEmpty() }

      val slots = coordinator.javaClass.getDeclaredField("slots").apply { isAccessible = true }
        .get(coordinator) as Map<*, *>
      val slot = slots[processName]!!
      val child = slot.javaClass.getDeclaredField("process").apply { isAccessible = true }.get(slot)!!
      child.javaClass.getDeclaredMethod("stop").apply { isAccessible = true }.invoke(child)
      waitFor("child exit observed before callback delivery", {
        "status=${coordinator.javaClass.getMethod("status", String::class.java).invoke(coordinator, processName)}; queued=${queued.size}"
      }) {
        coordinator.javaClass.getMethod("status", String::class.java).invoke(coordinator, processName)
          .let { it.javaClass.getMethod("state").invoke(it).toString() == "CRASHED" }
      }

      // The callback was accepted by the Binder transport but had not reached the app's
      // Executor. Child death must invalidate it before it can deliver a stale Binder.
      while (true) (queued.poll() ?: break).run()
      assertTrue("no connection or death callback may be delivered after pre-connect death", delivered.isEmpty())
      val unbind = processes.getDeclaredMethod("unbindService", android.content.ServiceConnection::class.java)
        .apply { isAccessible = true }
      assertTrue("caller must still be able to discharge unbind after pre-connect death",
        unbind.invoke(null, connection) as Boolean)
      assertTrue("binding registry must be empty after unbind",
        !(processes.getDeclaredField("REMOTE_SERVICE_BINDINGS").apply { isAccessible = true }
          .get(null) as Map<*, *>).containsKey(connection))
    } finally {
      closeBackgroundWork()
    }
  }

  @Test
  fun deadParentCallbackReleasesChildOwnedServiceBinding() {
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    val app = context.applicationContext as Application
    Class.forName("dev.apksim.Host")
      .getDeclaredMethod("usePersistentDataDir", Application::class.java)
      .apply { isAccessible = true }
      .invoke(null, app)

    val processName = app.packageName + ":other"
    val previousProcess = System.getProperty("apksim.processName")
    System.setProperty("apksim.processName", processName)
    try {
      val identityType = Class.forName("dev.apksim.ChildServiceControlBinder\$Identity")
      val identity = identityType.getDeclaredConstructor(
        String::class.java, String::class.java, Long::class.javaPrimitiveType, Long::class.javaPrimitiveType
      ).newInstance(app.packageName, processName, android.os.Process.myPid().toLong(), 1L)
      val binderType = Class.forName("dev.apksim.ChildServiceControlBinder")
      val constructor = binderType.getDeclaredConstructor(identityType).apply { isAccessible = true }
      val childControl = constructor.newInstance(identity)
      val bind = binderType.getDeclaredMethod(
        "bindOwnedService", Intent::class.java, Int::class.javaPrimitiveType,
        Int::class.javaPrimitiveType, android.os.IBinder::class.java
      ).apply { isAccessible = true }
      val callback = DeathTrackingBinder()
      val token = 991

      assertTrue("child-owned bind must be accepted",
        bind.invoke(childControl, Intent(context, OtherProcessBoundService::class.java),
          android.content.Context.BIND_AUTO_CREATE, token, callback) as Boolean)

      val bindings = binderType.getDeclaredField("BINDINGS").apply { isAccessible = true }
        .get(null) as MutableMap<*, *>
      val deaths = binderType.getDeclaredField("BINDING_DEATHS").apply { isAccessible = true }
        .get(null) as MutableMap<*, *>
      assertTrue("accepted child binding must be tracked", bindings.containsKey(token))
      assertTrue("parent callback death recipient must be registered", deaths.containsKey(token))

      // Simulate Binder's death notification. The production death recipient must remove
      // both registries and unlink itself; BoundServices.unbind is then responsible for
      // dropping any attached connection. The adjacent integration test verifies that
      // BoundServices attach/unbind invokes the Service lifecycle callbacks.
      callback.simulateDeath()
      assertTrue("dead parent must release the child ServiceConnection", !bindings.containsKey(token))
      assertTrue("dead parent must release its DeathRecipient entry", !deaths.containsKey(token))
      assertTrue("cleanup must attempt to unlink the death recipient", callback.wasUnlinked())
    } finally {
      if (previousProcess == null) System.clearProperty("apksim.processName")
      else System.setProperty("apksim.processName", previousProcess)
    }
  }

  private class DeathTrackingBinder : android.os.Binder() {
    private var recipient: android.os.IBinder.DeathRecipient? = null
    private var unlinked = false
    override fun linkToDeath(recipient: android.os.IBinder.DeathRecipient, flags: Int) {
      this.recipient = recipient
    }
    override fun unlinkToDeath(recipient: android.os.IBinder.DeathRecipient, flags: Int): Boolean {
      unlinked = true
      if (this.recipient !== recipient) return false
      this.recipient = null
      return true
    }
    fun wasUnlinked(): Boolean = unlinked
    fun simulateDeath() {
      val current = recipient
      recipient = null
      current?.binderDied()
    }
    override fun onTransact(code: Int, data: android.os.Parcel, reply: android.os.Parcel?, flags: Int): Boolean = true
  }

  private fun describe(file: File): String =
    if (file.isFile) file.readText() else "<missing>"

  private fun childProcessLogs(): String = try {
    val cacheRoot = File(System.getProperty("apksim.cacheRoot"))
    val host = Class.forName("dev.apksim.Host")
    val dataDir = host.getDeclaredMethod("dataDir").apply { isAccessible = true }.invoke(null) as java.nio.file.Path
    val slot = dataDir.fileName.toString()
    val logs = File(cacheRoot, "work/provider-processes/dev.apksim.composeapp/$slot")
    logs.listFiles()?.filter { it.isFile && it.extension == "log" }
      ?.joinToString("\\n") { "${it.name}: ${it.readText().takeLast(4000)}" }
      ?: "<no child process logs at ${logs.absolutePath}>"
  } catch (failure: Exception) {
    "<unable to read child process logs: $failure>"
  }

  private fun waitFor(description: String, diagnostics: () -> String, condition: () -> Boolean) {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    // ARM64 QEMU is substantially slower than the native x86_64 runner; child process
    // bootstrap and Binder-to-main-loop dispatch must have a realistic but bounded budget.
    repeat(1000) {
      instrumentation.waitForIdleSync()
      if (condition()) return
      Thread.sleep(20)
    }
    assertTrue("timed out waiting for " + description + "; " + diagnostics(), condition())
  }
}
