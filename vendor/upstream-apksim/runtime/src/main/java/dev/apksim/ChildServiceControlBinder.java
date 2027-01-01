package dev.apksim;

import android.app.Application;
import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Binder;
import android.os.IBinder;
import android.os.Handler;
import android.os.Looper;
import android.os.Parcel;
import android.os.RemoteException;
import java.io.IOException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.nio.file.Path;
import org.robolectric.RuntimeEnvironment;

/**
 * Child-owned control endpoint for same-APK Service dispatch.
 *
 * <p>The generation-bound channel provides a health/identity handshake and routes started-Service
 * start/stop requests to the owning child Application. Callers must never create or destroy a
 * remote Service in the parent JVM as a fallback.
 */
public final class ChildServiceControlBinder extends Binder {
  private static final String DESCRIPTOR = "dev.apksim.IChildServiceControl";
  private static final int TRANSACTION_PING = IBinder.FIRST_CALL_TRANSACTION;
  private static final int TRANSACTION_START_SERVICE = IBinder.FIRST_CALL_TRANSACTION + 1;
  private static final int TRANSACTION_STOP_SERVICE = IBinder.FIRST_CALL_TRANSACTION + 2;
  private static final int TRANSACTION_BIND_SERVICE = IBinder.FIRST_CALL_TRANSACTION + 3;
  private static final int TRANSACTION_UNBIND_SERVICE = IBinder.FIRST_CALL_TRANSACTION + 4;
  private static final int CALLBACK_CONNECTED = 1;
  private static final int CALLBACK_NULL_BINDING = 2;
  private static final int CALLBACK_DISCONNECTED = 3;
  private static final int CALLBACK_BINDING_DIED = 4;
  private static final Map<Integer, ServiceConnection> BINDINGS = new ConcurrentHashMap<>();
  private record BindingDeath(IBinder binder, IBinder.DeathRecipient recipient) {}
  private static final Map<Integer, BindingDeath> BINDING_DEATHS = new ConcurrentHashMap<>();

  public record Identity(String packageName, String processName, long pid, long generation) {}

  private final Identity identity;

  private ChildServiceControlBinder(Identity identity) {
    this.identity = identity;
    attachInterface(null, DESCRIPTOR);
  }

  /** Export and atomically publish this process's control Binder after Application bootstrap. */
  public static ChildServiceEndpointManifest.Descriptor publish(
      String packageName, String processName, Path endpointDirectory, long generation) throws IOException {
    if (packageName == null || processName == null || endpointDirectory == null || generation <= 0) {
      throw new IllegalArgumentException("complete child Service control identity is required");
    }
    long pid = ProcessHandle.current().pid();
    ChildServiceControlBinder binder =
        new ChildServiceControlBinder(new Identity(packageName, processName, pid, generation));
    String endpoint = RemoteBinders.endpoint();
    int handle = RemoteBinders.export(binder);
    ChildServiceEndpointManifest.Descriptor descriptor =
        new ChildServiceEndpointManifest.Descriptor(packageName, processName, pid, generation, endpoint, handle);
    ChildServiceEndpointManifest.publish(endpointDirectory, descriptor);
    return descriptor;
  }

  /** Validate that the published remote Binder is still the expected child generation. */
  public static Identity ping(IBinder remote) throws RemoteException {
    if (remote == null || !remote.isBinderAlive()) throw new android.os.DeadObjectException("child Service control Binder is dead");
    Parcel data = Parcel.obtain();
    Parcel reply = Parcel.obtain();
    try {
      data.writeInterfaceToken(DESCRIPTOR);
      if (!remote.transact(TRANSACTION_PING, data, reply, 0)) {
        throw new RemoteException("child Service control Binder does not support PING");
      }
      reply.readException();
      String packageName = reply.readString();
      String processName = reply.readString();
      long pid = reply.readLong();
      long generation = reply.readLong();
      if (packageName == null || processName == null || pid <= 0 || generation <= 0) {
        throw new RemoteException("child Service control Binder returned an invalid identity");
      }
      return new Identity(packageName, processName, pid, generation);
    } finally {
      reply.recycle();
      data.recycle();
    }
  }

  /** Ask the owning child process to enqueue a manifest-declared Service start. */
  public static BoundServices.StartResult startService(IBinder remote, Intent intent) throws RemoteException {
    return startService(remote, intent, null);
  }

