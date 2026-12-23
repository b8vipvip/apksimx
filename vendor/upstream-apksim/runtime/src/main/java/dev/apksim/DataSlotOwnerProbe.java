package dev.apksim;

import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/** Test-only helper process that holds an app data slot's owner lock while a child JVM attaches to it. */
public final class DataSlotOwnerProbe {
  private DataSlotOwnerProbe() {}

  public static void main(String[] args) throws Exception {
    if (args == null || args.length != 3) {
      throw new IllegalArgumentException("expected cache root, package name and slot");
    }
    Path root = Path.of(args[0]).toAbsolutePath().normalize();
    String pkg = args[1];
    String slot = args[2];
    Path dir = root.resolve("data").resolve(pkg).resolve(slot);
    Files.createDirectories(dir);
    Path lockPath = dir.resolve(".lock");
    try (FileChannel channel = FileChannel.open(lockPath,
        StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        FileLock lock = channel.lock()) {
      System.out.println("DATA_SLOT_OWNER_READY pid=" + ProcessHandle.current().pid());
      System.out.flush();
      while (true) Thread.sleep(1_000);
    }
  }
}
