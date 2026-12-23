package dev.apksim;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Entry point for a same-APK secondary process.
 *
 * <p>It deliberately reuses the normal APKSIM Main launch pipeline so manifest parsing,
 * class translation, ShadowSimProcess identity and Application creation stay consistent.
 * This bootstrap does not yet dispatch Service, Receiver or Activity instances.
 */
public final class ChildApkProcessMain {
  private ChildApkProcessMain() {}

  public static void main(String[] args) throws Exception {
    if (args == null || args.length != 5) {
      throw new IllegalArgumentException("expected cache root, APK path, package name, process name and data slot");
    }
    Path cacheRoot = Path.of(args[0]).toAbsolutePath().normalize();
    Path apk = Path.of(args[1]).toAbsolutePath().normalize();
    String packageName = args[2];
    String processName = args[3];
    String dataSlot = args[4];

    if (!Files.isDirectory(cacheRoot)) throw new IllegalArgumentException("cache root does not exist: " + cacheRoot);
    if (!Files.isRegularFile(apk) || !Files.isReadable(apk)) throw new IllegalArgumentException("APK is not readable: " + apk);
    if (!packageName.matches("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")) {
      throw new IllegalArgumentException("invalid package name: " + packageName);
    }
    String qualifiedProcess = "[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+(:[A-Za-z0-9_.-]+)?";
    if (!processName.matches(qualifiedProcess)) {
      throw new IllegalArgumentException("invalid process name: " + processName);
    }
    if (!(processName.equals(packageName) || processName.startsWith(packageName + ":")
        || processName.matches(qualifiedProcess))) {
      throw new IllegalArgumentException("process name is not a valid Android process identifier: " + processName);
    }
    if (!dataSlot.matches("[a-z][a-z0-9-]{0,63}")) throw new IllegalArgumentException("invalid data slot: " + dataSlot);

    // Storage.initScratch expects a PID-named directory under cacheRoot/work/tmp. Keeping each
    // child separate prevents one process from sweeping or deleting another process's scratch.
    Path scratch = cacheRoot.resolve("work").resolve("tmp")
        .resolve(Long.toString(ProcessHandle.current().pid())).normalize();
    Files.createDirectories(scratch);
    System.setProperty("java.io.tmpdir", scratch.toString());
    System.setProperty("apksim.cacheRoot", cacheRoot.toString());
    System.setProperty("apksim.sharedDataSlot", dataSlot);
    System.setProperty("apksim.processName", processName);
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
