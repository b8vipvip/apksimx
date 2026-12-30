package dev.apksim;

import android.app.Service;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadows.ShadowService;

/**
 * Models Android's startId guard for stopSelfResult.
 *
 * <p>Robolectric's stock ShadowService always returns true and marks the Service stopped,
 * even when the supplied id is older than the latest start request. APKSIM tracks the
 * system-assigned id per live Service instance and only forwards a matching request.
 */
@Implements(Service.class)
public class ShadowSimService extends ShadowService {
  @RealObject private Service realService;

  @Implementation
  protected boolean stopSelfResult(int startId) {
    int latest = BackgroundWork.latestStartId(realService);
    if (latest <= 0 || startId != latest) return false;
    // stopSelf(int) is the stock shadow's supported state transition; it records the id
    // and causes BackgroundWork to destroy the instance on its next lifecycle tick.
    realService.stopSelf(startId);
    return true;
  }
}
