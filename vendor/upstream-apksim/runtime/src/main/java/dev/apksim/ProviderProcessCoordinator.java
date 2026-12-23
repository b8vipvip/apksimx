package dev.apksim;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Single-flight lifecycle coordinator for manifest-declared secondary APK processes.
 *
 * <p>This class owns process startup state, not Android Binder transport. Callers must use
 * {@link #ensureReady(String, Duration)} before attempting a remote component request. Concurrent
 * first requests for one process share a single startup attempt; failures are explicit and may
 * be retried by a later request.
 */
public final class ProviderProcessCoordinator implements AutoCloseable {
  public enum State { DECLARED, STARTING, READY, FAILED, STOPPED, CRASHED }

  public record Status(
      String processName,
      State state,
      long pid,
      long generation,
      long startedAtNanos,
      long readyAtNanos,
      String lastError) {}

  /** Minimal process contract, deliberately independent of a concrete JVM implementation. */
  public interface ChildProcess {
    long pid();
    boolean isAlive();
    void stop();
  }

  /** Startup adapter implemented by the APKSIM child-JVM launcher. */
  public interface Starter {
    ChildProcess start(String processName) throws Exception;
    void awaitReady(ChildProcess process, Duration timeout) throws Exception;
  }

  private static final class Slot {
    State state = State.DECLARED;
    ChildProcess process;
    long generation;
    long startedAtNanos;
    long readyAtNanos;
    String lastError;
    CompletableFuture<Status> starting;
  }

  private final ProcessExecutionPlan plan;
  private final Starter starter;
  private final Map<String, Slot> slots = new ConcurrentHashMap<>();
  private volatile boolean closed;

  public ProviderProcessCoordinator(ProcessExecutionPlan plan, Starter starter) {
    if (plan == null) throw new IllegalArgumentException("process plan must not be null");
    if (starter == null) throw new IllegalArgumentException("process starter must not be null");
    this.plan = plan;
    this.starter = starter;
    for (String name : plan.processNames()) slots.put(name, new Slot());
  }

  /**
   * Ensure the declared process is alive and has completed Application bootstrap.
   * Exactly one caller starts a given process generation; concurrent callers await its result.
   */
  public Status ensureReady(String processName, Duration timeout) throws Exception {
    requireDeclaredSecondary(processName);
    if (timeout == null || timeout.isNegative() || timeout.isZero()) {
      throw new IllegalArgumentException("startup timeout must be positive");
    }
    if (closed) throw new IllegalStateException("provider process coordinator is closed");

    Slot slot = slots.get(processName);
    CompletableFuture<Status> waitFor;
    boolean owner = false;
    long generation = 0;
    synchronized (slot) {
      refreshDead(slot, processName);
      if (slot.state == State.READY && slot.process != null && slot.process.isAlive()) return snapshot(slot, processName);
      if (slot.state == State.STARTING) {
        waitFor = slot.starting;
      } else {
        slot.state = State.STARTING;
        slot.generation++;
        generation = slot.generation;
        slot.startedAtNanos = System.nanoTime();
        slot.readyAtNanos = 0;
        slot.lastError = null;
        slot.starting = new CompletableFuture<>();
        waitFor = slot.starting;
        owner = true;
      }
    }

    if (owner) startGeneration(slot, processName, generation, timeout, waitFor);
    try {
      return waitFor.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
    } catch (TimeoutException timeoutError) {
      throw new TimeoutException("timed out waiting for provider process " + processName
          + " to become ready; state=" + status(processName).state());
    } catch (ExecutionException failed) {
      Throwable cause = failed.getCause();
      if (cause instanceof Exception exception) throw exception;
      throw new IllegalStateException("provider process startup failed: " + processName, cause);
    }
  }

  private void startGeneration(
      Slot slot, String processName, long generation, Duration timeout, CompletableFuture<Status> completion) {
    ChildProcess child = null;
    try {
      child = starter.start(processName);
      if (child == null) throw new IllegalStateException("starter returned no process for " + processName);
      synchronized (slot) {
        if (slot.generation != generation || slot.state != State.STARTING) {
          child.stop();
          throw new IllegalStateException("provider process startup was cancelled: " + processName);
        }
        // Publish the handle while STARTING so close() can terminate a child that is still bootstrapping.
        slot.process = child;
      }
      if (!child.isAlive()) throw new IllegalStateException("child exited immediately after launch: " + processName);
      starter.awaitReady(child, timeout);
      if (!child.isAlive()) throw new IllegalStateException("child exited before READY: " + processName);
      Status ready;
      synchronized (slot) {
        if (slot.generation != generation || slot.state != State.STARTING) {
          child.stop();
          throw new IllegalStateException("provider process generation was superseded: " + processName);
        }
        slot.state = State.READY;
        slot.readyAtNanos = System.nanoTime();
        ready = snapshot(slot, processName);
      }
      completion.complete(ready);
    } catch (Throwable error) {
      if (child != null && child.isAlive()) child.stop();
      Status failed;
      synchronized (slot) {
        if (slot.generation == generation && slot.state != State.STOPPED) {
          slot.process = null;
          slot.state = child != null && !child.isAlive() ? State.CRASHED : State.FAILED;
          slot.lastError = message(error);
        }
        failed = snapshot(slot, processName);
      }
      completion.completeExceptionally(new IllegalStateException(
          "provider process " + processName + " failed to become ready (" + failed.state() + "): " + failed.lastError(), error));
    }
  }

  public Status status(String processName) {
    requireDeclared(processName);
    Slot slot = slots.get(processName);
    synchronized (slot) {
      refreshDead(slot, processName);
      return snapshot(slot, processName);
    }
  }

  /** Mark a child exit observed by the supervisor; stale generations cannot overwrite a replacement. */
  public void processExited(String processName, long generation, String reason) {
    requireDeclared(processName);
    Slot slot = slots.get(processName);
    synchronized (slot) {
      if (slot.generation != generation || slot.state == State.STOPPED) return;
      slot.process = null;
      slot.state = State.CRASHED;
      slot.lastError = reason == null || reason.isBlank() ? "child process exited" : reason;
    }
  }

  public List<Status> statuses() {
    List<Status> result = new ArrayList<>();
    for (String process : plan.processNames()) result.add(status(process));
    return List.copyOf(result);
  }

  private void refreshDead(Slot slot, String processName) {
    if (slot.state == State.READY && slot.process != null && !slot.process.isAlive()) {
      slot.process = null;
      slot.state = State.CRASHED;
      slot.lastError = "child process exited before the next request: " + processName;
    }
  }

  private static Status snapshot(Slot slot, String processName) {
    return new Status(processName, slot.state, slot.process == null ? -1 : slot.process.pid(),
        slot.generation, slot.startedAtNanos, slot.readyAtNanos, slot.lastError);
  }

  private void requireDeclaredSecondary(String processName) {
    requireDeclared(processName);
    if (plan.mainProcess().equals(processName)) {
      throw new IllegalArgumentException("the APK main process is not a secondary provider process");
    }
  }

  private void requireDeclared(String processName) {
    if (processName == null || !slots.containsKey(processName)) {
      throw new IllegalArgumentException("process is not declared by the APK: " + processName);
    }
  }

  private static String message(Throwable error) {
    String message = error.getMessage();
    return message == null || message.isBlank() ? error.getClass().getSimpleName() : message;
  }

  @Override
  public void close() {
    closed = true;
    for (Map.Entry<String, Slot> entry : slots.entrySet()) {
      Slot slot = entry.getValue();
      synchronized (slot) {
        if (slot.process != null) {
          slot.process.stop();
          slot.process = null;
        }
        if (slot.state != State.DECLARED) slot.state = State.STOPPED;
        if (slot.starting != null && !slot.starting.isDone()) {
          slot.starting.completeExceptionally(new IllegalStateException("provider process coordinator closed"));
        }
      }
    }
  }
}
