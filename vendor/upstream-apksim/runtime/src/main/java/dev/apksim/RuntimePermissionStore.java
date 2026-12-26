package dev.apksim;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashSet;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;

/** Persists dangerous runtime grants with the installed app's device slot, not its process. */
final class RuntimePermissionStore {
  private static final String FILE_NAME = "runtime-permissions.properties";
  private static final String FORMAT_VERSION = "1";
  private static final long MAX_STATE_BYTES = 64 * 1024;
  private static final int MAX_GRANTS = 1024;

  private RuntimePermissionStore() {}

  /** Loads only grants still declared and classified as runtime-grantable by the current APK. */
  static Set<String> load(Path directory, String packageName, Set<String> eligible) throws IOException {
    if (directory == null) return Set.of();
    Path file = directory.resolve(FILE_NAME);
    if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
        || Files.size(file) > MAX_STATE_BYTES) return Set.of();

    Properties properties = new Properties();
    try (InputStream input = Files.newInputStream(file)) {
      properties.load(input);
    } catch (IllegalArgumentException malformed) {
      // A corrupt escape sequence must not prevent the app from starting; fail closed.
      return Set.of();
    }
    if (!FORMAT_VERSION.equals(properties.getProperty("version"))) return Set.of();
    if (!packageName.equals(properties.getProperty("package"))) return Set.of();

    Set<String> restored = new LinkedHashSet<>();
    String stored = properties.getProperty("granted", "");
    if (stored.length() > MAX_STATE_BYTES) return Set.of();
    for (String permission : stored.split(",")) {
      String candidate = permission.trim();
      if (!candidate.isEmpty() && eligible.contains(candidate)) {
        restored.add(candidate);
        if (restored.size() > MAX_GRANTS) return Set.of();
      }
    }
    return Set.copyOf(restored);
  }

  /** Atomically replaces the slot's grant set. A null directory means a clean, isolated test environment. */
  static void save(Path directory, String packageName, Set<String> granted) throws IOException {
    if (directory == null) return;
    if (Files.isSymbolicLink(directory)) throw new IOException("runtime permission directory must not be a symbolic link");
    if (packageName == null || packageName.isBlank() || granted.size() > MAX_GRANTS) {
      throw new IllegalArgumentException("invalid runtime permission state");
    }
    for (String permission : granted) {
      if (permission == null || !permission.matches("[A-Za-z0-9_.]{1,512}")) {
        throw new IllegalArgumentException("invalid runtime permission name");
      }
    }
    Files.createDirectories(directory);
    Path file = directory.resolve(FILE_NAME);
    if (Files.isSymbolicLink(file)) throw new IOException("runtime permission state must not be a symbolic link");

    Properties properties = new Properties();
    properties.setProperty("version", FORMAT_VERSION);
    properties.setProperty("package", packageName);
    properties.setProperty("granted", String.join(",", new TreeSet<>(granted)));
    Path temporary = Files.createTempFile(directory, ".runtime-permissions-", ".tmp");
    try {
      try (OutputStream output = Files.newOutputStream(temporary)) {
        properties.store(output, "APKSIM runtime permission grants");
      }
      try {
        Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      } catch (java.nio.file.AtomicMoveNotSupportedException e) {
        Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
      }
    } finally {
      Files.deleteIfExists(temporary);
    }
  }
}
