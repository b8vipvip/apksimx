package dev.apksim;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Properties;

/**
 * Atomic, generation-bound discovery record for a same-APK child Service dispatcher.
 *
 * <p>The descriptor is deliberately only a rendezvous record: consumers must still validate
 * the owning process generation with ProviderProcessCoordinator before using its Binder endpoint.
 * A stale record must never be treated as a live Service process.
 */
public final class ChildServiceEndpointManifest {

  public record Descriptor(
      String packageName, String processName, long pid, long generation, String binderEndpoint, int binderHandle) {
    public Descriptor {
      requirePackage(packageName);
      requireProcess(processName);
      if (pid <= 0) throw new IllegalArgumentException("child pid must be positive");
      if (generation <= 0) throw new IllegalArgumentException("child generation must be positive");
      if (!validEndpoint(binderEndpoint)) throw new IllegalArgumentException("invalid Binder endpoint");
      if (binderHandle <= 0) throw new IllegalArgumentException("Binder handle must be positive");
    }
  }

  private ChildServiceEndpointManifest() {}

  /** Publish a complete descriptor by atomic rename; readers never observe a partial record. */
  public static Path publish(Path directory, Descriptor descriptor) throws IOException {
    if (directory == null) throw new IllegalArgumentException("endpoint directory is required");
    if (descriptor == null) throw new IllegalArgumentException("endpoint descriptor is required");
    Path root = directory.toAbsolutePath().normalize();
    Files.createDirectories(root);
    try (FileChannel channel = FileChannel.open(lockFile(root, descriptor.packageName(), descriptor.processName()),
             StandardOpenOption.CREATE, StandardOpenOption.WRITE);
         FileLock ignored = channel.lock()) {
      Path target = manifestFile(root, descriptor.packageName(), descriptor.processName());
      Path temporary = Files.createTempFile(root, ".service-endpoint-", ".tmp");
      Properties properties = new Properties();
      properties.setProperty("version", "2");
      properties.setProperty("package", descriptor.packageName());
      properties.setProperty("process", descriptor.processName());
      properties.setProperty("pid", Long.toString(descriptor.pid()));
      properties.setProperty("generation", Long.toString(descriptor.generation()));
      properties.setProperty("binderEndpoint", descriptor.binderEndpoint());
      properties.setProperty("binderHandle", Integer.toString(descriptor.binderHandle()));
      boolean moved = false;
      try {
        try (OutputStream output = Files.newOutputStream(temporary)) {
          properties.store(output, "APKSIM child Service endpoint; generation-bound");
        }
        try {
          Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException unsupported) {
          Files.move(temporary, target, StandardCopyOption.REPLACE_EXISTING);
        }
        moved = true;
        return target;
      } finally {
        if (!moved) Files.deleteIfExists(temporary);
      }
    }
  }

  /** Read only if every identity field matches the currently expected child generation. */
  public static Descriptor read(
      Path directory, String expectedPackage, String expectedProcess, long expectedPid, long expectedGeneration)
      throws IOException {
    if (directory == null) throw new IllegalArgumentException("endpoint directory is required");
    requirePackage(expectedPackage);
    requireProcess(expectedProcess);
    if (expectedPid <= 0 || expectedGeneration <= 0) {
      throw new IllegalArgumentException("expected pid and generation must be positive");
    }
    Path file = manifestFile(directory.toAbsolutePath().normalize(), expectedPackage, expectedProcess);
    if (!Files.isRegularFile(file)) throw new IOException("child Service endpoint manifest is missing");
    Properties properties = new Properties();
    try (InputStream input = Files.newInputStream(file)) {
      properties.load(input);
    }
    if (!"2".equals(properties.getProperty("version"))) {
      throw new IOException("unsupported child Service endpoint manifest version");
    }
    try {
      Descriptor descriptor = new Descriptor(
          properties.getProperty("package"),
          properties.getProperty("process"),
          Long.parseLong(properties.getProperty("pid", "")),
          Long.parseLong(properties.getProperty("generation", "")),
          properties.getProperty("binderEndpoint"),
          Integer.parseInt(properties.getProperty("binderHandle", "")));
      if (!expectedPackage.equals(descriptor.packageName())
          || !expectedProcess.equals(descriptor.processName())
          || expectedPid != descriptor.pid()
          || expectedGeneration != descriptor.generation()) {
        throw new IOException("stale or mismatched child Service endpoint generation");
      }
      return descriptor;
    } catch (IllegalArgumentException malformed) {
      throw new IOException("invalid child Service endpoint manifest", malformed);
    }
  }

  /** Remove a manifest only when it still belongs to the caller's generation. */
  public static boolean deleteIfOwned(
      Path directory, String expectedPackage, String expectedProcess, long expectedPid, long expectedGeneration)
      throws IOException {
    Path root = directory.toAbsolutePath().normalize();
    try (FileChannel channel = FileChannel.open(lockFile(root, expectedPackage, expectedProcess),
             StandardOpenOption.CREATE, StandardOpenOption.WRITE);
         FileLock ignored = channel.lock()) {
      // Publication and deletion share this lock, so a replacement generation cannot be
      // installed between the ownership check and unlink.
      read(root, expectedPackage, expectedProcess, expectedPid, expectedGeneration);
      return Files.deleteIfExists(manifestFile(root, expectedPackage, expectedProcess));
    }
  }


  /** Each declared process needs its own rendezvous file and lock in the shared app data slot. */
  private static Path manifestFile(Path root, String packageName, String processName) {
    return root.resolve("service-endpoint-" + processKey(packageName, processName) + ".properties");
  }

  private static Path lockFile(Path root, String packageName, String processName) {
    return root.resolve(".service-endpoint-" + processKey(packageName, processName) + ".lock");
  }

  private static String processKey(String packageName, String processName) {
    try {
      byte[] identity = (packageName + "\n" + processName).getBytes(java.nio.charset.StandardCharsets.UTF_8);
      byte[] digest = java.security.MessageDigest.getInstance("SHA-256").digest(identity);
      return java.util.HexFormat.of().formatHex(digest, 0, 12);
    } catch (java.security.NoSuchAlgorithmException impossible) {
      throw new AssertionError("SHA-256 is required by the Java runtime", impossible);
    }
  }

  private static void requirePackage(String value) {
    if (value == null || !value.matches("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")) {
      throw new IllegalArgumentException("invalid package name");
    }
  }

  private static void requireProcess(String value) {
    if (value == null || !value.matches("[A-Za-z][A-Za-z0-9_.:-]{0,254}")) {
      throw new IllegalArgumentException("invalid process name");
    }
  }

  private static boolean validEndpoint(String value) {
    if (value == null) return false;
    int colon = value.indexOf(':');
    if (colon <= 0 || colon != value.lastIndexOf(':') || colon == value.length() - 1) return false;
    try {
      int port = Integer.parseInt(value.substring(0, colon));
      String key = value.substring(colon + 1);
      return port > 0 && port <= 65535 && key.matches("[0-9a-fA-F]{1,16}");
    } catch (NumberFormatException invalid) {
      return false;
    }
  }
}
