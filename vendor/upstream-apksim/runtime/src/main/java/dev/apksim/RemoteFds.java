package dev.apksim;

import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowParcelFileDescriptor;

/**
 * ParcelFileDescriptors across apps (docs/multi-app.md phase 4): what the binder driver does when a Parcel with a file
 * descriptor goes to another process, which gets a descriptor of its own for the same open file.
 *
 * <p>Robolectric's ParcelFileDescriptor writes a number into the Parcel that only its own process can turn back into a
 * file (its "files in transit"), and that number cannot be told apart from any other int. So a running instance's
 * ParcelFileDescriptor (the shadow below, which SimRunner adds outside test runs) marks the Parcel item it writes with
 * where the file is: its path, the mode it was opened in and its offset. When {@link RemoteBinders} sends a marked
 * item, the other app opens the file again by that path at that offset and puts it in its own files in transit under
 * a number of its own, so Robolectric's ParcelFileDescriptor.CREATOR there reads a working descriptor. Inside one app
 * nothing changes: the item keeps its number.
 *
 * <p>Reopening by path rather than handing over the descriptor itself (SCM_RIGHTS) works because every app's sandbox may
 * read the others' files (the launcher's sandbox limits writes to the state folder, which holds every app's data), and
 * because Robolectric's pipes are files too. What differs from a device: the two apps' offsets move apart after the
 * hand-over, and a file deleted while open (a temporary file unlinked at once) cannot be reopened, so it is refused.
 * A ParcelFileDescriptor made from a bare FileDescriptor (fromFd, adoptFd, dup(FileDescriptor)) has no file Robolectric can read in the
 * other app either, and crosses as its number, as before. A bare Parcel.writeFileDescriptor is not carried.
 */
final class RemoteFds {
  /** Where a marked item's file is, and whether the writer closed its own descriptor (PARCELABLE_WRITE_RETURN_VALUE). */
  record Ref(String path, String mode, long position, boolean returned) {}

  /** A file that cannot cross (deleted while open, closed): refused when it would go to another app, not before. */
  private static final Ref UNREADABLE = new Ref(null, null, 0, false);

  /** Marked Parcel items (ShadowParcel's FakeEncodedItem, which compares by identity) and their files. */
  private static final Map<Object, Ref> marked = Collections.synchronizedMap(new WeakHashMap<>());
  /** The files this app opened for another app's descriptors, by path: their descriptors may be handed on again. */
  private static final Map<RandomAccessFile, Ref> opened = Collections.synchronizedMap(new WeakHashMap<>());
  /**
   * The numbers of descriptors sent to another app as arguments: the other app opened its own, so when the sender
   * closes its descriptor, the file is closed rather than kept in transit for a reader here that will never come.
   */
  private static final java.util.Set<Integer> sentAway = java.util.concurrent.ConcurrentHashMap.newKeySet();

  private static Field file, origFile, origMode, lazyFileId, transit, nextFileId, fdNumber, pledged, closed, listener, handler;

  private RemoteFds() {}

  private static synchronized void reflect() throws ReflectiveOperationException {
    if (fdNumber != null) return;
    Class<?> s = ShadowParcelFileDescriptor.class;
    file = field(s, "file");
    origFile = field(s, "origFile");
    origMode = field(s, "origMode");
    lazyFileId = field(s, "lazyFileId");
    transit = field(s, "filesInTransitById");
    nextFileId = field(s, "NEXT_FILE_ID");
    pledged = field(s, "fileIdPledgedOnClose");
    closed = field(s, "closed");
    listener = field(s, "onCloseListener");
    handler = field(s, "handler");
    fdNumber = field(FileDescriptor.class, "fd");
  }

  private static Field field(Class<?> c, String name) throws NoSuchFieldException {
    Field f = c.getDeclaredField(name);
    f.setAccessible(true);
    return f;
  }

