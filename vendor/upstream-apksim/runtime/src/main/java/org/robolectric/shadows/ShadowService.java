package org.robolectric.shadows;


import android.app.Notification;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import dev.apksim.BackgroundWork;
import dev.apksim.BoundServices;
import android.os.Handler;
import android.os.Looper;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;

@SuppressWarnings({"UnusedDeclaration"})
@Implements(Service.class)
public class ShadowService extends ShadowContextWrapper {
  @RealObject Service realService;

  private int lastForegroundNotificationId;
  private Notification lastForegroundNotification;
  private boolean lastForegroundNotificationAttached = false;
  private boolean selfStopped = false;
  private boolean foregroundStopped;
  private boolean notificationShouldRemoved;
  private Exception exceptionForStartForeground = null;
  private int stopSelfId;
  private int stopSelfResultId;
  private int foregroundServiceType;

  @Implementation
  protected void onDestroy() {
    if (lastForegroundNotificationAttached) {
      lastForegroundNotificationAttached = false;
      removeForegroundNotification();
    }
  }

  @Implementation
  protected void stopSelf() {
    selfStopped = true;
    reconcileAfterSelfStop();
  }

  @Implementation
  protected void stopSelf(int id) {
    selfStopped = true;
    stopSelfId = id;
    reconcileAfterSelfStop();
  }

  @Implementation
  protected boolean stopSelfResult(int id) {
    int latest = BackgroundWork.latestStartId(realService);
    if (latest <= 0 || id != latest) return false;
    selfStopped = true;
    stopSelfResultId = id;
    reconcileAfterSelfStop();
    return true;
  }

  private void reconcileAfterSelfStop() {
    // ActivityManager processes stopSelf after the current Service callback unwinds.
    new Handler(Looper.getMainLooper()).post(
        () -> BoundServices.reconcileStartedServices(realService.getApplication()));
  }

  @Implementation
  protected void startForeground(int id, Notification notification) throws Exception {
    if (exceptionForStartForeground != null) throw exceptionForStartForeground;
    foregroundStopped = false;
    lastForegroundNotificationId = id;
    lastForegroundNotification = notification;
    lastForegroundNotificationAttached = true;
    notification.flags |= Notification.FLAG_FOREGROUND_SERVICE;
    NotificationManager nm = (NotificationManager) RuntimeEnvironment.getApplication()
        .getSystemService(Context.NOTIFICATION_SERVICE);
    nm.notify(id, notification);
    foregroundServiceType = 0;
  }

  @Implementation(minSdk = 29)
  protected void startForeground(int id, Notification notification, int foregroundServiceType) throws Exception {
    startForeground(id, notification);
    this.foregroundServiceType = foregroundServiceType;
  }

  @Implementation
  protected void stopForeground(boolean removeNotification) {
    foregroundStopped = true;
    notificationShouldRemoved = removeNotification;
    if (removeNotification) removeForegroundNotification();
  }

  @Implementation(minSdk = 29)
  protected int getForegroundServiceType() {
    return foregroundServiceType;
  }

  @Implementation(minSdk = 24)
  protected void stopForeground(int flags) {
    if ((flags & Service.STOP_FOREGROUND_DETACH) != 0) lastForegroundNotificationAttached = false;
    stopForeground((flags & Service.STOP_FOREGROUND_REMOVE) != 0);
  }

  private void removeForegroundNotification() {
    NotificationManager nm = (NotificationManager) RuntimeEnvironment.getApplication()
        .getSystemService(Context.NOTIFICATION_SERVICE);
    nm.cancel(lastForegroundNotificationId);
    lastForegroundNotification = null;
    lastForegroundNotificationAttached = false;
  }

  public int getLastForegroundNotificationId() { return lastForegroundNotificationId; }
  public Notification getLastForegroundNotification() { return lastForegroundNotification; }
  public boolean isLastForegroundNotificationAttached() { return lastForegroundNotificationAttached; }
  public boolean isStoppedBySelf() { return selfStopped; }
  public boolean isForegroundStopped() { return foregroundStopped; }
  public boolean getNotificationShouldRemoved() { return notificationShouldRemoved; }
  public int getStopSelfId() { return stopSelfId; }
  public int getStopSelfResultId() { return stopSelfResultId; }
  public void setThrowInStartForeground(Exception e) { exceptionForStartForeground = e; }
}
