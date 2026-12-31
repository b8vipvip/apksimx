package dev.apksim.composeapp

import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.function.IntConsumer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Verifies OS child JVM supervision, real same-APK bootstrap, and process-scoped provider startup. */
class ChildJvmLauncherTest {
  @Test
  fun childJvmCommandOpensOnlyTheJdkModuleRequiredByMappedClassPath() {
    val type = Class.forName("dev.apksim.ChildJvmLauncher")
    val command = type.getDeclaredMethod(
      "command", String::class.java, String::class.java, java.util.List::class.java
    ).apply { isAccessible = true }
    val inherited = mapOf(
      "apksim.root" to "/opt/apksim",
      "apksim.cacheRoot" to "/tmp/apksim-cache",
      "apksim.runtime" to "/opt/apksim/work/runtime",
      "robolectric.dependency.dir" to "/opt/apksim/work/runtime/lib",
    )
    val previous = inherited.mapValues { System.getProperty(it.key) }
    try {
      inherited.forEach { (key, value) -> System.setProperty(key, value) }
      @Suppress("UNCHECKED_CAST")
      val args = command.invoke(null, "com.example.app:remote", "dev.apksim.ChildApkProcessMain", emptyList<String>())
        as List<String>
      assertTrue("child JVM must open JDK URLClassPath", args.contains("--add-opens=java.base/jdk.internal.loader=ALL-UNNAMED"))
      assertTrue("child JVM must open ClassLoader reflection", args.contains("--add-opens=java.base/java.lang=ALL-UNNAMED"))
      assertTrue("child JVM must open Java reflection", args.contains("--add-opens=java.base/java.lang.reflect=ALL-UNNAMED"))
      assertTrue("child JVM must enable native access", args.contains("--enable-native-access=ALL-UNNAMED"))
      assertTrue("child JVM must unlock diagnostic VM options", args.contains("-XX:+UnlockDiagnosticVMOptions"))
      assertTrue("child JVM must match APKSIM remote bytecode verification policy", args.contains("-XX:-BytecodeVerificationRemote"))
      assertTrue("child process identity must be explicit", args.contains("-Dapksim.processName=com.example.app:remote"))
      assertTrue("child JVM must receive its class path", args.contains("-cp"))
      inherited.forEach { (key, value) -> assertTrue("child JVM must inherit $key", args.contains("-D$key=$value")) }
    } finally {
      previous.forEach { (key, value) ->
        if (value == null) System.clearProperty(key) else System.setProperty(key, value)
      }
    }
  }

  @Test
  fun startsDistinctJvmWithExplicitProcessIdentityAndReapsIt() {
    val launcherType = Class.forName("dev.apksim.ChildJvmLauncher")
    val launcher = launcherType.getDeclaredConstructor().newInstance()
    val log = Files.createTempFile("apksim-child-jvm-", ".log")
    try {
      val start = launcherType.getMethod(
        "start",
        String::class.java,
        String::class.java,
        java.util.List::class.java,
        java.nio.file.Path::class.java,
      )
      val managed = start.invoke(launcher, "com.example.app:remote", "dev.apksim.ChildJvmProbe", emptyList<String>(), log)
      val pid = managed.javaClass.getMethod("pid").invoke(managed) as Long
      assertNotEquals("child JVM must have a distinct OS PID", ProcessHandle.current().pid(), pid)
      val onExit = managed.javaClass.getMethod("onExit", IntConsumer::class.java)
      val exit = CompletableFuture<Int>()
      onExit.invoke(managed, IntConsumer { code -> exit.complete(code) })
      val wait = managed.javaClass.getMethod("waitFor", Long::class.javaPrimitiveType, TimeUnit::class.java)
      assertTrue("child JVM should exit promptly", wait.invoke(managed, 10L, TimeUnit.SECONDS) as Boolean)
      assertEquals("child exit callback must report its actual exit code", 0, exit.get(5, TimeUnit.SECONDS).toInt())
      val lateExit = CompletableFuture<Int>()
      onExit.invoke(managed, IntConsumer { code -> lateExit.complete(code) })
      assertEquals("registration after exit must also observe the exit", 0, lateExit.get(5, TimeUnit.SECONDS).toInt())
      val output = Files.readString(log)
      assertTrue(output, output.contains("pid=$pid"))
      assertTrue(output, output.contains("processName=com.example.app:remote"))
      assertTrue(output, output.contains("child=true"))
      assertFalse(managed.javaClass.getMethod("isAlive").invoke(managed) as Boolean)
    } finally {
      Files.deleteIfExists(log)
    }
  }

