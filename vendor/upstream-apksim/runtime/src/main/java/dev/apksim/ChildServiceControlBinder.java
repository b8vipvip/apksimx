package dev.apksim;

import android.app.Application;
import android.content.ComponentName;
import android.content.Intent;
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
  public static ComponentName startService(IBinder remote, Intent intent) throws RemoteException {
    if (remote == null || intent == null) throw new IllegalArgumentException("remote Binder and Service intent are required");
    Parcel data = Parcel.obtain();
    Parcel reply = Parcel.obtain();
    try {
      data.writeInterfaceToken(DESCRIPTOR);
      intent.writeToParcel(data, 0);
      if (!remote.transact(TRANSACTION_START_SERVICE, data, reply, 0)) {
        throw new RemoteException("child Service control Binder does not support START_SERVICE");
      }
      reply.readException();
      String flattened = reply.readString();
      return flattened == null ? null : ComponentName.unflattenFromString(flattened);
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

  private ComponentName startOwnedService(Intent intent) {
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
    return callOnMainThread(() -> app.startService(intent));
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
      ComponentName started = startOwnedService(intent);
      reply.writeNoException();
      reply.writeString(started == null ? null : started.flattenToString());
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
