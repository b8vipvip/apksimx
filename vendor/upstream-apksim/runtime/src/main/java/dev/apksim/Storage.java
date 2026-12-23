package dev.apksim;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.FileVisitResult;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.StandardOpenOption;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * Where an instance keeps its files. App data survives restarts, like on a device; the first running
 * instance of an app gets its normal data, and further concurrent instances get their own. Everything
 * else is scratch, removed on exit and swept on the next launch if a process was killed.
 */
final class Storage {
  private static FileLock held; // Exclusive owner lock for an ordinary app instance.
  private static FileChannel heldChannel;
  private static FileLock processLease;
  private static FileChannel processLeaseChannel;
  private static volatile String heldSlot;

  /** The name of the data slot this process holds (default, instance-1, serve-0...), or null before one is taken. */
  static String heldSlot() {
    return heldSlot;
  }
  private static Path scratch;

  private Storage() {}

  /** This process's scratch folder (work/tmp/PID), swept on a later launch once the process is gone. */
  static Path scratch() {
    return scratch != null ? scratch : Path.of(System.getProperty("java.io.tmpdir"));
  }

  /** The launcher points java.io.tmpdir at work/tmp/PID, since the JDK reads it only at startup. */
  static void initScratch() throws IOException {
    if (scratch != null) return;  // a standby did it before it waited
    scratch = Path.of(System.getProperty("java.io.tmpdir"));
    // Not a beamed instance's to do: it may not read the others' (BeamSandbox); ordinary launches and the agent sweep.
    if (BeamSandbox.ON) return;
    try {
      sweepDeadInstances(scratch.getParent());
    } catch (IOException e) {
      System.err.println("[apksim] could not sweep old scratch folders: " + e);  // the next launch does
    }
  }

