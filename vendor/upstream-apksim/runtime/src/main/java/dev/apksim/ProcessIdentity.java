package dev.apksim;

/**
 * Resolves the Android process identity for one APKSIM JVM.
 *
 * <p>The launcher may set {@code -Dapksim.processName=PACKAGE:remote} when it starts a
 * secondary process. Without that override, the application's Manifest process is used.
 * A leading-colon process name is always expanded against the APK package name.
 *
 * <p>This class only selects the identity reported by this JVM. It does not start a process,
 * create a distinct PID/UID, or provide Binder isolation by itself.
 */
public final class ProcessIdentity {
  private ProcessIdentity() {}

  public static String resolve(String packageName, String manifestProcessName, String requestedProcessName) {
    if (packageName == null || packageName.isBlank()) {
      throw new IllegalArgumentException("packageName must not be blank");
    }
    String process = requestedProcessName;
    if (process == null || process.isBlank()) process = manifestProcessName;
    if (process == null || process.isBlank()) process = packageName;
    if (process.startsWith(":")) return packageName + process;
    return process;
  }
}
