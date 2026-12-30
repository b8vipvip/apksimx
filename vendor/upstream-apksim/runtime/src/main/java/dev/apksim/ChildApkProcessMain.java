package dev.apksim;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Entry point for a same-APK secondary process.
 *
 * <p>It deliberately reuses the normal APKSIM Main launch pipeline so manifest parsing,
 * class translation, ShadowSimProcess identity and Application creation stay consistent.
 * Started Services are dispatched to this process through the generation-bound control Binder after bootstrap.
 * Receiver and Activity dispatch remain separate follow-up work.
 */
public final class ChildApkProcessMain {
  private ChildApkProcessMain() {}

  static void validateDeclaredProcess(ProcessExecutionPlan plan, String processName) {
    if (plan == null) throw new IllegalArgumentException("APK process plan is unavailable");
    if (processName == null || processName.isBlank()) throw new IllegalArgumentException("child process name is missing");
    if (processName.equals(plan.mainProcess())) {
      throw new IllegalArgumentException("the APK main process cannot be launched as a secondary process");
    }
    if (!plan.processNames().contains(processName)) {
      throw new IllegalArgumentException("process is not declared by the APK manifest: " + processName);
    }
  }

  public static void main(String[] args) throws Exception {
    if (args == null || args.length != 6) {
      throw new IllegalArgumentException("expected cache root, APK path, package name, process name, data slot and generation");
    }
    Path cacheRoot = Path.of(args[0]).toAbsolutePath().normalize();
    Path apk = Path.of(args[1]).toAbsolutePath().normalize();
    String packageName = args[2];
    String processName = args[3];
    String dataSlot = args[4];
    long generation;
    try {
      generation = Long.parseLong(args[5]);
    } catch (NumberFormatException invalid) {
      throw new IllegalArgumentException("invalid child process generation", invalid);
    }
    if (generation <= 0) throw new IllegalArgumentException("child process generation must be positive");

    if (!Files.isDirectory(cacheRoot)) throw new IllegalArgumentException("cache root does not exist: " + cacheRoot);
    if (!Files.isRegularFile(apk) || !Files.isReadable(apk)) throw new IllegalArgumentException("APK is not readable: " + apk);
    if (!packageName.matches("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")) {
      throw new IllegalArgumentException("invalid package name: " + packageName);
    }
    String qualifiedProcess = "[A-Za-z][A-Za-z0-9_.:-]{0,254}";
    if (!processName.matches(qualifiedProcess)) {
      throw new IllegalArgumentException("invalid process name: " + processName);
    }
    if (!dataSlot.matches("[a-z][a-z0-9-]{0,63}")) throw new IllegalArgumentException("invalid data slot: " + dataSlot);

    // Storage.initScratch expects a PID-named directory under cacheRoot/work/tmp. Keeping each
    // child separate prevents one process from sweeping or deleting another process's scratch.
    Path scratch = cacheRoot.resolve("work").resolve("tmp")
        .resolve(Long.toString(ProcessHandle.current().pid())).normalize();
    // A recycled OS PID may leave a stale scratch directory from an earlier child process.
    Storage.deleteTree(scratch);
    Files.createDirectories(scratch);
    System.setProperty("java.io.tmpdir", scratch.toString());
    System.setProperty("apksim.cacheRoot", cacheRoot.toString());
    String runtimeValue = System.getProperty("apksim.runtime");
    if (runtimeValue == null || runtimeValue.isBlank()) {
      throw new IllegalStateException("child JVM is missing -Dapksim.runtime inherited from the APKSIM launcher");
    }
    Path runtimeDir = Path.of(runtimeValue).toAbsolutePath().normalize();
    if (!Files.isDirectory(runtimeDir)
        || !Files.isDirectory(runtimeDir.resolve("fonts"))
        || !Files.isRegularFile(runtimeDir.resolve("icu").resolve("icudt.dat"))) {
      throw new IllegalStateException("child JVM APKSIM runtime directory is incomplete: " + runtimeDir);
    }
    System.setProperty("apksim.runtime", runtimeDir.toString());
    System.setProperty("apksim.sharedDataSlot", dataSlot);
    System.setProperty("apksim.providerEndpointDir",
        cacheRoot.resolve("work").resolve("provider-endpoints").resolve(dataSlot).toString());
    System.setProperty("apksim.processName", processName);
    System.setProperty("apksim.childGeneration", Long.toString(generation));
    System.setProperty("apksim.serviceEndpointDir",
        cacheRoot.resolve("work").resolve("service-endpoints").resolve(dataSlot).toString());
    System.setProperty("apksim.childProcess", "true");
    System.setProperty("apksim.childBootstrap", "true");
    System.setProperty("apksim.noActivity", "true");
    System.setProperty("apksim.noAutofill", "true");
    System.setProperty("apksim.headless", "true");
    System.setProperty("apksim.fresh", "false");
    System.setProperty("apksim.overlapDownload", "false");

    Main.main(new String[] {apk.toString()});
  }
}