  private static void sweepDeadInstances(Path base) throws IOException {
    try (Stream<Path> dirs = Files.list(base)) {
      dirs.forEach(d -> {
        String name = d.getFileName().toString();
        try {
          if (name.startsWith(".sweep-")) {
            // A folder another sweeper claimed: its owner is the last number. Taken over only if that one died.
            long owner = Long.parseLong(name.substring(name.lastIndexOf('-') + 1));
            if (ProcessHandle.of(owner).map(ProcessHandle::isAlive).orElse(false)) return;
            deleteTree(d);
            return;
          }
          long pid = Long.parseLong(name);
          if (ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)) return;
        } catch (NumberFormatException e) {
          return; // Not one of ours.
        }
        // Claim the dead folder by renaming it, so only one sweeper deletes it; losing the race (or any failure) is fine.
        Path claimed = d.resolveSibling(".sweep-" + d.getFileName() + "-" + ProcessHandle.current().pid());
        try {
          Files.move(d, claimed);
        } catch (IOException | RuntimeException e) {
          return;  // gone already, or another sweeper has it
        }
        deleteTree(claimed);
      });
    } catch (UncheckedIOException e) {
      // Same: best effort.
    }
  }

  static void deleteScratch() {
    if (scratch != null) deleteTree(scratch);
  }

  static void deleteTree(Path dir) {
    // Walking does not follow symlinks, so the link to the persistent data dir is removed, not its target. Files that
    // vanish mid-walk (another sweeper, a reaped process finishing its own cleanup) are not errors.
    try {
      Files.walkFileTree(dir, new SimpleFileVisitor<>() {
        @Override
        public FileVisitResult visitFile(Path f, BasicFileAttributes a) {
          try {
            Files.deleteIfExists(f);
          } catch (IOException e) {
            // Best effort: the next launch sweeps it again.
          }
          return FileVisitResult.CONTINUE;
        }

        @Override
        public FileVisitResult visitFileFailed(Path f, IOException e) {
          return FileVisitResult.CONTINUE;
        }

        @Override
        public FileVisitResult postVisitDirectory(Path d, IOException e) {
          try {
            Files.deleteIfExists(d);
          } catch (IOException ex) {
            // Same.
          }
          return FileVisitResult.CONTINUE;
        }
      });
    } catch (IOException | RuntimeException e) {
      // Same.
    }
  }


  /**
   * Attach this JVM to an existing app data slot without claiming the instance-owner lock.
   * Each secondary process holds its own PID lease, so the slot cannot be reassigned if the
   * original process exits unexpectedly while a child is still alive.
   */
  static Path attachDataDir(Path root, String pkg, String slot) throws IOException {
    if (pkg == null || !pkg.matches("[A-Za-z0-9_.]+")) throw new IOException("invalid package name");
    if (slot == null || !slot.matches("[a-z][a-z0-9-]{0,63}")) throw new IOException("invalid shared data slot");
    if (processLease != null && processLease.isValid() && slot.equals(heldSlot)) {
      return root.resolve("data").resolve(pkg).resolve(slot);
    }
    Path dir = root.resolve("data").resolve(pkg).resolve(slot).normalize();
    if (!dir.startsWith(root.resolve("data").normalize()) || !Files.isDirectory(dir)) {
      throw new IOException("shared app data slot does not exist: " + slot);
    }
    Path ownerLock = dir.resolve(".lock");
    if (!Files.isRegularFile(ownerLock)) throw new IOException("shared app data slot has no owner lock: " + slot);
    // A child may attach only while the instance owner still holds the exclusive slot lock.
    try (FileChannel owner = FileChannel.open(ownerLock, StandardOpenOption.WRITE)) {
      try {
        FileLock probe = owner.tryLock();
        if (probe != null) {
          probe.release();
          throw new IOException("shared app data slot has no active owner: " + slot);
        }
      } catch (java.nio.channels.OverlappingFileLockException e) {
        throw new IOException("shared data attachment must run in a separate JVM", e);
      }
    }
    Path leases = dir.resolve(".process-locks");
    Files.createDirectories(leases);
    // A unique token prevents PID reuse from racing stale-file reclamation and locking an unlinked inode.
    Path leasePath = leases.resolve(ProcessHandle.current().pid() + "-" + java.util.UUID.randomUUID() + ".lock");
    FileChannel channel = FileChannel.open(leasePath, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
    FileLock lease;
    try {
      lease = channel.tryLock();
    } catch (java.nio.channels.OverlappingFileLockException e) {
      channel.close();
      throw new IOException("this JVM already holds a process lease for slot " + slot, e);
    }
    if (lease == null) {
      channel.close();
      throw new IOException("process lease is already held for PID " + ProcessHandle.current().pid());
    }
    processLeaseChannel = channel;
    processLease = lease;
    heldSlot = slot;
    return dir;
  }

  /** True when any secondary process still holds a lease in this slot; stale lease files are removed. */
  private static boolean hasLiveProcessLeases(Path dir) throws IOException {
    Path leases = dir.resolve(".process-locks");
    if (!Files.isDirectory(leases)) return false;
    try (Stream<Path> files = Files.list(leases)) {
      for (Path file : files.toList()) {
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
          FileLock lock;
          try {
            lock = channel.tryLock();
          } catch (java.nio.channels.OverlappingFileLockException e) {
            return true;
          }
          if (lock == null) return true;
          lock.release();
        } catch (java.nio.file.NoSuchFileException ignored) {
          // A child released and removed its lease concurrently.
        }
        Files.deleteIfExists(file);
      }
    }
    return false;
  }

  /**
   * A path from a command, against the launch's working directory. Not Path.toAbsolutePath: the JDK fixes that at
   * JVM start, and an instance from a standby (Standby) started elsewhere and moved to the launch's directory.
   */
  static Path absolute(String path) {
    return Path.of(System.getProperty("user.dir")).resolve(path);
  }

  /**
   * A suffix for a file written beside its final name and renamed into place. Not the PID alone: processes in separate
   * containers sharing one cache volume (docker run per test) often have the same PID.
   */
  static String tmpTag() {
    return "." + ProcessHandle.current().pid() + "-" + Long.toHexString(java.util.concurrent.ThreadLocalRandom.current().nextLong()) + ".tmp";
  }

  /** Empties a data directory this instance holds (Storage.dataDir), keeping its lock. */
  static void clearDataDir(Path dir) throws IOException {
    // Not deleteTree's best effort: a launch that asked for fresh data must not go on with some of the old.
    List<Path> paths;
    try (Stream<Path> all = Files.walk(dir)) {
      paths = all.filter(p -> !p.equals(dir) && !p.equals(dir.resolve(".lock"))).sorted(Comparator.reverseOrder()).toList();
    }
    for (Path p : paths) Files.delete(p);  // walking does not follow links, so a link is removed, not its target
  }

  /**
   * The persistent data directory for this instance: the first free of default, instance-1, ... or, with
   * {@code --data-slots NAME} (apksim serve), of NAME-0, NAME-1, ..., which an ordinary launch never takes, so a
   * served session's --fresh never empties the owner's own data.
   */
  static Path dataDir(Path root, String pkg) throws IOException {
    String sharedSlot = System.getProperty("apksim.sharedDataSlot");
    if (sharedSlot != null && !sharedSlot.isBlank()) return attachDataDir(root, pkg, sharedSlot);
    String name = System.getProperty("apksim.dataSlots");
    if (name != null && !name.matches("[a-z][a-z0-9]{0,15}")) throw new IOException("bad --data-slots name: " + name);
    // An app that restarted its process comes back in the slot it left (Restarts), and in no other: the instance that
    // held it is ending (a session starts the next one as soon as the launcher's client has gone), so it is waited for.
    String kept = Restarts.slot();
    if (kept != null) {
      boolean ours = name != null ? kept.startsWith(name + "-") : kept.equals("default") || kept.startsWith("instance-");
      if (!ours) throw new IOException("the restarted app's data slot " + kept + " is not one of this launch's");
      Path dir = root.resolve("data").resolve(pkg).resolve(kept);
      Files.createDirectories(dir);
      for (long until = System.nanoTime() + 10_000_000_000L; ; ) {
        FileChannel lock = FileChannel.open(dir.resolve(".lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        FileLock l = lock.tryLock();
        if (l != null) {
          if (hasLiveProcessLeases(dir)) {
            l.release();
            lock.close();
            return attachDataDir(root, pkg, kept);
          }
          held = l;
          heldChannel = lock;
          heldSlot = kept;
          return dir;
        }
        lock.close();
        if (System.nanoTime() > until) throw new IOException("the restarted app's data slot " + kept + " is still held");
        try {
          Thread.sleep(50);
        } catch (InterruptedException e) {
          throw new IOException("interrupted waiting for the data slot " + kept);
        }
      }
    }
    for (int slot = 0; ; slot++) {
      String slotName = name != null ? name + "-" + slot : slot == 0 ? "default" : "instance-" + slot;
      Path dir = root.resolve("data").resolve(pkg).resolve(slotName);
      Files.createDirectories(dir);
      FileChannel lock = FileChannel.open(dir.resolve(".lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
      FileLock l = lock.tryLock();
      if (l != null) {
        if (hasLiveProcessLeases(dir)) {
          l.release();
          lock.close();
          continue;
        }
        held = l;
        heldChannel = lock;
        heldSlot = slotName;
        return dir;
      }
      lock.close();
    }
  }
}
