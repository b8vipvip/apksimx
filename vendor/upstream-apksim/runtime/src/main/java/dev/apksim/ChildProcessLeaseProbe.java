package dev.apksim;

import java.nio.file.Path;

/** Test child that joins an existing app data slot and holds its process lease until terminated. */
public final class ChildProcessLeaseProbe {
  private ChildProcessLeaseProbe() {}

  public static void main(String[] args) throws Exception {
    if (args.length != 3) throw new IllegalArgumentException("expected cache root, package name and data slot");
    Path data = Storage.attachDataDir(Path.of(args[0]), args[1], args[2]);
    System.out.println("LEASE_READY pid=" + ProcessHandle.current().pid() + " data=" + data);
    System.out.flush();
    Thread.sleep(30_000);
  }
}
