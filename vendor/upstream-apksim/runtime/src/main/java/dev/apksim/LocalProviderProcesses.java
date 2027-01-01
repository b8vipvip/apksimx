package dev.apksim;

import android.app.Application;
import android.os.IBinder;
import android.os.Binder;
import android.os.Parcel;
import android.os.RemoteException;
import android.content.Intent;
import android.content.ComponentName;
import android.content.ServiceConnection;
import android.content.pm.ResolveInfo;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.Looper;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.Executor;
import org.robolectric.RuntimeEnvironment;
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
  private static final Map<ServiceConnection, List<RemoteServiceBinding>> REMOTE_SERVICE_BINDINGS = new HashMap<>();
  /** LoadedApk.ServiceDispatcher delivers one live Binder per ServiceConnection/component pair. */
  private static final Map<ServiceConnection, Map<ComponentName, RemoteServiceCallbackState>> REMOTE_SERVICE_CALLBACKS =
      new HashMap<>();
  private static final class RemoteServiceCallbackState {
    final java.util.concurrent.atomic.AtomicBoolean cancelled = new java.util.concurrent.atomic.AtomicBoolean();
    final java.util.concurrent.atomic.AtomicInteger bindings = new java.util.concurrent.atomic.AtomicInteger();
    IBinder binder;
    boolean connected;
    boolean disconnected;
    boolean bindingDied;
  }
  private static int nextRemoteServiceBinding = 1;
  private static final String STARTED_STATE_DESCRIPTOR = "dev.apksim.IChildStartedServiceState";
  private record RemoteStartedService(String processName, ComponentName component, Intent intent,
      int startMode, int startId, long generation) {}
  private static final Map<String, RemoteStartedService> REMOTE_STARTED_SERVICES = new HashMap<>();

  /** Parent-owned callback: handles stopSelf even when it races the synchronous START reply. */
  private static final class StartedServiceStateCallback extends Binder {
    private final String processName;
    private final ComponentName component;
    private final long generation;
    private final java.util.concurrent.atomic.AtomicInteger expectedStartId =
        new java.util.concurrent.atomic.AtomicInteger();
    private final java.util.concurrent.atomic.AtomicInteger pendingStoppedStartId =
        new java.util.concurrent.atomic.AtomicInteger();

    StartedServiceStateCallback(String processName, ComponentName component, long generation) {
      this.processName = processName;
      this.component = component;
      this.generation = generation;
    }

    long generation() { return generation; }

    void arm(int startId) {
      expectedStartId.set(startId);
      if (pendingStoppedStartId.get() == startId) removeStartedService(processName, component, generation, startId);
    }

    @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
      if (code != IBinder.FIRST_CALL_TRANSACTION) return super.onTransact(code, data, reply, flags);
      data.enforceInterface(STARTED_STATE_DESCRIPTOR);
      String flattened = data.readString();
      int startId = data.readInt();
      boolean started = data.readInt() != 0;
      ComponentName reported = flattened == null ? component : ComponentName.unflattenFromString(flattened);
      if (!started && component.equals(reported)) {
        pendingStoppedStartId.set(startId);
        if (expectedStartId.get() == startId) removeStartedService(processName, component, generation, startId);
      }
      return true;
    }
  }

  private static String startedServiceKey(String processName, ComponentName component) {
    return processName + "|" + component.flattenToString();
  }

  private static void removeStartedService(
      String processName, ComponentName component, long generation, int startId) {
    synchronized (REMOTE_STARTED_SERVICES) {
      String key = startedServiceKey(processName, component);
      RemoteStartedService current = REMOTE_STARTED_SERVICES.get(key);
      if (current != null && current.generation() == generation && current.startId() == startId) {
        REMOTE_STARTED_SERVICES.remove(key);
      }
    }
  }
  private static final Handler CALLBACK_MAIN = new Handler(Looper.getMainLooper());
  private static final java.util.concurrent.ScheduledExecutorService SERVICE_RESTARTS =
      java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "apksim-child-service-restarts");
        thread.setDaemon(true);
        return thread;
      });
  private static final String SERVICE_CALLBACK_DESCRIPTOR = "dev.apksim.IChildServiceControl";
  private static final int CALLBACK_CONNECTED = 1, CALLBACK_NULL_BINDING = 2, CALLBACK_DISCONNECTED = 3, CALLBACK_BINDING_DIED = 4;

  private record RemoteServiceBinding(
      int token, String processName, IBinder control, IBinder callback,
      IBinder.DeathRecipient deathRecipient,
      java.util.concurrent.atomic.AtomicBoolean connected,
      java.util.concurrent.atomic.AtomicBoolean ended,
      java.util.concurrent.atomic.AtomicBoolean cancelled) {}

  private record Session(
      String packageName,
      String mainProcess,
      String dataSlot,
      Path endpointRoot,
      Path serviceEndpointRoot,
      ProviderProcessCoordinator coordinator,
      ChildApkProcessLauncher launcher,
      AutoCloseable exitListener) {}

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
    AutoCloseable exitListener = coordinator.addExitListener(LocalProviderProcesses::onChildProcessExited);
    session = new Session(app.getPackageName(), plan.mainProcess(), slot, endpointRoot, serviceEndpointRoot,
        coordinator, launcher, exitListener);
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

  private static void onChildProcessExited(ProviderProcessCoordinator.ExitEvent event) {
    List<RemoteStartedService> restart;
    synchronized (REMOTE_STARTED_SERVICES) {
      restart = REMOTE_STARTED_SERVICES.values().stream()
          .filter(record -> record.processName().equals(event.processName()))
          .toList();
    }
    for (RemoteStartedService record : restart) {
      SERVICE_RESTARTS.execute(() -> restartRemoteStartedService(record, event.generation(), 0));
    }
  }

  private static void restartRemoteStartedService(
      RemoteStartedService previous, long failedGeneration, int attempt) {
    String key = startedServiceKey(previous.processName(), previous.component());
    synchronized (REMOTE_STARTED_SERVICES) {
      if (REMOTE_STARTED_SERVICES.get(key) != previous) return;
    }
    if (attempt >= 4) {
      System.err.println("[apksim] giving up restarting " + previous.component().flattenToShortString()
          + " after child generation " + failedGeneration + " failed repeatedly");
      return;
    }
    long delayMs = Math.min(8_000L, 500L << attempt);
    SERVICE_RESTARTS.schedule(() -> {
      synchronized (REMOTE_STARTED_SERVICES) {
        if (REMOTE_STARTED_SERVICES.get(key) != previous) return;
      }
      Intent restartIntent = previous.startMode() == android.app.Service.START_STICKY
          ? new Intent().setComponent(previous.component())
          : new Intent(previous.intent()).setComponent(previous.component());
      try {
        int restartFlags = previous.startMode() == android.app.Service.START_REDELIVER_INTENT
            ? android.app.Service.START_FLAG_REDELIVERY : 0;
        BoundServices.StartResult restarted = startService(previous.processName(), restartIntent, restartFlags);
        if (restarted == null) {
          throw new IllegalStateException("child process did not accept restarted Service");
        }
        System.err.println("[apksim] restarted " + previous.component().flattenToShortString()
            + " after child generation " + failedGeneration + " using start mode " + previous.startMode());
      } catch (RuntimeException failure) {
        System.err.println("[apksim] restart attempt " + (attempt + 1) + " failed for "
            + previous.component().flattenToShortString() + ": " + failure);
        restartRemoteStartedService(previous, failedGeneration, attempt + 1);
      }
    }, delayMs, java.util.concurrent.TimeUnit.MILLISECONDS);
  }

  /** Route a started Service to the child process declared by the APK manifest. */
  static BoundServices.StartResult startService(String processName, android.content.Intent intent) {
    return startService(processName, intent, null);
  }

  static BoundServices.StartResult startService(String processName, android.content.Intent intent) {
    return startService(processName, intent, 0);
  }

  static BoundServices.StartResult startService(
      String processName, android.content.Intent intent, int startFlags) {
    if (intent == null) throw new IllegalArgumentException("Service intent is required");
    ComponentName component = intent.getComponent();
    if (component == null) throw new IllegalArgumentException("resolved Service component is required");
    StartedServiceStateCallback callback = new StartedServiceStateCallback(processName, component);
    try {
      IBinder control = acquireServiceControl(processName);
      BoundServices.StartResult result = ChildServiceControlBinder.startService(control, intent, callback, startFlags);
      if (result == null) return null;
      callback.arm(result.startId());
      String key = startedServiceKey(processName, component);
      synchronized (REMOTE_STARTED_SERVICES) {
        if (result.startMode() == android.app.Service.START_STICKY
            || result.startMode() == android.app.Service.START_REDELIVER_INTENT) {
          REMOTE_STARTED_SERVICES.put(key, new RemoteStartedService(processName, component,
              new Intent(intent), result.startMode(), result.startId(), callback.generation()));
        } else {
          REMOTE_STARTED_SERVICES.remove(key);
        }
        if (callback.pendingStoppedStartId.get() == result.startId()) REMOTE_STARTED_SERVICES.remove(key);
      }
      return result;
    } catch (Exception failure) {
      throw new IllegalStateException("cannot dispatch Service start to process " + processName, failure);
    }
  }

  /** Route stopService to the exact manifest-declared child generation. */
  static boolean stopService(String processName, android.content.Intent intent) {
    if (intent == null) throw new IllegalArgumentException("Service intent is required");
    try {
      boolean stopped = ChildServiceControlBinder.stopService(acquireServiceControl(processName), intent);
      if (stopped && intent.getComponent() != null) {
        synchronized (REMOTE_STARTED_SERVICES) {
          REMOTE_STARTED_SERVICES.remove(startedServiceKey(processName, intent.getComponent()));
        }
      }
      return stopped;
    } catch (Exception failure) {
      throw new IllegalStateException("cannot dispatch Service stop to process " + processName, failure);
    }
  }


  /**
   * Bind a manifest-declared service in another process of this APK. Returns false when the
   * component belongs to this process or is not an installed same-APK service.
   */
  static boolean bindService(Intent intent, int flags, Executor executor, ServiceConnection connection) {
    if (intent == null || connection == null) throw new IllegalArgumentException("intent and ServiceConnection are required");
    Application app = RuntimeEnvironment.getApplication();
    ComponentName component = intent.getComponent();
    if (component == null) {
      ResolveInfo resolved = app.getPackageManager().resolveService(intent, 0);
      if (resolved == null || resolved.serviceInfo == null) return false;
      component = new ComponentName(resolved.serviceInfo.packageName, resolved.serviceInfo.name);
    }
    if (!app.getPackageName().equals(component.getPackageName())) return false;
    try {
      app.getPackageManager().getServiceInfo(component, 0);
      String owner = AppInfo.processExecutionPlan().processFor("service", component.getClassName());
      String current = System.getProperty("apksim.processName", app.getPackageName());
      if (owner.equals(current)) return false;
      final ComponentName target = component;
      IBinder control = acquireServiceControl(owner);
      final int token;
      synchronized (REMOTE_SERVICE_BINDINGS) { token = nextRemoteServiceBinding++; }
      java.util.concurrent.atomic.AtomicBoolean connected = new java.util.concurrent.atomic.AtomicBoolean();
      java.util.concurrent.atomic.AtomicBoolean ended = new java.util.concurrent.atomic.AtomicBoolean();
      java.util.concurrent.atomic.AtomicBoolean cancelled = new java.util.concurrent.atomic.AtomicBoolean();
      RemoteServiceCallbackState callbackState = callbackState(connection, target);
      callbackState.bindings.incrementAndGet();
      Binder callback = new Binder() {
        @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int transactionFlags)
            throws RemoteException {
          if (code != IBinder.FIRST_CALL_TRANSACTION) return super.onTransact(code, data, reply, transactionFlags);
          data.enforceInterface(SERVICE_CALLBACK_DESCRIPTOR);
          int event = data.readInt();
          String flattened = data.readString();
          IBinder service = data.readStrongBinder();
          ComponentName name = flattened == null ? target : ComponentName.unflattenFromString(flattened);
          Runnable deliver = () -> {
            synchronized (callbackState) {
              if (ended.get() || cancelled.get() || callbackState.cancelled.get()) return;
              switch (event) {
                case CALLBACK_CONNECTED -> {
                  connected.set(true);
                  // Multiple bindService calls with one ServiceConnection share the same
                  // LoadedApk dispatcher. The child has one callback transport per token,
                  // so collapse repeated delivery of the same live Binder here.
                  if (callbackState.connected && !callbackState.disconnected
                      && callbackState.binder == service) return;
                  callbackState.binder = service;
                  callbackState.connected = true;
                  callbackState.disconnected = false;
                  callbackState.bindingDied = false;
                  connection.onServiceConnected(name, service);
                }
                case CALLBACK_NULL_BINDING -> {
                  connected.set(false);
                  connection.onNullBinding(name); // Android reports null binding per bind.
                }
                case CALLBACK_DISCONNECTED -> {
                  connected.set(false);
                  if (callbackState.connected && !callbackState.disconnected) {
                    callbackState.disconnected = true;
                    callbackState.binder = null;
                    connection.onServiceDisconnected(name);
                  }
                }
                case CALLBACK_BINDING_DIED -> {
                  connected.set(false);
                  if (callbackState.connected && !callbackState.bindingDied) {
                    callbackState.bindingDied = true;
                    callbackState.binder = null;
                    connection.onBindingDied(name);
                  }
                }
                default -> System.err.println("[apksim] unknown child ServiceConnection callback " + event);
              }
            }
          };
          if (executor != null) executor.execute(deliver);
          else CALLBACK_MAIN.post(deliver);
          return true;
        }
      };
      IBinder.DeathRecipient deathRecipient = () -> {
        boolean notifyDisconnected;
        boolean notifyBindingDied;
        synchronized (callbackState) {
          if (!ended.compareAndSet(false, true)) return;
          notifyDisconnected = callbackState.connected && !callbackState.disconnected;
          notifyBindingDied = callbackState.connected && !callbackState.bindingDied;
          if (notifyDisconnected) callbackState.disconnected = true;
          if (notifyBindingDied) callbackState.bindingDied = true;
          if (notifyDisconnected || notifyBindingDied) callbackState.binder = null;
          connected.set(false);
        }
        if (notifyDisconnected || notifyBindingDied) {
          Runnable died = () -> {
            synchronized (callbackState) {
              if (cancelled.get() || callbackState.cancelled.get()) return;
              if (notifyDisconnected) connection.onServiceDisconnected(target);
              if (notifyBindingDied) connection.onBindingDied(target);
            }
          };
          if (executor != null) executor.execute(died);
          else CALLBACK_MAIN.post(died);
        }
      };
      // Watch the exact child generation before issuing BIND. A death racing the bind is
      // remembered and suppresses late callbacks; the binding record is still retained
      // after a successful bind so the caller can discharge its unbind obligation.
      try {
        control.linkToDeath(deathRecipient, 0);
      } catch (RemoteException alreadyDead) {
        releaseCallbackState(connection, target, callbackState);
        return false;
      }
      boolean bound;
      try {
        bound = ChildServiceControlBinder.bindService(control, new Intent(intent).setComponent(target),
            flags, token, callback);
      } catch (RemoteException | RuntimeException failure) {
        ended.set(true);
        cancelled.set(true);
        control.unlinkToDeath(deathRecipient, 0);
        releaseCallbackState(connection, target, callbackState);
        throw failure;
      }
      if (bound) {
        synchronized (REMOTE_SERVICE_BINDINGS) {
          REMOTE_SERVICE_BINDINGS.computeIfAbsent(connection, ignored -> new ArrayList<>())
              .add(new RemoteServiceBinding(token, owner, control, callback, deathRecipient, connected, ended, cancelled));
        }
      } else {
        ended.set(true);
        cancelled.set(true);
        control.unlinkToDeath(deathRecipient, 0);
        releaseCallbackState(connection, target, callbackState);
      }
      return bound;
    } catch (PackageManager.NameNotFoundException missing) {
      return false;
    } catch (Exception failure) {
      throw new IllegalStateException("cannot bind same-APK Service " + component.flattenToShortString()
          + " in process " + AppInfo.processExecutionPlan().processFor("service", component.getClassName()), failure);
    }
  }

  private static RemoteServiceCallbackState callbackState(ServiceConnection connection, ComponentName component) {
    synchronized (REMOTE_SERVICE_BINDINGS) {
      return REMOTE_SERVICE_CALLBACKS
          .computeIfAbsent(connection, ignored -> new HashMap<>())
          .computeIfAbsent(component, ignored -> new RemoteServiceCallbackState());
    }
  }

  /** Drop state created by a refused/failed bind when no sibling bind still owns it. */
  private static void releaseCallbackState(
      ServiceConnection connection, ComponentName component, RemoteServiceCallbackState state) {
    int remaining = state.bindings.decrementAndGet();
    if (remaining < 0) throw new IllegalStateException("child Service callback state reference underflow");
    if (remaining != 0) return;
    synchronized (REMOTE_SERVICE_BINDINGS) {
      if (state.bindings.get() != 0 || REMOTE_SERVICE_BINDINGS.containsKey(connection)) return;
      Map<ComponentName, RemoteServiceCallbackState> states = REMOTE_SERVICE_CALLBACKS.get(connection);
      if (states != null && states.get(component) == state) {
        states.remove(component);
        if (states.isEmpty()) REMOTE_SERVICE_CALLBACKS.remove(connection);
      }
    }
  }

  /** Unbind every child-process binding owned by this ServiceConnection. */
  static boolean unbindService(ServiceConnection connection) {
    List<RemoteServiceBinding> bindings;
    synchronized (REMOTE_SERVICE_BINDINGS) {
      bindings = REMOTE_SERVICE_BINDINGS.remove(connection);
      Map<ComponentName, RemoteServiceCallbackState> states = REMOTE_SERVICE_CALLBACKS.remove(connection);
      if (states != null) {
        // Atomically suppress callbacks already queued on another Executor before releasing
        // the connection's shared dispatcher state.
        for (RemoteServiceCallbackState state : states.values()) state.cancelled.set(true);
      }
    }
    if (bindings == null || bindings.isEmpty()) return false;
    RuntimeException failure = null;
    for (RemoteServiceBinding binding : bindings) {
      // Forget callbacks before asking the child to unbind: an already queued callback
      // must not arrive after the application has completed unbindService.
      synchronized (binding.connected()) {
        binding.ended().set(true);
        binding.cancelled().set(true);
        binding.connected().set(false);
      }
      binding.control().unlinkToDeath(binding.deathRecipient(), 0);
      if (!binding.control().isBinderAlive()) continue; // child death already ended this binding
      try {
        ChildServiceControlBinder.unbindService(binding.control(), binding.token());
      } catch (RemoteException problem) {
        // A child may exit between isBinderAlive() and UNBIND. Once the proxy observes
        // that transport failure it is dead, so the remote process has already lost the
        // binding and there is no live endpoint left to clean up.
        if (binding.control().isBinderAlive()) {
          if (failure == null) failure = new IllegalStateException("failed to unbind child Service token " + binding.token(), problem);
          else failure.addSuppressed(problem);
        }
      } catch (RuntimeException problem) {
        if (failure == null) failure = new IllegalStateException("failed to unbind child Service token " + binding.token(), problem);
        else failure.addSuppressed(problem);
      }
    }
    if (failure != null) throw failure;
    return true;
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
    synchronized (REMOTE_STARTED_SERVICES) {
      REMOTE_STARTED_SERVICES.clear();
    }
    RuntimeException failure = null;
    try {
      if (current.exitListener() != null) current.exitListener().close();
    } catch (Exception cleanup) {
      failure = new IllegalStateException("cannot unregister child process exit listener", cleanup);
    }
    try {
      current.coordinator().close();
    } catch (RuntimeException cleanup) {
      if (failure == null) failure = cleanup;
      else if (failure != cleanup) failure.addSuppressed(cleanup);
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
