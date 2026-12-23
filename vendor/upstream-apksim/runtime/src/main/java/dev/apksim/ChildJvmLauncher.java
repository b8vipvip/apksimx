package dev.apksim;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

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

  /** Stop all children owned by this launcher and reject subsequent launches. */
  @Override
  public void close() {
    synchronized (children) {
      closed = true;
      for (ManagedProcess child : children.values()) child.destroyForcibly();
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
    command.add("-Dapksim.processName=" + processName);
    command.add("-Dapksim.childProcess=true");
    command.add("-cp");
    command.add(System.getProperty("java.class.path", ""));
    command.add(mainClass);
    if (arguments != null) command.addAll(arguments);
    return List.copyOf(command);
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
    public int waitFor() throws InterruptedException { return process.waitFor(); }
    public boolean waitFor(long timeout, java.util.concurrent.TimeUnit unit) throws InterruptedException {
      return process.waitFor(timeout, unit);
    }
    public void destroy() { process.destroy(); }
    public void destroyForcibly() { process.destroyForcibly(); }
  }
}
