package dev.apksim;

import android.app.Application;
import android.app.Service;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import org.robolectric.Robolectric;
import org.robolectric.android.controller.ServiceController;

/**
 * bindService of the app's own services, as a device runs it (TestActivities.ShadowSimInstrumentation hands binds and
 * unbinds here). Robolectric never runs a service on bind: it calls onServiceConnected with whatever binder a test
 * registered, and with (null, null) when none was, so a Kotlin connection whose parameters are non-null threw, and a
 * service whose onBind returns null was reported as connected. Here, as in ActiveServices and LoadedApk, a binding
 * with BIND_AUTO_CREATE creates the service, onBind runs once per intent (Intent.filterEquals) and its binder is
 * kept, with the intent of the first binding for it (a device keeps that even if the binding ended before the
 * service ran); each binding then gets onServiceConnected with that binder, or onNullBinding (API 28) when it is
 * null, on the main thread (or the bind's Executor). As LoadedApk's ServiceDispatcher, a connection is not told
 * again of a binder it already has, but is told of a null binding once per binding (the API 36 emulator does both).
 * Unbinding never calls onServiceDisconnected on the connection unbound; the last connection of an intent gets the
 * service onUnbind (onRebind on the next bind if it returned true), and with no BIND_AUTO_CREATE connection left the
 * service is destroyed: connections still bound without the flag then get onServiceDisconnected and onBindingDied, as
 * for a service brought down on a device, and are not connected again. Started and bound references share one
 * controller per manifest component; onStartCommand is delivered to that instance and it is destroyed only after
 * both the started reference and auto-create bindings have ended. Service code and callbacks run from the main looper.
 *
 * <p>Left to Robolectric: services outside the app's package or not in its manifest (Play Services, other apps), and
 * intents a test registered a binder for or declared unbindable through ShadowApplication (BackgroundWork.bindable
 * registers the FCM service that way). A service with android:process is owned by its child process and reached
 * through its Service control Binder, not instantiated in the caller process.
 */
public final class BoundServices {
  private static BoundServices current;

  /** This application's bindings; a new test's Application starts with none, as a new process would. */
  static synchronized BoundServices of(Application app) {
    if (current == null || current.app != app) current = new BoundServices(app);
    return current;
  }

  private final Application app;
  private final Handler main = new Handler(Looper.getMainLooper());
  /** Connections bound here, by the app's ServiceConnection: guarded by itself, read from any thread. */
  private final Map<ServiceConnection, Dispatcher> connections = new HashMap<>();
  /** Everything below is used on the main thread only. */
  private final Map<ComponentName, Record> records = new HashMap<>();

  private BoundServices(Application app) {
    this.app = app;
  }

  /** One service: running while controller is set. */
  /** Result of delivering one started-Service command in its owning process. */
  public record StartResult(ComponentName component, int startMode, int startId) {}

  private static final class Record {
    final ComponentName name;
    final Class<? extends Service> cls;
    final Map<Intent.FilterComparison, Binding> bindings = new LinkedHashMap<>();
    ServiceController<? extends Service> controller;
    /** Started and bound references share this one service record and controller. */
    boolean started;
    int nextStartId;
    Intent startIntent;
    /** While its onCreate runs: Robolectric's create() runs the main looper, which may hold another binding's attach. */
    boolean creating;
    android.os.IBinder startedStateCallback;
    int lastNotifiedStoppedStartId;

    Record(ComponentName name, Class<? extends Service> cls) {
      this.name = name;
      this.cls = cls;
    }
  }

  /** One intent's binding (ActiveServices' IntentBindRecord). */
  private static final class Binding {
    final Intent intent;
    final List<Conn> conns = new ArrayList<>();
    boolean received;  // onBind ran and its binder is kept
    boolean bound;     // bound now (onUnbind not yet called)
    boolean rebind;    // onUnbind returned true: onRebind on the next bind
    IBinder binder;

    Binding(Intent intent) {
      this.intent = intent;
    }
  }

  /** One ServiceConnection's bindings until it is unbound (LoadedApk's ServiceDispatcher). */
  private static final class Dispatcher {
    final List<Conn> conns = new ArrayList<>();
    /** The binder each service last gave this connection: guarded by this. */
    final Map<ComponentName, IBinder> active = new HashMap<>();
    volatile boolean forgotten;
  }

  /** One bindService call (ActiveServices' ConnectionRecord). */
  private static final class Conn {
    final ServiceConnection connection;
    final Dispatcher dispatcher;
    final Intent intent;
    final boolean autoCreate;
    final Executor executor;
    boolean delivered;
    Binding binding;
    Record record;

    Conn(ServiceConnection connection, Dispatcher dispatcher, Intent intent, int flags, Executor executor) {
      this.connection = connection;
      this.dispatcher = dispatcher;
      this.intent = intent;
      this.autoCreate = (flags & Context.BIND_AUTO_CREATE) != 0;
      this.executor = executor;
    }
  }