  @SuppressWarnings("unchecked")
  private static Map<Integer, RandomAccessFile> transit() throws ReflectiveOperationException {
    reflect();
    return (Map<Integer, RandomAccessFile>) transit.get(null);
  }

  /** Running instances only (SimRunner adds it outside test runs): marks the item writeToParcel writes. */
  @Implements(ParcelFileDescriptor.class)
  public static class ShadowSharedParcelFileDescriptor extends LocalSockets.ShadowSimParcelFileDescriptor {
    @Implementation
    @Override
    protected void writeToParcel(Parcel out, int flags) {
      int at = out.dataPosition();
      Ref ref;
      try {
        ref = describe(this, (flags & android.os.Parcelable.PARCELABLE_WRITE_RETURN_VALUE) != 0);
      } catch (Throwable e) {
        ref = UNREADABLE;  // fine in this app; refused if it goes to another
      }
      super.writeToParcel(out, flags);
      if (ref != null) RemoteBinders.mark(out, at, ref);
    }

    @Implementation
    @Override
    protected void close() throws IOException {
      RandomAccessFile current = null;
      Ref remote = null;
      boolean handedToAnotherApp = false;
      try {
        reflect();
        current = (RandomAccessFile) file.get(this);
        if (current != null) remote = opened.remove(current);
        int id = pledged.getInt(this);
        // A descriptor transferred in a Parcel is closed by its sender after the
        // receiver has (or will) open its own descriptor. The receiver owns cleanup.
        if (id != 0 && sentAway.remove(id)) {
          handedToAnotherApp = true;
          pledged.setInt(this, 0);
        }
      } catch (ReflectiveOperationException ignored) {
        // Kept in transit, as Robolectric does.
      }
      super.close();
      System.err.println("[apksim-pfd] close current=" + (current == null ? "null" : current) + " remote=" + (remote == null ? "null" : remote.path()) + " handed=" + handedToAnotherApp);
      if (!handedToAnotherApp) cleanupSnapshot(remote);
    }
  }

  private static Ref describe(ShadowParcelFileDescriptor s, boolean returned) throws ReflectiveOperationException, IOException {
    reflect();
    RandomAccessFile f = (RandomAccessFile) file.get(s);
    if (f == null) {
      int lazy = lazyFileId.getInt(s);
      if (lazy != 0) f = transit().get(lazy);  // read from a Parcel and not opened yet: its file waits in transit
    }
    if (f == null) return null;  // made from a bare FileDescriptor (fromFd, adoptFd): stays a plain number, as before
    File orig = (File) origFile.get(s);
    Ref from = opened.get(f);
    if (orig == null && from != null) {
      String path = pathForHandoff(f, from.path(), from.mode(), returned);
      return new Ref(path, from.mode(), f.getFilePointer(), returned);
    }
    String path = orig != null ? orig.getAbsolutePath() : pathOf(f.getFD());
    String mode;
    if (orig != null) {
      int m = origMode.getInt(s);
      mode = (m & ParcelFileDescriptor.MODE_CREATE) == 0
          && (m & ParcelFileDescriptor.MODE_READ_WRITE) == ParcelFileDescriptor.MODE_READ_ONLY ? "r" : "rw";
    } else {
      mode = Files.isWritable(Path.of(path)) ? "rw" : "r";
    }
    // A read-only return can use an immutable snapshot. Writable returns must keep
    // the original path: a copy would silently discard writes made by the receiver.
    // Snapshot from the already-open descriptor, not by reopening its sandbox path.
    // APKSIM's virtual filesystem may expose a valid open file while Files.copy(path)
    // cannot resolve that virtualized pathname from the host NIO provider.
    path = pathForHandoff(f, path, mode, returned);
    return new Ref(path, mode, f.getFilePointer(), returned);
  }