  public static BoundServices.StartResult startService(IBinder remote, Intent intent, IBinder stateCallback)
      throws RemoteException {
    return startService(remote, intent, stateCallback, 0);
  }

  public static BoundServices.StartResult startService(
      IBinder remote, Intent intent, IBinder stateCallback, int startFlags) throws RemoteException {
    if (remote == null || intent == null) throw new IllegalArgumentException("remote Binder and Service intent are required");
    Parcel data = Parcel.obtain();
    Parcel reply = Parcel.obtain();
    try {
      data.writeInterfaceToken(DESCRIPTOR);
      intent.writeToParcel(data, 0);
      data.writeStrongBinder(stateCallback);
      data.writeInt(startFlags);
      if (!remote.transact(TRANSACTION_START_SERVICE, data, reply, 0)) {
        throw new RemoteException("child Service control Binder does not support START_SERVICE");
      }
      reply.readException();
      String flattened = reply.readString();
      ComponentName component = flattened == null ? null : ComponentName.unflattenFromString(flattened);
      if (component == null) return null;
      return new BoundServices.StartResult(component, reply.readInt(), reply.readInt());
    } finally {
      reply.recycle();
      data.recycle();
    }
  }

  /** Ask the owning child process to enqueue a stop for a manifest-declared Service. */
  public static boolean stopService(IBinder remote, Intent intent) throws RemoteException {
    if (remote == null || intent == null) throw new IllegalArgumentException("remote Binder and Service intent are required");
    Parcel data = Parcel.obtain();
    Parcel reply = Parcel.obtain();
    try {
      data.writeInterfaceToken(DESCRIPTOR);
      intent.writeToParcel(data, 0);
      if (!remote.transact(TRANSACTION_STOP_SERVICE, data, reply, 0)) {
        throw new RemoteException("child Service control Binder does not support STOP_SERVICE");
      }
      reply.readException();
      return reply.readInt() != 0;
    } finally {
      reply.recycle();
      data.recycle();
    }
  }


  /** Bind a child-owned Service and deliver its callbacks through the caller-owned Binder. */
  public static boolean bindService(IBinder remote, Intent intent, int flags, int token, IBinder callback)
      throws RemoteException {
    if (remote == null || intent == null || callback == null || token <= 0) {
      throw new IllegalArgumentException("remote Binder, intent, callback and positive token are required");
    }
    Parcel data = Parcel.obtain();
    Parcel reply = Parcel.obtain();
    try {
      data.writeInterfaceToken(DESCRIPTOR);
      intent.writeToParcel(data, 0);
      data.writeInt(flags);
      data.writeInt(token);
      data.writeStrongBinder(callback);
      if (!remote.transact(TRANSACTION_BIND_SERVICE, data, reply, 0)) {
        throw new RemoteException("child Service control Binder does not support BIND_SERVICE");
      }
      reply.readException();
      return reply.readInt() != 0;
    } finally {
      reply.recycle();
      data.recycle();
    }
  }

  public static void unbindService(IBinder remote, int token) throws RemoteException {
    if (remote == null || token <= 0) throw new IllegalArgumentException("remote Binder and positive token are required");
    Parcel data = Parcel.obtain();
    Parcel reply = Parcel.obtain();
    try {
      data.writeInterfaceToken(DESCRIPTOR);
      data.writeInt(token);
      if (!remote.transact(TRANSACTION_UNBIND_SERVICE, data, reply, 0)) {
        throw new RemoteException("child Service control Binder does not support UNBIND_SERVICE");
      }
      reply.readException();
    } finally {
      reply.recycle();
      data.recycle();
    }
  }