  /** Binds an app service and returns true, or returns false when it is not one to bind here (Robolectric then does). */
  boolean bind(Intent intent, int flags, Executor executor, ServiceConnection connection) {
    ComponentName name = resolve(intent);
    if (name == null) return false;
    Class<? extends Service> cls;
    try {
      // Not initialized here: on a device the class initializes when the main thread makes the service, whichever
      // thread binds (a static Handler() would fail on a worker without a Looper).
      cls = Class.forName(name.getClassName(), false, app.getClassLoader()).asSubclass(Service.class);
    } catch (ReflectiveOperationException | ClassCastException | LinkageError e) {
      return false;
    }
    Conn c;
    synchronized (connections) {
      Dispatcher d = connections.computeIfAbsent(connection, k -> new Dispatcher());
      c = new Conn(connection, d, new Intent(intent), flags, executor);
      d.conns.add(c);
    }
    main.post(() -> attach(c, name, cls));
    return true;
  }

  /** Unbinds a connection bound here (all its bindings, as a device does) and returns true; false if it is not one. */
  boolean unbind(ServiceConnection connection) {
    List<Conn> cs;
    synchronized (connections) {
      Dispatcher d = connections.remove(connection);
      if (d == null) return false;
      d.forgotten = true;
      cs = d.conns;
    }
    main.post(() -> {
      for (Conn c : cs) {
        if (c.binding == null) continue;  // never attached, or its service was brought down
        c.binding.conns.remove(c);
        settle(c.record);
      }
    });
    return true;
  }

  /**
   * Whether this context's APK owns a manifest Service matching the intent. ContextWrapper uses
   * this before delegating start/stop to Robolectric, whose started-Service controller is separate
   * from this class's bound-Service controller.
   */
  public static boolean handles(Context context, Intent intent) {
    if (context == null || intent == null) return false;
    ComponentName name = component(context, intent);
    if (name == null || !name.getPackageName().equals(context.getPackageName())) return false;
    try {
      context.getPackageManager().getServiceInfo(name, 0);
      return true;
    } catch (PackageManager.NameNotFoundException | RuntimeException missing) {
      return false;
    }
  }

  private static ComponentName component(Context context, Intent intent) {
    ComponentName name = intent.getComponent();
    if (name != null) return name;
    ResolveInfo ri = context.getPackageManager().resolveService(intent, 0);
    return ri == null || ri.serviceInfo == null
        ? null : new ComponentName(ri.serviceInfo.packageName, ri.serviceInfo.name);
  }

  /** Start a manifest-owned Service in its declared process, sharing BoundServices' controller with binds. */
  public static StartResult startService(Context context, Intent intent) {
    return startService(context, intent, null);
  }

  /** Start a Service and optionally report later stopSelf transitions to the parent process. */
  public static StartResult startService(Context context, Intent intent, android.os.IBinder stateCallback) {
    return startService(context, intent, stateCallback, 0);
  }

  /** Internal system-server replay path; start flags preserve Android redelivery semantics. */
  public static StartResult startService(
      Context context, Intent intent, android.os.IBinder stateCallback, int startFlags) {
    ComponentName name = component(context, intent);
    if (name == null || !name.getPackageName().equals(context.getPackageName())) return null;
    ProcessExecutionPlan plan = AppInfo.processExecutionPlan();
    String owner = plan.processFor("service", name.getClassName());
    String current = System.getProperty("apksim.processName", context.getPackageName());
    if (!owner.equals(current)) return LocalProviderProcesses.startService(owner, new Intent(intent).setComponent(name), startFlags);
    return of((Application) context.getApplicationContext()).start(intent, name, stateCallback, startFlags);
  }

  /** Stop only the started reference; a live auto-create binding keeps the same Service instance alive. */
  public static boolean stopService(Context context, Intent intent) {
    ComponentName name = component(context, intent);
    if (name == null || !name.getPackageName().equals(context.getPackageName())) return false;
    ProcessExecutionPlan plan = AppInfo.processExecutionPlan();
    String owner = plan.processFor("service", name.getClassName());
    String current = System.getProperty("apksim.processName", context.getPackageName());
    if (!owner.equals(current)) return LocalProviderProcesses.stopService(owner, new Intent(intent).setComponent(name));
    return of((Application) context.getApplicationContext()).stop(name);
  }

