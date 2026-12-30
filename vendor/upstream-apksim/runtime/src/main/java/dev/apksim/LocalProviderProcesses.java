package dev.apksim;

import android.app.Application;
import android.os.IBinder;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

/**
 * Parent-side lifecycle for secondary processes of the same APK, used by ContentProviders and started Services.
 *
 * <p>The process coordinator is created for every ordinary secondary manifest process, not just
 * provider-owned processes, so Service, Receiver and Activity dispatchers can share one supervised
 * child generation. Only provider routing currently consumes that process; the other component
 * bridges remain explicit follow-up work. Provider calls travel through RemoteBinders, not the
 * multi-app system broker.
 */
final class LocalProviderProcesses {
  private static final Duration STARTUP_TIMEOUT = Duration.ofSeconds(30);
  private static volatile Session session;

  private record Session(
      String packageName,
      String mainProcess,
      String dataSlot,
      Path endpointRoot,
      Path serviceEndpointRoot,
      ProviderProcessCoordinator coordinator,
      ChildApkProcessLauncher launcher) {}

  private LocalProviderProcesses() {}

  static synchronized void install(Application app) throws Exception {
    if (app == null) throw new IllegalArgumentException("application is required");
    if (Boolean.getBoolean("apksim.childBootstrap")) return;
    if (session != null) return;

    ProcessExecutionPlan plan;
    try {
      plan = AppInfo.processExecutionPlan();
    } catch (IllegalStateException manifestNotReady) {
      // Some framework-only and isolated test launches have no installed APK process plan.
      return;
    }
    // AppInfo publishes an empty registry too, so service-only/receiver-only APKs follow the same setup path.
    ProviderRouteRegistry routes = AppInfo.providerRouteRegistry();
    String current = System.getProperty("apksim.processName", app.getPackageName());
    if (!plan.mainProcess().equals(current) || !hasSecondaryProcess(plan)) return;

    Path cacheRoot = Path.of(System.getProperty("apksim.cacheRoot")).toAbsolutePath().normalize();
    Path apk = Path.of(System.getProperty("apksim.apk")).toAbsolutePath().normalize();
    Path dataDir = Host.dataDir();
    if (dataDir == null || dataDir.getFileName() == null) {
      throw new IllegalStateException("main APK data slot is not initialized before secondary process routing");
    }
    String slot = dataDir.getFileName().toString();
    Path endpointRoot = cacheRoot.resolve("work").resolve("provider-endpoints").resolve(slot);
    Path serviceEndpointRoot = cacheRoot.resolve("work").resolve("service-endpoints").resolve(slot);
    Path logs = cacheRoot.resolve("work").resolve("provider-processes").resolve(app.getPackageName()).resolve(slot);
    ChildApkProcessLauncher launcher = new ChildApkProcessLauncher();
    ProviderProcessCoordinator coordinator = launcher.coordinator(plan, apk, cacheRoot, slot, logs);
    session = new Session(app.getPackageName(), plan.mainProcess(), slot, endpointRoot, serviceEndpointRoot, coordinator, launcher);
    try {
      RemoteProviders.installLocalProcessProviders(app, routes);
    } catch (Exception failure) {
      session = null;
      try {
        coordinator.close();
      } catch (RuntimeException cleanup) {
        failure.addSuppressed(cleanup);
      }
      try {
        launcher.close();
      } catch (RuntimeException cleanup) {
        failure.addSuppressed(cleanup);
      }
      throw failure;
    }
  }

  /** True when an ordinary (non-isolated) secondary process is declared for any component kind. */
  static boolean hasSecondaryProcess(ProcessExecutionPlan plan) {
    if (plan == null) throw new IllegalArgumentException("process plan is required");
    return plan.processNames().stream().anyMatch(name -> !name.equals(plan.mainProcess()));
  }

  /** Ensure a declared secondary process has completed its Application bootstrap. */
  static ProviderProcessCoordinator.Status ensureReady(String processName) throws Exception {
    Session current = session;
    if (current == null) {
      throw new IllegalStateException("same-APK secondary process lifecycle is not initialized");
    }
    if (current.mainProcess().equals(processName)) {
      throw new IllegalArgumentException("the APK main process is not a secondary process");
    }
    return current.coordinator().ensureReady(processName, STARTUP_TIMEOUT);
  }

