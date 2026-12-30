package dev.apksim;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Starts the APKSIM runtime for one non-main process declared by the same APK.
 *
 * <p>The child follows Main's normal manifest, translation and Application bootstrap path,
 * attaches to the parent's data slot, and starts with no Activity. Provider and started-Service
 * endpoints are published after Application bootstrap; Receiver and Activity dispatch remain follow-up work.
 */
public final class ChildApkProcessLauncher implements AutoCloseable {
  private static final String READY_PREFIX = "APKSIM_CHILD_PROCESS_READY ";
  private final ChildJvmLauncher jvms = new ChildJvmLauncher();

  private static final class CoordinatedChild implements ProviderProcessCoordinator.ChildProcess {
    final ChildJvmLauncher.ManagedProcess process;
    final Path outputLog;

    CoordinatedChild(ChildJvmLauncher.ManagedProcess process, Path outputLog) {
      this.process = process;
      this.outputLog = outputLog;
    }

    @Override public long pid() { return process.pid(); }
    @Override public boolean isAlive() { return process.isAlive(); }
    @Override public void onExit(Consumer<String> listener) {
      process.onExit(code -> listener.accept("child JVM exited (exit code " + code + ")"));
    }
    @Override
    public synchronized void stop() {
      if (!process.isAlive()) return;
      process.destroy();
      try {
        if (!process.waitFor(2, java.util.concurrent.TimeUnit.SECONDS)) {
          process.destroyForcibly();
          process.waitFor(2, java.util.concurrent.TimeUnit.SECONDS);
        }
      } catch (InterruptedException interrupted) {
        process.destroyForcibly();
        Thread.currentThread().interrupt();
      }
    }
  }

  /**
   * Build a single-flight, on-demand process coordinator backed by this real child-JVM launcher.
   * The coordinator waits for the child's normal Application READY marker before reporting READY.
   */
  public ProviderProcessCoordinator coordinator(
      ProcessExecutionPlan plan, Path apk, Path cacheRoot, String dataSlot, Path logRoot) {
    if (logRoot == null) throw new IllegalArgumentException("child process log root is required");
    return new ProviderProcessCoordinator(plan, new ProviderProcessCoordinator.Starter() {
      @Override
      public ProviderProcessCoordinator.ChildProcess start(String processName) throws Exception {
        String file = java.util.HexFormat.of().formatHex(
            java.security.MessageDigest.getInstance("SHA-256")
                .digest(processName.getBytes(java.nio.charset.StandardCharsets.UTF_8))).substring(0, 16);
        Path log = logRoot.resolve(file + ".log");
        return new CoordinatedChild(ChildApkProcessLauncher.this.start(
            plan, processName, apk, cacheRoot, dataSlot, log), log);
      }

      @Override
      public ProviderProcessCoordinator.ChildProcess start(String processName, long generation) throws Exception {
        String file = java.util.HexFormat.of().formatHex(
            java.security.MessageDigest.getInstance("SHA-256")
                .digest(processName.getBytes(java.nio.charset.StandardCharsets.UTF_8))).substring(0, 16);
        Path log = logRoot.resolve(file + ".log");
        return new CoordinatedChild(ChildApkProcessLauncher.this.start(
            plan, processName, apk, cacheRoot, dataSlot, generation, log), log);
      }

      @Override
      public void awaitReady(ProviderProcessCoordinator.ChildProcess child, Duration timeout) throws Exception {
        if (!(child instanceof CoordinatedChild coordinated)) {
          throw new IllegalArgumentException("child was not created by this APKSIM launcher");
        }
        ChildApkProcessLauncher.this.awaitReady(coordinated.process, coordinated.outputLog, timeout);
      }
    });
  }

  public ChildJvmLauncher.ManagedProcess start(
      ProcessExecutionPlan plan, String processName, Path apk, Path cacheRoot, String dataSlot, Path outputLog)
      throws IOException {
    return start(plan, processName, apk, cacheRoot, dataSlot, 1L, outputLog);
  }

  public ChildJvmLauncher.ManagedProcess start(
      ProcessExecutionPlan plan, String processName, Path apk, Path cacheRoot, String dataSlot,
      long generation, Path outputLog) throws IOException {
    if (plan == null) throw new IllegalArgumentException("process plan must not be null");
    if (processName == null || processName.isBlank()) throw new IllegalArgumentException("process name must not be blank");
    // Never silently emulate android:isolatedProcess with the app's ordinary UID.
    plan.requireSupportedProcess(processName);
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
    if (generation <= 0) throw new IllegalArgumentException("child process generation must be positive");
    if (outputLog == null) throw new IllegalArgumentException("child process output log is required");
    return jvms.start(processName, ChildApkProcessMain.class.getName(),
        List.of(cacheRoot.toAbsolutePath().normalize().toString(),
            apk.toAbsolutePath().normalize().toString(), plan.packageName(), processName, dataSlot,
            Long.toString(generation)),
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
    long deadline = System.nanoTime() + budget;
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