  private StartResult start(Intent intent, ComponentName name, android.os.IBinder stateCallback, int startFlags) {
    Class<? extends Service> cls;
    try {
      cls = Class.forName(name.getClassName(), false, app.getClassLoader()).asSubclass(Service.class);
    } catch (ReflectiveOperationException | ClassCastException | LinkageError failure) {
      throw new IllegalStateException("cannot load manifest Service " + name.flattenToShortString(), failure);
    }
    return runOnMain(() -> {
      Record record = records.computeIfAbsent(name, n -> new Record(n, cls));
      if (record.controller == null) {
        record.creating = true;
        try {
          record.controller = Robolectric.buildService(record.cls, new Intent(intent).setComponent(name)).create();
        } finally {
          record.creating = false;
        }
      }
      record.started = true;
      record.startedStateCallback = stateCallback;
      record.lastNotifiedStoppedStartId = 0;
      record.startIntent = new Intent(intent).setComponent(name);
      int startId = ++record.nextStartId;
      Service service = record.controller.get();
      BackgroundWork.recordStartId(service, startId);
      // ServiceController.startCommand discards onStartCommand's return value.
      // Keep the callback on the owning main looper and retain the exact mode for restart policy.
      record.controller.withIntent(new Intent(record.startIntent));
      int startMode = service.onStartCommand(new Intent(record.startIntent), startFlags, startId);
      // A non-auto-create binding may have been waiting for a service started by this call.
      settle(record);
      if (!record.started) notifyStopped(record, startId);
      return new StartResult(name, startMode, startId);
    });
  }

  private boolean stop(ComponentName name) {
    return runOnMain(() -> {
      Record record = records.get(name);
      if (record == null || !record.started) return false;
      record.started = false;
      settle(record);
      return true;
    });
  }

  private <T> T runOnMain(java.util.concurrent.Callable<T> action) {
    if (Looper.myLooper() == Looper.getMainLooper()) {
      try {
        return action.call();
      } catch (RuntimeException failure) {
        throw failure;
      } catch (Exception failure) {
        throw new IllegalStateException("Service lifecycle operation failed", failure);
      }
    }
    java.util.concurrent.FutureTask<T> task = new java.util.concurrent.FutureTask<>(action);
    if (!main.post(task)) throw new IllegalStateException("main looper rejected Service lifecycle operation");
    try {
      return task.get(10, java.util.concurrent.TimeUnit.SECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted waiting for Service lifecycle operation", interrupted);
    } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException failure) {
      throw new IllegalStateException("Service lifecycle operation failed", failure);
    }
  }

  private ComponentName resolve(Intent intent) {
    PackageManager pm = app.getPackageManager();
    ComponentName name = intent.getComponent();
    try {
      if (name == null) {
        ResolveInfo ri = pm.resolveService(intent, 0);
        if (ri == null || ri.serviceInfo == null) return null;
        name = new ComponentName(ri.serviceInfo.packageName, ri.serviceInfo.name);
      } else {
        pm.getServiceInfo(name, 0);
      }
    } catch (PackageManager.NameNotFoundException | RuntimeException e) {
      return null;
    }
    if (!name.getPackageName().equals(app.getPackageName())) return null;
    // Never instantiate a manifest service in the caller JVM when Android assigned it to
    // another process. Until the same-APK Service Binder bridge is installed, fail explicitly
    // rather than silently violating the manifest process boundary.
    ProcessExecutionPlan plan = AppInfo.processExecutionPlan();
    String current = System.getProperty("apksim.processName", app.getPackageName());
    if (!plan.belongsToProcess("service", name.getClassName(), current)) {
      String owner = plan.processFor("service", name.getClassName());
      throw new UnsupportedOperationException("service " + name.flattenToShortString()
          + " belongs to process " + owner + "; cross-process same-APK Service dispatch is not available yet");
    }
    return name;
  }

  private void attach(Conn c, ComponentName name, Class<? extends Service> cls) {
    if (c.dispatcher.forgotten) return;
    Record r = records.computeIfAbsent(name, n -> new Record(n, cls));
    Binding b = r.bindings.computeIfAbsent(new Intent.FilterComparison(c.intent), k -> new Binding(c.intent));
    c.record = r;
    c.binding = b;
    b.conns.add(c);
    settle(r);
  }

