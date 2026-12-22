package dev.apksim;

import android.os.Process;
import android.os.SystemClock;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowProcess;

/**
 * android.os.Process as the app's own process is: its pid is this process's (as getpid() in native code says; Robolectric's
 * is 0), its start times are the launch's, and its CPU time is what the process has used.
 */
@Implements(Process.class)
public class ShadowSimProcess extends ShadowProcess {
  /**
   * Before the Application is made, at each launch and each test's setup: after a reset (a standby's, the last test's),
   * which puts them back to 0, and before the first permission is granted, as Robolectric keeps those by pid.
   * The process has its name (Process.myProcessName, /proc) before any code of the app's runs: its Application's static
   * initializer and constructor, and its AppComponentFactory. ShadowSimApplication.callAttach puts right a name only the installed package knows.
   */
  static void starting(org.robolectric.manifest.AndroidManifest manifest) {
    ShadowProcess.setPid((int) ProcessHandle.current().pid());
    long elapsed = SystemClock.elapsedRealtime();
    long uptime = SystemClock.uptimeMillis();
    Process.setStartTimes(elapsed, uptime, elapsed, uptime);
    String pkg = manifest == null ? null : manifest.getPackageName();
    if (pkg == null || pkg.isEmpty()) return;
    // A future same-APK process launcher starts another APKSIM JVM with this explicit identity.
    // Until then, ordinary launches keep the Manifest's application process unchanged.
    String name = ProcessIdentity.resolve(pkg, manifest.getProcessName(), System.getProperty("apksim.processName"));
    ShadowProcess.setProcessName(name);
    DevicePaths.processStarts(name);
  }

  /**
   * The process's CPU time. It includes the JVM's start, and a warm launch's its standby's: what an app measures with it
   * is the difference between two readings.
   */
  @Implementation
  protected static long getElapsedCpuTime() {
    return ProcessHandle.current().info().totalCpuDuration().map(java.time.Duration::toMillis).orElse(0L);
  }
}