  private boolean bindOwnedService(Intent intent, int flags, int token, IBinder callback) {
    ComponentName component = intent.getComponent();
    if (component == null) {
      android.content.pm.ResolveInfo resolved = RuntimeEnvironment.getApplication().getPackageManager().resolveService(intent, 0);
      if (resolved == null || resolved.serviceInfo == null) return false;
      component = new ComponentName(resolved.serviceInfo.packageName, resolved.serviceInfo.name);
      intent.setComponent(component);
    }
    if (!identity.packageName().equals(component.getPackageName())) {
      throw new SecurityException("child Service control cannot bind another APK's Service");
    }
    String owner = AppInfo.processExecutionPlan().processFor("service", component.getClassName());
    if (!identity.processName().equals(owner)) {
      throw new SecurityException("Service belongs to " + owner + ", not child process " + identity.processName());
    }
    ServiceConnection connection = new ServiceConnection() {
      private void notifyParent(int event, ComponentName name, IBinder binder) {
        Parcel data = Parcel.obtain();
        try {
          data.writeInterfaceToken(DESCRIPTOR);
          data.writeInt(event);
          data.writeString(name == null ? null : name.flattenToString());
          data.writeStrongBinder(binder);
          callback.transact(IBinder.FIRST_CALL_TRANSACTION, data, null, IBinder.FLAG_ONEWAY);
        } catch (RemoteException failure) {
          System.err.println("[apksim] parent ServiceConnection callback failed: " + failure);
        } finally {
          data.recycle();
        }
      }
      @Override public void onServiceConnected(ComponentName name, IBinder binder) { notifyParent(CALLBACK_CONNECTED, name, binder); }
      @Override public void onNullBinding(ComponentName name) { notifyParent(CALLBACK_NULL_BINDING, name, null); }
      @Override public void onServiceDisconnected(ComponentName name) { notifyParent(CALLBACK_DISCONNECTED, name, null); }
      @Override public void onBindingDied(ComponentName name) { notifyParent(CALLBACK_BINDING_DIED, name, null); }
    };
    if (BINDINGS.putIfAbsent(token, connection) != null) throw new IllegalStateException("duplicate child Service binding token");
    IBinder.DeathRecipient death = new IBinder.DeathRecipient() {
      @Override public void binderDied() {
        // The parent process owns this callback endpoint. If it disappears, release the
        // child-side ServiceConnection so a dead client cannot keep the Service alive.
        try {
          unbindOwnedService(token);
        } catch (RuntimeException failure) {
          System.err.println("[apksim] failed to release child Service binding after parent death: " + failure);
        }
      }
    };
    BindingDeath bindingDeath = new BindingDeath(callback, death);
    BINDING_DEATHS.put(token, bindingDeath);
    try {
      callback.linkToDeath(death, 0);
    } catch (RemoteException deadParent) {
      BINDINGS.remove(token, connection);
      BINDING_DEATHS.remove(token, bindingDeath);
      return false;
    }
    boolean bound;
    try {
      bound = callOnMainThread(() -> BINDINGS.containsKey(token)
          && BoundServices.of(RuntimeEnvironment.getApplication()).bind(intent, flags, null, connection));
    } catch (RuntimeException failure) {
      BINDINGS.remove(token, connection);
      if (BINDING_DEATHS.remove(token, bindingDeath)) callback.unlinkToDeath(death, 0);
      throw failure;
    }
    if (!bound) {
      BINDINGS.remove(token, connection);
      if (BINDING_DEATHS.remove(token, bindingDeath)) callback.unlinkToDeath(death, 0);
    }
    return bound;
  }

  private void unbindOwnedService(int token) {
    ServiceConnection connection = BINDINGS.remove(token);
    BindingDeath death = BINDING_DEATHS.remove(token);
    if (death != null) death.binder().unlinkToDeath(death.recipient(), 0);
    if (connection != null) {
      callOnMainThread(() -> BoundServices.of(RuntimeEnvironment.getApplication()).unbind(connection));
    }
  }

  private BoundServices.StartResult startOwnedService(Intent intent, IBinder stateCallback, int startFlags) {
    ComponentName component = intent.getComponent();
    if (component == null) {
      android.content.pm.ResolveInfo resolved = RuntimeEnvironment.getApplication().getPackageManager().resolveService(intent, 0);
      if (resolved == null || resolved.serviceInfo == null) return null;
      component = new ComponentName(resolved.serviceInfo.packageName, resolved.serviceInfo.name);
      intent.setComponent(component);
    }
    if (!identity.packageName().equals(component.getPackageName())) {
      throw new SecurityException("child Service control cannot start another APK's Service");
    }
    ProcessExecutionPlan plan = AppInfo.processExecutionPlan();
    String owner = plan.processFor("service", component.getClassName());
    if (!identity.processName().equals(owner)) {
      throw new SecurityException("Service belongs to " + owner + ", not child process " + identity.processName());
    }
    Application app = RuntimeEnvironment.getApplication();
    // Binder transport dispatches on its own worker thread. Robolectric's simulated
    // Application/ShadowApplication queues are owned by the child Host main thread,
    // so enqueue lifecycle mutations there just as Android's system server does.
    return callOnMainThread(() -> BoundServices.startService(app, intent, stateCallback, startFlags));
  }

