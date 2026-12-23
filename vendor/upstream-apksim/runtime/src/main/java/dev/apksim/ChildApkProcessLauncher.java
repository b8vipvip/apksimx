package dev.apksim;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Starts the APKSIM runtime for one non-main process declared by the same APK.
 *
 * <p>The child follows Main's normal manifest, translation and Application bootstrap path,
 * attaches to the parent's data slot, and starts with no Activity. Component dispatch and
 * process-specific Provider filtering are deliberately separate follow-up work.
 */
public final class ChildApkProcessLauncher implements AutoCloseable {
  private static final String READY_PREFIX = "APKSIM_CHILD_PROCESS_READY ";
  private final ChildJvmLauncher jvms = new ChildJvmLauncher();

  public ChildJvmLauncher.ManagedProcess start(
      ProcessExecutionPlan plan, String processName, Path apk, Path cacheRoot, String dataSlot, Path outputLog)
      throws IOException {
    if (plan == null) throw new IllegalArgumentException("process plan must not be null");
    if (processName == null || processName.isBlank()) throw new IllegalArgumentException("process name must not be blank");
    if (processName.equals(plan.mainProcess())) throw new IllegalArgumentException("the main APK process is not a child process");
    if (!plan.processNames().contains(processName)) throw new IllegalArgumentException("process is not declared by the APK: " + processName);
    if (apk == null || !Files.isRegularFile(apk) || !Files.isReadable(apk)) {
      throw new IllegalArgumentException("APK is not readable: " + apk);
    }
    if (cacheRoot == null || !Files.isDirectory(cacheRoot)) {
      throw new IllegalArgumentException("cache root does not exist: " + cacheRoot);
    }
    if (dataSlot == null || !dataSlot.matches("[a-z][a-z0-9-]{0,63}")) {
      throw new IllegalArgumentException("invalid shared data slot: " + dataSlot);
    }
    if (outputLog == null) throw new IllegalArgumentException("child process output log is required");
    return jvms.start(processName, ChildApkProcessMain.class.getName(),
        List.of(cacheRoot.toAbsolutePath().normalize().toString(),
            apk.toAbsolutePath().normalize().toString(), plan.packageName(), processName, dataSlot),
        outputLog);
  }

  /** Wait until the child has completed manifest and Application bootstrap, or fail with its log. */
  public void awaitReady(ChildJvmLauncher.ManagedProcess child, Path outputLog, Duration timeout)
      throws IOException, InterruptedException {
    if (child == null) throw new IllegalArgumentException("child process must not be null");
    if (outputLog == null) throw new IllegalArgumentException("output log must not be null");
    if (timeout == null || timeout.isNegative()) throw new IllegalArgumentException("timeout must be non-negative");
    long budget;
    try {
      budget = timeout.toNanos();
    } catch (ArithmeticException overflow) {
      budget = Long.MAX_VALUE;
    }
    long started = System.nanoTime();
    long deadline = budget > 0 && started > Long.MAX_VALUE - budget ? Long.MAX_VALUE : started + budget;
    String marker = READY_PREFIX + "pid=" + child.pid() + " process=" + child.processName() + " ";
    while (true) {
      String log = Files.exists(outputLog) ? Files.readString(outputLog, StandardCharsets.UTF_8) : "";
      if (log.lines().anyMatch(line -> line.startsWith(marker))) return;
      if (!child.isAlive()) throw new IOException("child exited before Application bootstrap completed; log: " + tail(log));
      long remaining = deadline - System.nanoTime();
      if (remaining <= 0) throw new IOException("timed out waiting for child Application bootstrap; log: " + tail(log));
      TimeUnit.NANOSECONDS.sleep(Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(50)));
    }
  }

  private static String tail(String value) {
    int max = 8_000;
    return value.length() <= max ? value : value.substring(value.length() - max);
  }

  @Override
  public void close() {
    jvms.close();
  }
}
