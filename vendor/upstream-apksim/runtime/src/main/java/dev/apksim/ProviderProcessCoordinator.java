package dev.apksim;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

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

  /** A supervised child generation that exited after being launched. */
  public record ExitEvent(String processName, long generation, String reason) {}

  /** Minimal process contract, deliberately independent of a concrete JVM implementation. */
  public interface ChildProcess {
    long pid();
    boolean isAlive();
    void stop();
    /** Register for actual child exit when supported; already exited children may notify immediately. */
    default void onExit(Consumer<String> listener) {}
  }

  /** Startup adapter implemented by the APKSIM child-JVM launcher. */
  public interface Starter {
    ChildProcess start(String processName) throws Exception;
    /** Generation-aware hook; legacy starters remain source-compatible. */
    default ChildProcess start(String processName, long generation) throws Exception {
      return start(processName);
    }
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
    boolean stoppingAfterFailure;
  }

  private final ProcessExecutionPlan plan;
  private final Starter starter;
  private final Map<String, Slot> slots = new ConcurrentHashMap<>();
  private final java.util.concurrent.CopyOnWriteArrayList<Consumer<ExitEvent>> exitListeners =
      new java.util.concurrent.CopyOnWriteArrayList<>();
  private final ExecutorService startupExecutor = Executors.newCachedThreadPool(new ThreadFactory() {
    private final AtomicInteger sequence = new AtomicInteger();
    @Override public Thread newThread(Runnable task) {
      Thread thread = new Thread(task, "apksim-provider-start-" + sequence.incrementAndGet());
      thread.setDaemon(true);
      return thread;
    }
  });
  private volatile boolean closed;

  /** Register a parent-side observer for child exits. Callbacks run after the slot lock is released. */
  public AutoCloseable addExitListener(Consumer<ExitEvent> listener) {
    if (listener == null) throw new IllegalArgumentException("exit listener is required");
    if (closed) throw new IllegalStateException("process coordinator is closed");
    exitListeners.add(listener);
    return () -> exitListeners.remove(listener);
  }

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

    long timeoutNanos = timeoutNanos(timeout);
    // nanoTime has an arbitrary origin and may wrap; elapsed/remaining differences are valid
    // for intervals up to Long.MAX_VALUE nanoseconds, even across the signed boundary.
    long deadline = System.nanoTime() + timeoutNanos;
    Slot slot = slots.get(processName);
    CompletableFuture<Status> waitFor;
    boolean owner = false;
    long generation = 0;
    synchronized (slot) {
      if (closed) throw new IllegalStateException("provider process coordinator is closed");
      refreshDead(slot, processName);
      if (slot.state == State.FAILED && slot.process != null) {
        throw new IllegalStateException("previous failed provider child is still alive: " + processName
            + "; " + slot.lastError);
      }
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
        slot.stoppingAfterFailure = false;
        slot.starting = new CompletableFuture<>();
        waitFor = slot.starting;
        owner = true;
      }
    }

    if (owner) {
      long startupDeadline = deadline;
      long startupGeneration = generation;
      try {
        startupExecutor.execute(() -> startGeneration(slot, processName, startupGeneration, startupDeadline, waitFor));
      } catch (RejectedExecutionException rejected) {
        // close() may shut down the executor after the slot has become STARTING.
        synchronized (slot) {
          if (slot.generation == startupGeneration && slot.state == State.STARTING) {
            slot.state = State.STOPPED;
            slot.lastError = "provider process coordinator closed";
          }
          waitFor.completeExceptionally(new IllegalStateException("provider process coordinator closed", rejected));
        }
      }
    }
    try {
      return waitFor.get(Math.max(0L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
    } catch (TimeoutException timeoutError) {
      throw new TimeoutException("timed out waiting for provider process " + processName
          + " to become ready");
    } catch (ExecutionException failed) {
      Throwable cause = failed.getCause();
      if (cause instanceof Exception exception) throw exception;
      throw new IllegalStateException("provider process startup failed: " + processName, cause);
    }
  }

  private void startGeneration(
      Slot slot, String processName, long generation, long deadlineNanos, CompletableFuture<Status> completion) {
    ChildProcess child = null;
    try {
      if (closed) throw new IllegalStateException("provider process coordinator is closed");
      child = starter.start(processName, generation);
      if (child == null) throw new IllegalStateException("starter returned no process for " + processName);
      synchronized (slot) {
        if (closed || slot.generation != generation || slot.state != State.STARTING) {
          throw new IllegalStateException("provider process startup was cancelled: " + processName);
        }
        // Publish the handle while STARTING so close() can terminate a child that is still bootstrapping.
        slot.process = child;
      }
      // Register against this exact generation after the handle is published. The real JVM
      // can have already exited; registration must handle that case too.
      child.onExit(reason -> processExited(processName, generation, reason));
      if (!child.isAlive()) throw new IllegalStateException("child exited immediately after launch: " + processName);
      long remaining = deadlineNanos - System.nanoTime();
      if (remaining <= 0) throw new TimeoutException("provider process startup deadline expired before READY: " + processName);
      starter.awaitReady(child, Duration.ofNanos(remaining));
      if (!child.isAlive()) throw new IllegalStateException("child exited before READY: " + processName);
      synchronized (slot) {
        if (closed || slot.generation != generation || slot.state != State.STARTING) {
          throw new IllegalStateException("provider process generation was superseded: " + processName);
        }
        if (!child.isAlive()) throw new IllegalStateException("child exited before READY: " + processName);
        // A Starter may return normally after its allotted READY wait. Never publish a late
        // generation as READY, including time spent waiting to reacquire the slot monitor.
        long readyAt = System.nanoTime();
        if (deadlineNanos - readyAt <= 0) {
          throw new TimeoutException("provider process startup deadline expired before READY: " + processName);
        }
        slot.state = State.READY;
        slot.readyAtNanos = readyAt;
        completion.complete(snapshot(slot, processName));
      }
    } catch (Throwable error) {
      synchronized (slot) {
        if (slot.generation == generation && slot.state == State.STARTING) {
          // An exit caused by our cleanup must not replace the original bootstrap error.
          slot.stoppingAfterFailure = true;
        }
      }
      try {
        if (child != null && child.isAlive()) child.stop();
      } catch (RuntimeException cleanupError) {
        if (cleanupError != error) error.addSuppressed(cleanupError);
      }
      Status failed;
      synchronized (slot) {
        if (slot.generation == generation && slot.state == State.STARTING) {
          boolean stillAlive = child != null && child.isAlive();
          // A termination attempt can fail or time out. Retain ownership until the
          // child actually exits (or a later close can attempt to stop it again).
          slot.process = stillAlive ? child : null;
          slot.state = child != null && !stillAlive ? State.CRASHED : State.FAILED;
          slot.lastError = message(error);
          slot.stoppingAfterFailure = false;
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
    ExitEvent event;
    synchronized (slot) {
      if (closed || slot.generation != generation || slot.stoppingAfterFailure
          || (slot.state != State.STARTING && slot.state != State.READY
              && !(slot.state == State.FAILED && slot.process != null))) return;
      boolean starting = slot.state == State.STARTING;
      boolean failed = slot.state == State.FAILED;
      slot.process = null;
      slot.state = State.CRASHED;
      if (!failed) slot.lastError = reason == null || reason.isBlank() ? "child process exited" : reason;
      event = new ExitEvent(processName, generation, slot.lastError);
      if (starting && slot.starting != null) {
        // The supervisor has observed the child's death: wake every startup waiter now,
        // rather than waiting for awaitReady to return or for their individual deadlines.
        slot.starting.completeExceptionally(new IllegalStateException(
            "provider process " + processName + " exited during startup: " + slot.lastError));
      }
    }
    // Never run parent callbacks while holding a slot monitor: they may schedule a replacement.
    for (Consumer<ExitEvent> listener : exitListeners) {
      try {
        listener.accept(event);
      } catch (RuntimeException failure) {
        System.err.println("[apksim] child-exit listener failed for " + processName + ": " + failure);
      }
    }
  }

  public List<Status> statuses() {
    List<Status> result = new ArrayList<>();
    for (String process : plan.processNames()) result.add(status(process));
    return List.copyOf(result);
  }

  private void refreshDead(Slot slot, String processName) {
    if ((slot.state == State.READY || slot.state == State.FAILED)
        && slot.process != null && !slot.process.isAlive()) {
      boolean failed = slot.state == State.FAILED;
      slot.process = null;
      slot.state = State.CRASHED;
      if (!failed) slot.lastError = "child process exited before the next request: " + processName;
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

  private static long timeoutNanos(Duration timeout) {
    try {
      return timeout.toNanos();
    } catch (ArithmeticException overflow) {
      return Long.MAX_VALUE;
    }
  }

  private static String message(Throwable error) {
    String message = error.getMessage();
    return message == null || message.isBlank() ? error.getClass().getSimpleName() : message;
  }

  @Override
  public synchronized void close() {
    closed = true;
    List<ChildProcess> owned = new ArrayList<>();
    for (Slot slot : slots.values()) {
      synchronized (slot) {
        if (slot.process != null) {
          owned.add(slot.process);
          slot.process = null;
        }
        if (slot.state != State.DECLARED) slot.state = State.STOPPED;
        if (slot.starting != null && !slot.starting.isDone()) {
          slot.starting.completeExceptionally(new IllegalStateException("provider process coordinator closed"));
        }
      }
    }
    // Publish STOPPED and wake all waiters before interrupting or stopping a child. A slow
    // or unresponsive child must not hold the slot monitor or block the other waiters.
    exitListeners.clear();
    startupExecutor.shutdownNow();
    RuntimeException failure = null;
    for (ChildProcess child : owned) {
      try {
        child.stop();
      } catch (RuntimeException stopError) {
        if (failure == null) failure = stopError;
        else if (failure != stopError) failure.addSuppressed(stopError);
      }
    }
    if (failure != null) throw failure;
  }
}