  private boolean stopOwnedService(Intent intent) {
    ComponentName component = intent.getComponent();
    if (component == null) {
      android.content.pm.ResolveInfo resolved = RuntimeEnvironment.getApplication().getPackageManager().resolveService(intent, 0);
      if (resolved == null || resolved.serviceInfo == null) return false;
      component = new ComponentName(resolved.serviceInfo.packageName, resolved.serviceInfo.name);
      intent.setComponent(component);
    }
    if (!identity.packageName().equals(component.getPackageName())) {
      throw new SecurityException("child Service control cannot stop another APK's Service");
    }
    String owner = AppInfo.processExecutionPlan().processFor("service", component.getClassName());
    if (!identity.processName().equals(owner)) {
      throw new SecurityException("Service belongs to " + owner + ", not child process " + identity.processName());
    }
    Application app = RuntimeEnvironment.getApplication();
    return callOnMainThread(() -> app.stopService(intent));
  }

  private static <T> T callOnMainThread(java.util.concurrent.Callable<T> action) {
    if (Looper.myLooper() == Looper.getMainLooper()) {
      try {
        return action.call();
      } catch (Exception failure) {
        throw new IllegalStateException("child Service lifecycle operation failed", failure);
      }
    }
    FutureTask<T> task = new FutureTask<>(action);
    Handler main = new Handler(Looper.getMainLooper());
    if (!main.post(task)) {
      throw new IllegalStateException("child Host main looper rejected Service lifecycle operation");
    }
    try {
      return task.get(10, TimeUnit.SECONDS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted waiting for child Host main thread", interrupted);
    } catch (ExecutionException failed) {
      throw new IllegalStateException("child Service lifecycle operation failed", failed.getCause());
    } catch (TimeoutException timeout) {
      throw new IllegalStateException("child Host main thread did not process Service lifecycle operation within 10 seconds", timeout);
    }
  }

  @Override
  protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
    if (code == TRANSACTION_START_SERVICE) {
      data.enforceInterface(DESCRIPTOR);
      if (reply == null) throw new RemoteException("START_SERVICE requires a reply Parcel");
      Intent intent = Intent.CREATOR.createFromParcel(data);
      IBinder stateCallback = data.readStrongBinder();
      int startFlags = data.readInt();
      BoundServices.StartResult started = startOwnedService(intent, stateCallback, startFlags);
      reply.writeNoException();
      reply.writeString(started == null ? null : started.component().flattenToString());
      if (started != null) {
        reply.writeInt(started.startMode());
        reply.writeInt(started.startId());
      }
      return true;
    }
    if (code == TRANSACTION_BIND_SERVICE) {
      data.enforceInterface(DESCRIPTOR);
      if (reply == null) throw new RemoteException("BIND_SERVICE requires a reply Parcel");
      Intent intent = Intent.CREATOR.createFromParcel(data);
      int bindFlags = data.readInt();
      int token = data.readInt();
      IBinder callback = data.readStrongBinder();
      boolean bound = bindOwnedService(intent, bindFlags, token, callback);
      reply.writeNoException();
      reply.writeInt(bound ? 1 : 0);
      return true;
    }
    if (code == TRANSACTION_UNBIND_SERVICE) {
      data.enforceInterface(DESCRIPTOR);
      if (reply == null) throw new RemoteException("UNBIND_SERVICE requires a reply Parcel");
      unbindOwnedService(data.readInt());
      reply.writeNoException();
      return true;
    }
    if (code == TRANSACTION_STOP_SERVICE) {
      data.enforceInterface(DESCRIPTOR);
      if (reply == null) throw new RemoteException("STOP_SERVICE requires a reply Parcel");
      Intent intent = Intent.CREATOR.createFromParcel(data);
      boolean stopped = stopOwnedService(intent);
      reply.writeNoException();
      reply.writeInt(stopped ? 1 : 0);
      return true;
    }
    if (code == TRANSACTION_PING) {
      data.enforceInterface(DESCRIPTOR);
      if (reply == null) throw new RemoteException("PING requires a reply Parcel");
      reply.writeNoException();
      reply.writeString(identity.packageName());
      reply.writeString(identity.processName());
      reply.writeLong(identity.pid());
      reply.writeLong(identity.generation());
      return true;
    }
    return super.onTransact(code, data, reply, flags);
  }
}