  @Test
  fun rejectsDuplicateLiveProcessName() {
    val launcherType = Class.forName("dev.apksim.ChildJvmLauncher")
    val launcher = launcherType.getDeclaredConstructor().newInstance()
    val start = launcherType.getMethod(
      "start",
      String::class.java,
      String::class.java,
      java.util.List::class.java,
      java.nio.file.Path::class.java,
    )
    val log = Files.createTempFile("apksim-child-jvm-live-", ".log")
    try {
      val managed = start.invoke(launcher, "com.example.app:remote", "dev.apksim.ChildJvmProbe", listOf("sleep"), log)
      try {
        start.invoke(launcher, "com.example.app:remote", "dev.apksim.ChildJvmProbe", emptyList<String>(), log)
        throw AssertionError("duplicate process name should be rejected")
      } catch (expected: java.lang.reflect.InvocationTargetException) {
        assertTrue(expected.cause is IllegalStateException)
      } finally {
        managed.javaClass.getMethod("destroyForcibly").invoke(managed)
      }
    } finally {
      Files.deleteIfExists(log)
    }
  }
  @Test
  fun closingLauncherStopsOwnedChildrenAndRejectsNewLaunches() {
    val type = Class.forName("dev.apksim.ChildJvmLauncher")
    val launcher = type.getDeclaredConstructor().newInstance() as AutoCloseable
    val start = type.getMethod("start", String::class.java, String::class.java,
      java.util.List::class.java, java.nio.file.Path::class.java)
    val log = Files.createTempFile("apksim-child-close-", ".log")
    try {
      val child = start.invoke(launcher, "com.example.app:remote", "dev.apksim.ChildJvmProbe", listOf("sleep"), log)
      launcher.close()
      assertFalse("close must not return while an owned child is alive", child.javaClass.getMethod("isAlive").invoke(child) as Boolean)
      val wait = child.javaClass.getMethod("waitFor", Long::class.javaPrimitiveType, TimeUnit::class.java)
      assertTrue(wait.invoke(child, 10L, TimeUnit.SECONDS) as Boolean)
      try {
        start.invoke(launcher, "com.example.app:remote", "dev.apksim.ChildJvmProbe", emptyList<String>(), log)
        throw AssertionError("closed launcher accepted a new child")
      } catch (expected: java.lang.reflect.InvocationTargetException) {
        assertTrue(expected.cause is IllegalStateException)
      }
    } finally {
      launcher.close()
      Files.deleteIfExists(log)
    }
  }
  @Test
  fun secondaryJvmHoldsSharedDataSlotLeaseUntilItExits() {
    val root = Files.createTempDirectory("apksim-shared-data-root-")
    val pkg = "dev.apksim.testlease"
    val slot = "test-slot"
    val dataDir = root.resolve("data").resolve(pkg).resolve(slot)
    Files.createDirectories(dataDir)
    val ownerChannel = java.nio.channels.FileChannel.open(
      dataDir.resolve(".lock"),
      java.nio.file.StandardOpenOption.CREATE,
      java.nio.file.StandardOpenOption.WRITE,
    )
    val ownerLock = ownerChannel.lock()
    val storage = Class.forName("dev.apksim.Storage")
    val hasLeases = storage.getDeclaredMethod("hasLiveProcessLeases", java.nio.file.Path::class.java).apply {
      isAccessible = true
    }
    val launcherType = Class.forName("dev.apksim.ChildJvmLauncher")
    val launcher = launcherType.getDeclaredConstructor().newInstance() as AutoCloseable
    val log = Files.createTempFile("apksim-shared-data-lease-", ".log")
    var child: Any? = null
    try {
      val start = launcherType.getMethod(
        "start",
        String::class.java,
        String::class.java,
        java.util.List::class.java,
        java.nio.file.Path::class.java,
      )
      val startedChild = start.invoke(
        launcher,
        "$pkg:remote",
        "dev.apksim.ChildProcessLeaseProbe",
        listOf(root.toString(), pkg, slot),
        log,
      )
      child = startedChild
      val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
      while (!Files.readString(log).contains("LEASE_READY") && System.nanoTime() < deadline) {
        Thread.sleep(25)
      }
      val output = Files.readString(log)
      assertTrue("child did not acquire its shared data lease: $output", output.contains("LEASE_READY"))
      assertTrue("active child lease must prevent slot reuse", hasLeases.invoke(null, dataDir) as Boolean)
      startedChild.javaClass.getMethod("destroyForcibly").invoke(startedChild)
      val wait = startedChild.javaClass.getMethod("waitFor", Long::class.javaPrimitiveType, TimeUnit::class.java)
      assertTrue("child should terminate", wait.invoke(startedChild, 10L, TimeUnit.SECONDS) as Boolean)
      assertFalse("dead child lease must be reclaimable", hasLeases.invoke(null, dataDir) as Boolean)
    } finally {
      if (child != null) {
        child.javaClass.getMethod("destroyForcibly").invoke(child)
      }
      launcher.close()
      Files.deleteIfExists(log)
      ownerLock.release()
      ownerChannel.close()
      Files.walk(root).use { paths ->
        paths.sorted(java.util.Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
      }
    }
  }
  @Test
  fun childApkBootstrapWaitsForApplicationReadinessMarker() {
    val launcherType = Class.forName("dev.apksim.ChildJvmLauncher")
    val launcher = launcherType.getDeclaredConstructor().newInstance() as AutoCloseable
    val bootstrapType = Class.forName("dev.apksim.ChildApkProcessLauncher")
    val bootstrap = bootstrapType.getDeclaredConstructor().newInstance() as AutoCloseable
    val log = Files.createTempFile("apksim-child-ready-", ".log")
    try {
      val start = launcherType.getMethod("start", String::class.java, String::class.java,
        java.util.List::class.java, java.nio.file.Path::class.java)
      val child = start.invoke(launcher, "dev.example.app:remote",
        "dev.apksim.ChildProcessReadyProbe", listOf("dev.example.app"), log)
      bootstrapType.getMethod("awaitReady", Class.forName("dev.apksim.ChildJvmLauncher\$ManagedProcess"),
        java.nio.file.Path::class.java, java.time.Duration::class.java)
        .invoke(bootstrap, child, log, java.time.Duration.ofSeconds(5))
      val output = Files.readString(log)
      assertTrue(output, output.contains("APKSIM_CHILD_PROCESS_READY"))
      assertTrue(output, output.contains("process=dev.example.app:remote"))
      child.javaClass.getMethod("waitFor", Long::class.javaPrimitiveType, TimeUnit::class.java)
        .invoke(child, 5L, TimeUnit.SECONDS)
    } finally {
      bootstrap.close()
      launcher.close()
      Files.deleteIfExists(log)
    }
  }

  @Test
  fun apkChildLauncherRejectsMainAndUndeclaredProcesses() {
    val componentType = Class.forName("dev.apksim.ProcessExecutionPlan\$Component")
    val component = componentType.getConstructor(String::class.java, String::class.java, String::class.java)
      .newInstance("service", "dev.example.app.RemoteService", ":remote")
    val planType = Class.forName("dev.apksim.ProcessExecutionPlan")
    val plan = planType.getConstructor(String::class.java, String::class.java, java.util.List::class.java)
      .newInstance("dev.example.app", null, listOf(component))
    val launcherType = Class.forName("dev.apksim.ChildApkProcessLauncher")
    val launcher = launcherType.getDeclaredConstructor().newInstance() as AutoCloseable
    val apk = Files.createTempFile("apksim-child-plan-", ".apk")
    val cacheRoot = Files.createTempDirectory("apksim-child-cache-")
    val log = Files.createTempFile("apksim-child-plan-", ".log")
    try {
      val start = launcherType.getMethod("start", planType, String::class.java, java.nio.file.Path::class.java,
        java.nio.file.Path::class.java, String::class.java, java.nio.file.Path::class.java)
      for (name in listOf("dev.example.app", "dev.example.app:missing")) {
        try {
          start.invoke(launcher, plan, name, apk, cacheRoot, "default", log)
          throw AssertionError("launcher accepted process outside secondary declared component set: $name")
        } catch (expected: java.lang.reflect.InvocationTargetException) {
          assertTrue(expected.cause is IllegalArgumentException)
        }
      }
    } finally {
      launcher.close()
      Files.deleteIfExists(log)
      Files.deleteIfExists(apk)
      Files.walk(cacheRoot).use { paths ->
        paths.sorted(java.util.Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
      }
    }
  }

  @Test
  fun childBootstrapRevalidatesProcessAgainstLoadedManifestPlan() {
    val componentType = Class.forName("dev.apksim.ProcessExecutionPlan\$Component")
    val component = componentType.getConstructor(String::class.java, String::class.java, String::class.java)
      .newInstance("service", "dev.example.app.RemoteService", ":remote")
    val planType = Class.forName("dev.apksim.ProcessExecutionPlan")
    val plan = planType.getConstructor(String::class.java, String::class.java, java.util.List::class.java)
      .newInstance("dev.example.app", null, listOf(component))
    val bootstrap = Class.forName("dev.apksim.ChildApkProcessMain")
    val validate = bootstrap.getDeclaredMethod("validateDeclaredProcess", planType, String::class.java)
    validate.isAccessible = true
    validate.invoke(null, plan, "dev.example.app:remote")
    for (name in listOf("dev.example.app", "dev.example.app:undeclared")) {
      try {
        validate.invoke(null, plan, name)
        throw AssertionError("child bootstrap accepted an invalid process assignment: $name")
      } catch (expected: java.lang.reflect.InvocationTargetException) {
        assertTrue(expected.cause is IllegalArgumentException)
      }
    }
  }

  @Test
  fun bootsRealDeclaredProviderProcessAndRunsItsProviderBeforeApplicationOnCreate() {
    val cacheRoot = Path.of(System.getProperty("apksim.cacheRoot")
      ?: throw AssertionError("apksim.cacheRoot was not provided"))
    val apk = Path.of(System.getProperty("apksim.apk")
      ?: throw AssertionError("apksim.apk was not provided"))
    val appInfo = Class.forName("dev.apksim.AppInfo")
    val planMethod = appInfo.getDeclaredMethod("processExecutionPlan").apply { isAccessible = true }
    val plan = planMethod.invoke(null)
    val planType = Class.forName("dev.apksim.ProcessExecutionPlan")
    val packageName = planType.getMethod("packageName").invoke(plan) as String
    val processName = "$packageName:other"
    @Suppress("UNCHECKED_CAST")
    val declared = planType.getMethod("processNames").invoke(plan) as Set<String>
    assertTrue("fixture APK must declare its :other provider process", declared.contains(processName))

    val slot = "childtest-${ProcessHandle.current().pid()}"
    val dataDir = cacheRoot.resolve("data").resolve(packageName).resolve(slot)
    val ownerLog = Files.createTempFile("apksim-data-owner-", ".log")
    val childLog = Files.createTempFile("apksim-real-child-", ".log")
    val processLogs = cacheRoot.resolve("work").resolve("provider-processes")
      .resolve(packageName).resolve(slot)
    val ownerLauncherType = Class.forName("dev.apksim.ChildJvmLauncher")
    val ownerLauncher = ownerLauncherType.getDeclaredConstructor().newInstance() as AutoCloseable
    val ownerStart = ownerLauncherType.getMethod(
      "start", String::class.java, String::class.java, java.util.List::class.java, Path::class.java)
    val ownerName = "apksim-test-owner-${ProcessHandle.current().pid()}"
    var owner: Any? = null
    val childLauncherType = Class.forName("dev.apksim.ChildApkProcessLauncher")
    val childLauncher = childLauncherType.getDeclaredConstructor().newInstance() as AutoCloseable
    var coordinator: AutoCloseable? = null
    var childPid = -1L
    try {
      val ownerProcess = ownerStart.invoke(
        ownerLauncher, ownerName, "dev.apksim.DataSlotOwnerProbe",
        listOf(cacheRoot.toString(), packageName, slot), ownerLog)
      owner = ownerProcess
      val ownerDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
      while (!Files.readString(ownerLog).contains("DATA_SLOT_OWNER_READY")
        && System.nanoTime() < ownerDeadline) {
        if (!(ownerProcess.javaClass.getMethod("isAlive").invoke(ownerProcess) as Boolean)) {
          throw AssertionError("data-slot owner exited before locking the slot: ${Files.readString(ownerLog)}")
        }
        Thread.sleep(25)
      }
      assertTrue("separate owner JVM must hold the slot lock", Files.readString(ownerLog).contains("DATA_SLOT_OWNER_READY"))

      val coordinatorMethod = childLauncherType.getMethod(
        "coordinator", planType, Path::class.java, Path::class.java, String::class.java, Path::class.java)
      val processCoordinator = coordinatorMethod.invoke(childLauncher, plan, apk, cacheRoot, slot, processLogs)
      coordinator = processCoordinator as AutoCloseable
      val coordinatorType = Class.forName("dev.apksim.ProviderProcessCoordinator")
      val ensureReady = coordinatorType.getMethod("ensureReady", String::class.java, Duration::class.java)
      val ready = ensureReady.invoke(processCoordinator, processName, Duration.ofSeconds(60))
      assertEquals("READY", ready.javaClass.getMethod("state").invoke(ready).toString())
      childPid = ready.javaClass.getMethod("pid").invoke(ready) as Long
      val processHash = java.security.MessageDigest.getInstance("SHA-256")
        .digest(processName.toByteArray(Charsets.UTF_8)).take(8).joinToString("") { "%02x".format(it) }
      val coordinatedLog = processLogs.resolve(processHash + ".log")
      val logDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
      while (!Files.exists(coordinatedLog) && System.nanoTime() < logDeadline) Thread.sleep(10)
      assertTrue("coordinator must route child output to its process log", Files.isRegularFile(coordinatedLog))
      Files.copy(coordinatedLog, childLog, java.nio.file.StandardCopyOption.REPLACE_EXISTING)

      val providerMarker = dataDir.resolve("files/other-process-provider-ready")
      val applicationMarker = dataDir.resolve("files/other-process-application-started")
      assertTrue("remote provider must be initialized in the child JVM before READY: ${Files.readString(childLog)}",
        Files.isRegularFile(providerMarker))
      val provider = Files.readString(providerMarker)
      assertTrue("provider must report the declared remote process: $provider", provider.startsWith("$processName|"))
      val endpointRoot = cacheRoot.resolve("work").resolve("provider-endpoints").resolve(slot)
      val endpointStore = Class.forName("dev.apksim.LocalProviderEndpointStore")
      val published = endpointStore.getMethod("read", Path::class.java, String::class.java, String::class.java)
        .invoke(null, endpointRoot, packageName, processName) as Map<*, *>
      val authority = "$packageName.otherprocess"
      assertTrue("child must publish the manifest-declared provider authority", published.containsKey(authority))
      val serviceEndpointRoot = cacheRoot.resolve("work").resolve("service-endpoints").resolve(slot)
      val serviceManifest = Class.forName("dev.apksim.ChildServiceEndpointManifest")
      val descriptor = serviceManifest.getMethod(
        "read", Path::class.java, String::class.java, String::class.java, Long::class.javaPrimitiveType,
        Long::class.javaPrimitiveType
      ).invoke(null, serviceEndpointRoot, packageName, processName, childPid, 1L)
      val binderEndpoint = descriptor.javaClass.getMethod("binderEndpoint").invoke(descriptor) as String
      val binderHandle = descriptor.javaClass.getMethod("binderHandle").invoke(descriptor) as Int
      assertTrue("child Service control Binder handle must be positive", binderHandle > 0)
      val remoteBinders = Class.forName("dev.apksim.RemoteBinders")
      val getBinder = remoteBinders.getDeclaredMethod("get", String::class.java, Int::class.javaPrimitiveType)
        .apply { isAccessible = true }
      val controlBinder = getBinder.invoke(null, binderEndpoint, binderHandle) as android.os.IBinder
      val controlType = Class.forName("dev.apksim.ChildServiceControlBinder")
      val identity = controlType.getMethod("ping", android.os.IBinder::class.java).invoke(null, controlBinder)
      assertEquals("control Binder must report the APK package", packageName,
        identity.javaClass.getMethod("packageName").invoke(identity))
      assertEquals("control Binder must report the declared child process", processName,
        identity.javaClass.getMethod("processName").invoke(identity))
      assertEquals("control Binder must report the supervised OS PID", childPid,
        identity.javaClass.getMethod("pid").invoke(identity))
      assertEquals("control Binder must report the active generation", 1L,
        identity.javaClass.getMethod("generation").invoke(identity))
      val serviceIntent = android.content.Intent().setComponent(
        android.content.ComponentName(packageName, "$packageName.OtherProcessStartedService")
      ).putExtra("marker", "started-through-child-binder")
      val startService = controlType.getMethod(
        "startService", android.os.IBinder::class.java, android.content.Intent::class.java)
      val started = startService.invoke(null, controlBinder, serviceIntent)
      val startedComponent = started.javaClass.getMethod("component").invoke(started) as android.content.ComponentName
      assertEquals("$packageName.OtherProcessStartedService", startedComponent.className)
      assertEquals("fixture's START_NOT_STICKY mode must cross the child Binder",
        android.app.Service.START_NOT_STICKY,
        started.javaClass.getMethod("startMode").invoke(started) as Int)
      assertEquals("first child start must receive startId 1", 1,
        started.javaClass.getMethod("startId").invoke(started) as Int)
      val serviceMarker = dataDir.resolve("files/other-process-service-started")
      val serviceDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
      // The child may create the file before finishing its write.
      val expectedMarker = "started-through-child-binder|1"
      var observedMarker: String? = null
      while (System.nanoTime() < serviceDeadline) {
        if (Files.isRegularFile(serviceMarker)) {
          observedMarker = Files.readString(serviceMarker)
          if (observedMarker == expectedMarker) break
        }
        Thread.sleep(20)
      }
      assertEquals("child process must execute the started Service command", expectedMarker, observedMarker?.trimEnd())
      fun assertRejected(intent: android.content.Intent, expectedType: Class<out Throwable>, expectedReason: String) {
        try {
          startService.invoke(null, controlBinder, intent)
          throw AssertionError("child control Binder accepted an invalid Service owner")
        } catch (rejected: java.lang.reflect.InvocationTargetException) {
          // Parcel.readException() restores Android's typed exceptions from the child.
          val cause = rejected.cause
          assertTrue("expected ${expectedType.simpleName}, got $cause", expectedType.isInstance(cause))
          assertTrue("expected remote ownership rejection: $expectedReason, got $cause",
            cause?.message?.contains(expectedReason) == true)
        }
      }
      assertRejected(
        android.content.Intent().setComponent(android.content.ComponentName("com.example.foreign", "com.example.foreign.ForeignService")),
        SecurityException::class.java, "cannot start another APK's Service"
      )
      assertRejected(
        android.content.Intent().setComponent(
          android.content.ComponentName(packageName, "$packageName.SecondaryProcessService")),
        SecurityException::class.java, "not child process $processName"
      )
      assertRejected(
        android.content.Intent().setComponent(
          android.content.ComponentName(packageName, "$packageName.UndeclaredStartedService")),
        IllegalArgumentException::class.java, "component is not declared by the APK"
      )
      // A rejected command must not render the control endpoint unusable.
      val identityAfterRejection = controlType.getMethod("ping", android.os.IBinder::class.java)
        .invoke(null, controlBinder)
      assertEquals("ownership rejection must preserve the active generation", identity, identityAfterRejection)
      val endpoint = published[authority] ?: throw AssertionError("provider Binder endpoint is missing")
      assertTrue("provider Binder handle must be positive",
        (endpoint.javaClass.getMethod("handle").invoke(endpoint) as Int) > 0)
      assertTrue("provider must report the child OS PID: $provider", provider.endsWith("|" + childPid.toString()))
      assertTrue("Application.onCreate must observe the provider already initialized",
        Files.isRegularFile(applicationMarker))
      val app = Files.readString(applicationMarker)
      assertTrue("provider must run before Application.onCreate: $app", app.contains("providerBeforeCreate=true"))
      assertTrue("Application must report the child process: $app", app.contains("process=$processName|"))
    } finally {
      coordinator?.close()
      if (owner != null) owner.javaClass.getMethod("destroyForcibly").invoke(owner)
      childLauncher.close()
      ownerLauncher.close()
      Files.deleteIfExists(childLog)
      Files.deleteIfExists(ownerLog)
      if (Files.exists(dataDir)) {
        Files.walk(dataDir).use { paths ->
          paths.sorted(java.util.Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
      }
    }
  }

}