  /**
   * Give every handoff of an already-managed return snapshot its own lifetime. An argument transfer
   * can close the sender before the receiver opens the path just as a return-value transfer can.
   */
  private static String pathForHandoff(RandomAccessFile input, String path, String mode, boolean returned) throws IOException {
    // Separate app containers cannot reopen an app-private path from the other container.
    // Snapshot read-only arguments into the shared mount as well as return-value descriptors.
    if ("r".equals(mode) && sharedRootConfigured()) {
      return isReturnSnapshot(path) ? path : snapshotForReturn(input).toString();
    }
    return pathForHandoff(path, mode, returned);
  }

  private static boolean sharedRootConfigured() {
    String root = System.getProperty("apksim.sharedRoot");
    if (root == null || root.isBlank()) root = System.getenv("APKSIM_SHARED_ROOT");
    return root != null && !root.isBlank();
  }

  private static String pathForHandoff(String path, String mode, boolean returned) throws IOException {
    if (isReturnSnapshot(path) || (returned && "r".equals(mode))) {
      return snapshotForReturn(path).toString();
    }
    return path;
  }

  /**
   * A return-value PFD is closed by its writer after parceling. Keep its snapshot outside either app's
   * per-process scratch directory: a short-lived provider/service JVM may exit and sweep scratch before
   * the receiving app has opened the descriptor.
   */
  private static Path sharedSnapshotDirectory() {
    // Separate APKSIM containers cannot see each other's /opt/apksim/work tree. Operators may
    // mount one shared directory into every app container and point APKSIM_SHARED_ROOT at it.
    // The system property takes precedence for embedded/test deployments.
    String configuredSharedRoot = System.getProperty("apksim.sharedRoot");
    if (configuredSharedRoot == null || configuredSharedRoot.isBlank()) {
      configuredSharedRoot = System.getenv("APKSIM_SHARED_ROOT");
    }
    if (configuredSharedRoot != null && !configuredSharedRoot.isBlank()) {
      Path root = Path.of(configuredSharedRoot).toAbsolutePath().normalize();
      if (root.getParent() == null || root.equals(root.getRoot())) {
        throw new IllegalStateException("APKSIM shared root must be a dedicated directory, not a filesystem root");
      }
      return root.resolve("remote-pfd").normalize();
    }
    String cacheRoot = System.getProperty("apksim.cacheRoot");
    Path workRoot;
    if (cacheRoot != null && !cacheRoot.isBlank()) {
      // cacheRoot normally is work/cache. Keep shared PFDs beside the configured cache
      // root, outside APK-entry eviction and outside any app/process scratch subtree.
      // This also supports deployments that override the cache directory's name.
      Path cache = Path.of(cacheRoot).toAbsolutePath().normalize();
      workRoot = cache.getParent();
      if (workRoot == null) {
        throw new IllegalStateException("cannot locate shared work directory from APKSIM cache root");
      }
    } else {
      // java.io.tmpdir is work/tmp/PID. Do not put a shared return snapshot under that
      // process-scoped directory: the next launch sweeps it when the sender exits.
      Path scratch = Storage.scratch().toAbsolutePath().normalize();
      Path tmpRoot = scratch.getParent();
      workRoot = tmpRoot == null ? null : tmpRoot.getParent();
      if (workRoot == null || tmpRoot.getFileName() == null
          || !"tmp".equals(tmpRoot.getFileName().toString())) {
        throw new IllegalStateException("cannot locate shared work directory for returned ParcelFileDescriptor");
      }
    }
    return workRoot.resolve("remote-pfd").normalize();
  }

  private static Path snapshotForReturn(String source) throws IOException {
    try (RandomAccessFile input = new RandomAccessFile(source, "r")) {
      return snapshotForReturn(input);
    }
  }