  /**
   * Acquire the child-owned Service control Binder for the currently supervised generation.
   * A stale manifest, dead Binder, or identity mismatch fails closed; no local Service fallback exists.
   */
  static IBinder acquireServiceControl(String processName) {
    Session current = session;
    if (current == null) throw new IllegalStateException("same-APK secondary process lifecycle is not initialized");
    if (current.mainProcess().equals(processName)) {
      throw new IllegalArgumentException("the APK main process does not use a child Service control Binder");
    }
    try {
      ProviderProcessCoordinator.Status status = ensureReady(processName);
      ChildServiceEndpointManifest.Descriptor descriptor = ChildServiceEndpointManifest.read(
          current.serviceEndpointRoot(), current.packageName(), processName, status.pid(), status.generation());
      IBinder binder = RemoteBinders.get(descriptor.binderEndpoint(), descriptor.binderHandle());
      ChildServiceControlBinder.Identity identity = ChildServiceControlBinder.ping(binder);
      if (!current.packageName().equals(identity.packageName())
          || !processName.equals(identity.processName())
          || status.pid() != identity.pid()
          || status.generation() != identity.generation()) {
        throw new SecurityException("child Service control Binder identity does not match the active generation");
      }
      return binder;
    } catch (Exception failure) {
      throw new IllegalStateException("cannot acquire child Service control Binder for " + processName, failure);
    }
  }

  /** Route a started Service to the child process declared by the APK manifest. */
  static android.content.ComponentName startService(String processName, android.content.Intent intent) {
    if (intent == null) throw new IllegalArgumentException("Service intent is required");
    try {
      IBinder control = acquireServiceControl(processName);
      return ChildServiceControlBinder.startService(control, intent);
    } catch (Exception failure) {
      throw new IllegalStateException("cannot dispatch Service start to process " + processName, failure);
    }
  }

  /** Route stopService to the exact manifest-declared child generation. */
  static boolean stopService(String processName, android.content.Intent intent) {
    if (intent == null) throw new IllegalArgumentException("Service intent is required");
    try {
      return ChildServiceControlBinder.stopService(acquireServiceControl(processName), intent);
    } catch (Exception failure) {
      throw new IllegalStateException("cannot dispatch Service stop to process " + processName, failure);
    }
  }

  static IBinder acquire(ProviderRouteRegistry.Route route) {
    if (route == null) throw new IllegalArgumentException("provider route is required");
    Session current = session;
    if (current == null) {
      throw new IllegalStateException("same-APK secondary provider routing is not initialized");
    }
    if (!current.packageName().equals(route.packageName())
        || current.mainProcess().equals(route.processName())) {
      throw new SecurityException("provider route is not a secondary process of this APK");
    }
    try {
      ensureReady(route.processName());
      Map<String, LocalProviderEndpointStore.Endpoint> endpoints =
          LocalProviderEndpointStore.read(current.endpointRoot(), current.packageName(), route.processName());
      LocalProviderEndpointStore.Endpoint endpoint = endpoints.get(route.authority());
      if (endpoint == null) {
        throw new IOException("child process did not publish provider authority " + route.authority());
      }
      return RemoteBinders.get(endpoint.endpoint(), endpoint.handle());
    } catch (Exception failure) {
      throw new IllegalStateException("cannot acquire same-APK provider " + route.authority()
          + " from process " + route.processName(), failure);
    }
  }

  static synchronized void close() {
    Session current = session;
    session = null;
    if (current == null) return;
    RuntimeException failure = null;
    try {
      current.coordinator().close();
    } catch (RuntimeException cleanup) {
      failure = cleanup;
    } finally {
      try {
        current.launcher().close();
      } catch (RuntimeException cleanup) {
        if (failure == null) throw cleanup;
        if (failure != cleanup) failure.addSuppressed(cleanup);
      }
    }
    if (failure != null) throw failure;
  }
}