  /** Brings a service in line with its connections: created, bound, unbound or destroyed. */
  private void settle(Record r) {
    if (r.creating) return;  // the settle creating it goes on with every connection attached meanwhile
    boolean autoCreate = false;
    for (Binding b : r.bindings.values()) for (Conn c : b.conns) autoCreate |= c.autoCreate;
    if (r.controller == null) {
      // Without BIND_AUTO_CREATE a binding waits for the service to be created (by another binding here). Its
      // Binding stays when it is unbound, as the device's IntentBindRecord does: onBind gets its intent later.
      if (!autoCreate) return;
      r.creating = true;
      try {
        r.controller = Robolectric.buildService(r.cls, r.bindings.values().iterator().next().intent).create();
      } finally {
        r.creating = false;
      }
    }
    Service s = r.controller.get();
    // stopSelf()/stopSelfResult() clear the started reference, not live bindings.
    if (r.started && org.robolectric.Shadows.shadowOf(s).isStoppedBySelf()) {
      r.started = false;
      notifyStopped(r, r.nextStartId);
    }
    for (Binding b : r.bindings.values()) {
      if (!b.conns.isEmpty() && !b.bound) {
        if (!b.received) {
          b.binder = s.onBind(b.intent);
          b.received = true;
        } else if (b.rebind) {
          s.onRebind(b.intent);
        }
        b.bound = true;
      }
      if (b.bound) {
        for (Conn c : b.conns) {
          if (c.delivered) continue;
          c.delivered = true;
          deliver(c, r.name, b.binder);
        }
      }
    }
    for (Binding b : r.bindings.values()) {
      if (b.bound && b.conns.isEmpty()) {
        b.bound = false;
        b.rebind = s.onUnbind(b.intent);
      }
    }
    if (autoCreate || r.started) return;
    // No started reference or BIND_AUTO_CREATE connection remains: the service goes, and with it its
    // record. As ActiveServices.bringDownServiceLocked, every connection still bound (those without the flag) is told
    // the service is dead, connected(name, null, dead): onServiceDisconnected if it had a binder, then onBindingDied.
    // It is not connected again if a new binding makes the service again (API 36 emulator).
    for (Binding b : r.bindings.values()) {
      if (b.bound) s.onUnbind(b.intent);
    }
    BackgroundWork.forgetStartId(r.controller.get());
    r.controller.destroy();
    SystemLimits.destroyed(r.controller.get());
    r.controller = null;
    for (Binding b : r.bindings.values()) {
      for (Conn c : b.conns) {
        deliverDeath(c, r.name);
        c.binding = null;  // unbindService then has nothing left to do for it
        c.record = null;
      }
    }
    r.bindings.clear();
    records.remove(r.name);
  }

  private static void notifyStopped(Record record, int startId) {
    android.os.IBinder callback = record.startedStateCallback;
    if (callback == null || startId <= 0 || record.lastNotifiedStoppedStartId == startId) return;
    record.lastNotifiedStoppedStartId = startId;
    android.os.Parcel data = android.os.Parcel.obtain();
    try {
      data.writeInterfaceToken("dev.apksim.IChildStartedServiceState");
      data.writeString(record.name.flattenToString());
      data.writeInt(startId);
      data.writeInt(0);
      callback.transact(android.os.IBinder.FIRST_CALL_TRANSACTION, data, null, android.os.IBinder.FLAG_ONEWAY);
    } catch (android.os.RemoteException failure) {
      System.err.println("[apksim] cannot report stopSelf for " + record.name + ": " + failure);
    } finally {
      data.recycle();
    }
  }

  /** Reconcile a Service that called stopSelf()/stopSelfResult() after its start callback returned. */
  public static void reconcileStartedServices(Application app) {
    of(app).reconcileStartedServices();
  }

  /** Reconcile services stopped by their own stopSelf()/stopSelfResult() call. */
  void reconcileStartedServices() {
    runOnMain(() -> {
      for (Record record : new ArrayList<>(records.values())) {
        if (record.started && record.controller != null
            && org.robolectric.Shadows.shadowOf(record.controller.get()).isStoppedBySelf()) {
          record.started = false;
          notifyStopped(record, record.nextStartId);
          settle(record);
        }
      }
      return null;
    });
  }

  /** Names of live started services for the diagnostic command. */
  List<String> startedServiceNames() {
    return runOnMain(() -> records.values().stream().filter(r -> r.started)
        .map(r -> r.name.getClassName()).sorted().toList());
  }

  private void deliver(Conn c, ComponentName name, IBinder binder) {
    post(c, name, binder, false);
  }

  private void deliverDeath(Conn c, ComponentName name) {
    post(c, name, null, true);
  }

  /** ServiceDispatcher.doConnected, on the connection's thread and in order with its other callbacks. */
  private void post(Conn c, ComponentName name, IBinder binder, boolean dead) {
    // Each binding is told (ActiveServices calls connected() once per ConnectionRecord); the dispatcher drops a binder
    // the connection already has, and keeps no null one to compare with. A death drops the binder it had.
    Dispatcher d = c.dispatcher;
    Runnable callback = () -> {
      IBinder old;
      synchronized (d) {
        if (d.forgotten) return;  // unbound meanwhile: LoadedApk forgets the connection
        old = d.active.get(name);
        if (binder != null && old == binder) return;
        if (binder != null) d.active.put(name, binder);
        else d.active.remove(name);
      }
      if (old != null) c.connection.onServiceDisconnected(name);
      if (dead) c.connection.onBindingDied(name);
      else if (binder != null) c.connection.onServiceConnected(name, binder);
      else c.connection.onNullBinding(name);
    };
    if (c.executor != null) c.executor.execute(callback);
    else main.post(callback);
  }
}