  /**
   * Snapshot an already-open descriptor. Use its file channel rather than a path-based
   * Files.copy: sandbox-backed descriptors can be readable even when their virtual path
   * is not resolvable by the host NIO provider. Preserve the caller's current offset.
   */
  private static Path snapshotForReturn(RandomAccessFile input) throws IOException {
    Path directory = sharedSnapshotDirectory();
    Files.createDirectories(directory);
    Path snapshot = Files.createTempFile(directory, "apksim-remote-pfd-", ".bin");
    long position = input.getFilePointer();
    try (java.io.OutputStream output = Files.newOutputStream(snapshot)) {
      input.seek(0);
      byte[] buffer = new byte[32 * 1024];
      int count;
      while ((count = input.read(buffer)) != -1) {
        output.write(buffer, 0, count);
      }
      output.flush();
      return snapshot;
    } catch (IOException e) {
      Files.deleteIfExists(snapshot);
      throw e;
    } finally {
      input.seek(position);
    }
  }

  /** Release a returned snapshot after the receiving descriptor has closed. */
  static void cleanupSnapshot(Ref remote) throws IOException {
    if (remote != null && isReturnSnapshot(remote.path())) { System.err.println("[apksim-pfd] cleanup " + remote.path()); Files.deleteIfExists(Path.of(remote.path())); }
  }

  private static boolean isReturnSnapshot(String path) {
    if (path == null) return false;
    Path file = Path.of(path).toAbsolutePath().normalize();
    return file.getParent() != null && file.getParent().equals(sharedSnapshotDirectory())
        && file.getFileName().toString().startsWith("apksim-remote-pfd-");
  }

  // ---------------------------------------------------------------- Robolectric's private state, for LocalSockets' shadow

