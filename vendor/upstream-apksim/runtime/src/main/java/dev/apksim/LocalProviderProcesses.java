package dev.apksim;

import android.app.Application;
import android.os.IBinder;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

/**
 * Parent-side ContentProvider routing for secondary processes of the same APK.
 *
 * <p>The parent owns one coordinator for the APK session. A resolver proxy asks it to start the
 * declared process on first use, waits for the child's Application + endpoint publication, then
 * obtains the child's exported Binder. Provider calls themselves travel through RemoteBinders,
 * not the multi-app system broker.
 */
final class LocalProviderProcesses {
  private static final Duration STARTUP_TIMEOUT = Duration.ofSeconds(30);
  private static volatile Session session;

  private record Session(
      String packageName,
      String mainProcess,
      String dataSlot,
      Path endpointRoot,
      ProviderProcessCoordinator coordinator,
      ChildApkProcessLauncher launcher) {}

  private LocalProviderProcesses() {}

  static synchronized void install(Application app) throws Exception {
    if (app == null) throw new IllegalArgumentException("application is required");
    if (Boolean.getBoolean("apksim.childBootstrap")) return;
    if (session != null) return;

    ProcessExecutionPlan plan;
    ProviderRouteRegistry routes;
    try {
      plan = AppInfo.processExecutionPlan();
      routes = AppInfo.providerRouteRegistry();
    } catch (IllegalStateException manifestNotReady) {
      // Some framework-only and isolated test launches have no installed APK process plan.
      return;
    }
    String current = System.getProperty("apksim.processName", app.getPackageName());
    if (!plan.mainProcess().equals(current)) return;
    boolean hasSecondaryProvider = routes.routes().values().stream()
        .anyMatch(route -> !route.multiprocess() && !route.processName().equals(plan.mainProcess()));
    if (!hasSecondaryProvider) return;

    Path cacheRoot = Path.of(System.getProperty("apksim.cacheRoot")).toAbsolutePath().normalize();
    Path apk = Path.of(System.getProperty("apksim.apk")).toAbsolutePath().normalize();
    Path dataDir = Host.dataDir();
    if (dataDir == null || dataDir.getFileName() == null) {
      throw new IllegalStateException("main APK data slot is not initialized before provider routing");
    }
    String slot = dataDir.getFileName().toString();
    Path endpointRoot = cacheRoot.resolve("work").resolve("provider-endpoints").resolve(slot);
    Path logs = cacheRoot.resolve("work").resolve("provider-processes").resolve(app.getPackageName()).resolve(slot);
    ChildApkProcessLauncher launcher = new ChildApkProcessLauncher();
    ProviderProcessCoordinator coordinator = launcher.coordinator(plan, apk, cacheRoot, slot, logs);
    session = new Session(app.getPackageName(), plan.mainProcess(), slot, endpointRoot, coordinator, launcher);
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
      current.coordinator().ensureReady(route.processName(), STARTUP_TIMEOUT);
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
