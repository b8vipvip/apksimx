package dev.apksim;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.IntConsumer;

/**
 * Starts a distinct host JVM for one declared app process.
 *
 * <p>This is the low-level process primitive only. It does not yet bootstrap Android components,
 * register the child with the system broker, assign Android UID semantics, or route Binder calls.
 */
public final class ChildJvmLauncher implements AutoCloseable {
  private boolean closed;
  private final Map<String, ManagedProcess> children = new ConcurrentHashMap<>();

  public ManagedProcess start(String processName, String mainClass, List<String> arguments, Path outputLog)
      throws IOException {
    requireText(processName, "processName");
    requireText(mainClass, "mainClass");
    if (processName.chars().anyMatch(Character::isWhitespace)) {
      throw new IllegalArgumentException("processName must not contain whitespace");
    }
    List<String> command = command(processName, mainClass, arguments);
    synchronized (children) {
      if (closed) throw new IllegalStateException("launcher is closed");
      ManagedProcess current = children.get(processName);
      if (current != null && current.isAlive()) {
        throw new IllegalStateException("process is already running: " + processName);
      }
      ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
      if (outputLog != null) {
        Path absolute = outputLog.toAbsolutePath();
        Path parent = absolute.getParent();
        if (parent != null) java.nio.file.Files.createDirectories(parent);
        builder.redirectOutput(absolute.toFile());
      } else {
        builder.redirectOutput(ProcessBuilder.Redirect.INHERIT);
      }
      Process process = builder.start();
      ManagedProcess managed = new ManagedProcess(processName, process);
      children.put(processName, managed);
      process.onExit().thenRun(() -> children.remove(processName, managed));
      return managed;
    }
  }

  /**
   * Stop all children owned by this launcher and reject subsequent launches.
   *
   * <p>Shutdown is bounded: children first receive a graceful termination request, then any
   * survivors are forcibly terminated. The method waits for process exit before returning.
   */
  @Override
  public void close() {
    close(java.time.Duration.ofSeconds(2));
  }

  /** Stop owned children, waiting no longer than the supplied total timeout. */
  public void close(java.time.Duration timeout) {
    if (timeout == null || timeout.isNegative()) {
      throw new IllegalArgumentException("timeout must be non-negative");
    }
    List<ManagedProcess> owned;
    synchronized (children) {
      if (closed) return;
      closed = true;
      owned = List.copyOf(children.values());
    }
    long timeoutNanos;
    try {
      timeoutNanos = timeout.toNanos();
    } catch (ArithmeticException overflow) {
      timeoutNanos = Long.MAX_VALUE;
    }
    long deadline = System.nanoTime() + timeoutNanos;
    for (ManagedProcess child : owned) child.destroy();
    for (ManagedProcess child : owned) {
      long remaining = Math.max(0L, deadline - System.nanoTime());
      if (remaining == 0L) break;
      try {
        child.waitFor(remaining, java.util.concurrent.TimeUnit.NANOSECONDS);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        break;
      }
    }
    List<ManagedProcess> survivors = owned.stream().filter(ManagedProcess::isAlive).toList();
    for (ManagedProcess child : survivors) child.destroyForcibly();
    for (ManagedProcess child : survivors) {
      long remaining = Math.max(0L, deadline - System.nanoTime());
      if (remaining == 0L) break;
      try {
        child.waitFor(remaining, java.util.concurrent.TimeUnit.NANOSECONDS);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        break;
      }
    }
  }

  /** Builds a deterministic child-JVM command; exposed package-wide for command-contract tests. */
  static List<String> command(String processName, String mainClass, List<String> arguments) {
    requireText(processName, "processName");
    requireText(mainClass, "mainClass");
    Path java = Path.of(System.getProperty("java.home"), "bin",
        System.getProperty("os.name", "").toLowerCase().contains("win") ? "java.exe" : "java");
    List<String> command = new ArrayList<>();
    command.add(java.toString());
    // Match the production launcher: translated APK bytecode may intentionally omit remote
    // stack-map frames, so the child must use the same verifier policy as the parent JVM.
    command.add("-XX:+UnlockDiagnosticVMOptions");
    command.add("-XX:-BytecodeVerificationRemote");
    // MappedClassPath replaces JDK URLClassPath JarLoaders with APKSIM's mapped ZIP readers.
    // Each child is a fresh JVM and must receive the same narrow module opening as the parent.
    // Match the module access required by the normal APKSIM launcher. Robolectric and the
    // mapped class path use these JDK internals during Android framework bootstrap.
    command.add("--add-opens=java.base/java.lang=ALL-UNNAMED");
    command.add("--add-opens=java.base/java.lang.reflect=ALL-UNNAMED");
    command.add("--add-opens=java.base/java.io=ALL-UNNAMED");
    command.add("--add-opens=java.base/java.net=ALL-UNNAMED");
    command.add("--add-opens=java.base/java.util=ALL-UNNAMED");
    command.add("--add-opens=java.base/java.nio=ALL-UNNAMED");
    command.add("--add-exports=java.base/jdk.internal.access=ALL-UNNAMED");
    command.add("--add-opens=java.base/jdk.internal.access=ALL-UNNAMED");
    command.add("--add-opens=java.base/jdk.internal.loader=ALL-UNNAMED");
    command.add("--add-opens=java.base/sun.nio.ch=ALL-UNNAMED");
    command.add("--add-opens=java.base/sun.net.www.protocol.jar=ALL-UNNAMED");
    command.add("--enable-native-access=ALL-UNNAMED");
    addInheritedProperty(command, "apksim.root");
    addInheritedProperty(command, "apksim.cacheRoot");
    addInheritedProperty(command, "apksim.runtime");
    addInheritedProperty(command, "robolectric.dependency.dir");
    command.add("-Dapksim.processName=" + processName);
    command.add("-Dapksim.childProcess=true");
    command.add("-cp");
    command.add(System.getProperty("java.class.path", ""));
    command.add(mainClass);
    if (arguments != null) command.addAll(arguments);
    return List.copyOf(command);
  }

  private static void addInheritedProperty(List<String> command, String name) {
    String value = System.getProperty(name);
    if (value != null && !value.isBlank()) {
      command.add("-D" + name + "=" + value);
    }
  }

  private static void requireText(String value, String name) {
    if (value == null || value.isBlank()) throw new IllegalArgumentException(name + " must not be blank");
  }

  public static final class ManagedProcess {
    private final String processName;
    private final Process process;

    private ManagedProcess(String processName, Process process) {
      this.processName = processName;
      this.process = process;
    }

    public String processName() { return processName; }
    public long pid() { return process.pid(); }
    public boolean isAlive() { return process.isAlive(); }
    /** Notify this process's exit code once, including registration after it has exited. */
    public void onExit(IntConsumer listener) {
      java.util.Objects.requireNonNull(listener, "exit listener");
      process.onExit().thenAccept(exited -> listener.accept(exited.exitValue()));
    }
    public int waitFor() throws InterruptedException { return process.waitFor(); }
    public boolean waitFor(long timeout, java.util.concurrent.TimeUnit unit) throws InterruptedException {
      return process.waitFor(timeout, unit);
    }
    public void destroy() { process.destroy(); }
    public void destroyForcibly() { process.destroyForcibly(); }
  }
}