  static boolean closed(ShadowParcelFileDescriptor s) {
    try {
      reflect();
      return closed.getBoolean(s);
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }

  /** Whether Robolectric opened the file: it has none for a ParcelFileDescriptor made from a descriptor or its number. */
  static boolean hasFile(ShadowParcelFileDescriptor s) {
    try {
      reflect();
      return file.get(s) != null;
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }

  /** A duplicate of one that has a file, which can go into a Parcel and to another app as [s] can. */
  static ParcelFileDescriptor dup(ShadowParcelFileDescriptor s) throws IOException {
    try {
      reflect();
      RandomAccessFile f = (RandomAccessFile) file.get(s);
      RandomAccessFile copy = Descriptors.dupAsFile(f.getFD());
      ParcelFileDescriptor out = new ParcelFileDescriptor(new FileDescriptor());  // as Robolectric's open makes one
      ShadowParcelFileDescriptor o = org.robolectric.shadow.api.Shadow.extract(out);
      file.set(o, copy);
      origFile.set(o, origFile.get(s));
      origMode.setInt(o, origMode.getInt(s));
      Ref from = opened.get(f);
      if (from != null) {
        // A duplicated descriptor has an independent lifetime. If the source is a return-value
        // snapshot, give the duplicate its own path so closing either descriptor cannot unlink
        // the file while the other one is still being transferred.
        String path = isReturnSnapshot(from.path())
            ? snapshotForReturn(from.path()).toString() : from.path();
        opened.put(copy, new Ref(path, from.mode(), copy.getFilePointer(), false));
      }
      return out;
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }

  /** Whether a Parcel holds this one's file, which moves to its reader when this one is closed. */
  static boolean inParcel(ShadowParcelFileDescriptor s) {
    try {
      reflect();
      return pledged.getInt(s) != 0 && file.get(s) != null;
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }

  /** Has the close tell [l] on [h]'s thread. */
  static void tell(ShadowParcelFileDescriptor s, android.os.Handler h, ParcelFileDescriptor.OnCloseListener l) {
    try {
      reflect();
      handler.set(s, h);
      listener.set(s, l);
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }

  /** What the close listener is told at the close, which Robolectric makes null (no error). */
  static void closesWith(ShadowParcelFileDescriptor s, IOException error) {
    try {
      reflect();
      ParcelFileDescriptor.OnCloseListener l = (ParcelFileDescriptor.OnCloseListener) listener.get(s);
      if (l != null) listener.set(s, (ParcelFileDescriptor.OnCloseListener) none -> l.onClose(error));
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }

  /** The item's file, if it is a marked one. */
  static Ref marked(Object item) {
    return marked.get(item);
  }

  static void mark(Object item, Ref ref) {
    marked.put(item, ref);
  }

  /**
   * After a marked item went to another app. An argument's descriptor is closed for real when its sender closes it
   * (sentAway). A descriptor its writer closed as a return value (an AIDL method's
   * returned ParcelFileDescriptor) was waiting in transit for a reader here that will never come, so it is closed, as
   * a device's binder driver closes the sender's descriptor once the other process has its own.
   */
  static void sent(Ref ref, Object value) {
    if (!(value instanceof Integer id)) return;
    if (!ref.returned()) {
      sentAway.add(id);
      return;
    }
    try {
      RandomAccessFile f = transit().remove(id);
      Ref local = f == null ? null : opened.get(f);
      // A writable return may refer to a snapshot already owned by this process.
      // If the wire path is that same file, keep it until the receiving descriptor closes.
      System.err.println("[apksim-pfd] sent id=" + id + " returned=" + ref.returned() + " path=" + ref.path() + " local=" + (local == null ? "null" : local.path()) + " transit=" + (f != null));
      if (local != null && java.util.Objects.equals(local.path(), ref.path())) sentAway.add(id);
      if (f != null) f.close();
    } catch (ReflectiveOperationException | IOException ignored) {
      // Left open: it goes with the app.
    }
  }

  /** In the receiving app: opens a file another app passed and returns the number Robolectric's CREATOR reads here. */
  static int open(String path, String mode, long position) throws IOException {
    if (!Files.exists(Path.of(path))) { System.err.println("[apksim-pfd] open-missing " + path); throw new IOException("the file another app passed is gone: " + path); }
    System.err.println("[apksim-pfd] open " + path);
    RandomAccessFile f = new RandomAccessFile(path, mode);
    try {
      f.seek(position);
      reflect();
      int id = ((AtomicInteger) nextFileId.get(null)).incrementAndGet();
      opened.put(f, new Ref(path, mode, 0, false));
      transit().put(id, f);
      return id;
    } catch (ReflectiveOperationException | IOException | RuntimeException e) {
      f.close();
      throw e instanceof IOException io ? io : new IOException(e);
    }
  }

  // ---------------------------------------------------------------- a descriptor's path

  private static MethodHandle fcntl;

  /** The path of the file an open descriptor reads: /proc on Linux, fcntl(F_GETPATH) on macOS. */
  static String pathOf(FileDescriptor fd) throws IOException, ReflectiveOperationException {
    reflect();
    int n = fdNumber.getInt(fd);
    if (n < 0) throw new IOException("a closed descriptor");
    Path proc = Path.of("/proc/self/fd/" + n);
    if (Files.exists(Path.of("/proc/self/fd"))) {
      String p = Files.readSymbolicLink(proc).toString();
      if (p.endsWith(" (deleted)") || !p.startsWith("/")) throw new IOException("not a file another app can open: " + p);
      return p;
    }
    synchronized (RemoteFds.class) {
      if (fcntl == null) {
        Linker l = Linker.nativeLinker();
        fcntl = l.downcallHandle(l.defaultLookup().find("fcntl").orElseThrow(),
            FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.ADDRESS),
            Linker.Option.firstVariadicArg(2));
      }
    }
    try (Arena a = Arena.ofConfined()) {
      MemorySegment buf = a.allocate(1024);  // MAXPATHLEN
      int r = (int) fcntl.invokeExact(n, 50 /* F_GETPATH */, buf);
      if (r == -1) throw new IOException("fcntl(F_GETPATH) failed for descriptor " + n);
      return buf.getString(0);
    } catch (IOException e) {
      throw e;
    } catch (Throwable e) {
      throw new IOException(e);
    }
  }
}
