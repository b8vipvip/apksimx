package dev.apksim;

import android.app.Application;
import android.content.ClipData;
import android.content.ContentProvider;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.ContentProviderOperation;
import android.content.ContentProviderResult;
import android.content.Context;
import android.content.Intent;
import android.content.res.AssetFileDescriptor;
import android.content.pm.ProviderInfo;
import android.content.pm.PathPermission;
import android.database.AbstractCursor;
import android.database.ContentObserver;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.IBinder;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.PatternMatcher;
import android.os.Parcelable;
import android.os.RemoteException;
import java.io.FileNotFoundException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import org.robolectric.Shadows;
import org.robolectric.shadows.ShadowContentResolver;

/**
 * Content providers across apps under `apksim os` (docs/multi-app.md phase 4), and URI grants.
 *
 * <p>The client's side: for each provider another app declares, this app's ContentResolver holds a {@link Remote}
 * under its authorities (and its PackageManager the ProviderInfo, for an app this one can see), so query, insert,
 * update, delete, getType, call, bulkInsert, applyBatch and the file opens (openInputStream, openFileDescriptor,
 * openAssetFileDescriptor) reach that app. The first use asks the system for the provider's binder
 * (RemoteServices.acquire), which starts the app in the background if it is not running, and waits for it, as
 * acquireProvider waits on a device; the binder is kept until that app ends, and the next use starts it again. A
 * Cursor returns metadata first and fetches rows in bounded windows on demand; closing it releases the child-side
 * cursor handle. A file comes
 * back as a ParcelFileDescriptor of the same file (RemoteFds).
 *
 * <p>The provider's side: `system bind` for the made-up component RemoteServices.PROVIDER hands out a {@link Stub} for
 * the authority's provider, made (with its onCreate) on the main thread if it was not yet, and its calls run on binder
 * threads with the caller's identity (RemoteBinders), as on a device. Each call is checked as ContentProvider's
 * Transport checks it: an exported provider lets a caller through that holds its read or write permission; signature-level permissions additionally require a matching signer, while non-signature permission grant state is approximated from the caller manifest. Any provider lets a caller through that holds a URI grant for the URI; anything else
 * is a SecurityException in the caller. A provider that is neither exported nor grantUriPermissions is refused
 * outright, as acquireProvider refuses it.
 *
 * <p>URI grants: an intent with FLAG_GRANT_READ_URI_PERMISSION or FLAG_GRANT_WRITE_URI_PERMISSION that leaves this app
 * for another (an activity, an explicit broadcast) grants that app its data and ClipData URIs (EXTRA_STREAM moved into
 * the ClipData as startActivity does) that belong to this app's providers; so does Context.grantUriPermission, and
 * revokeUriPermission takes them back. The app that owns the provider keeps the grants. FLAG_GRANT_PREFIX_URI_PERMISSION
 * grants the URIs under one. A granted URI also reaches an app the receiver cannot see (package visibility), as a
 * grant makes the granter visible on a device. Remaining limits: grants handed on by an app that only holds a grant (grant ownership is tracked for the provider owner), persistable grants across restart, runtime dangerous-permission grant state, privileged/system-only grants, and signing-certificate rotation lineage. Signature-level permissions require matching current signer sets. Cross-app ContentObservers are forwarded through a reverse Binder callback; self-change identity is not preserved (the caller sees selfChange=false).
 */
final class RemoteProviders {
  private static final int QUERY = 1, INSERT = 2, UPDATE = 3, DELETE = 4, GET_TYPE = 5, CALL = 6, OPEN = 7, BULK_INSERT = 8, APPLY_BATCH = 9, OPEN_TYPED = 10, FETCH_CURSOR_PAGE = 11, CLOSE_CURSOR = 12;
  private static final int REGISTER_NOTIFY_CALLBACK = 13;
  private static final int REGISTER_QUERY_CANCELLATION = 14;
  private static final int CANCEL_QUERY = 15;
  private static final AtomicLong NEXT_QUERY_REQUEST_ID = new AtomicLong();
  private static final long QUERY_CANCELLATION_IDLE_NANOS = java.util.concurrent.TimeUnit.MINUTES.toNanos(5);
  private static final int NOTIFY_CHANGED = 1;
  private static final String OBSERVER_DESCRIPTOR = "dev.apksim.IRemoteProviderObserver";
  private static final int CURSOR_PAGE_ROWS = 32;
  private static final int CURSOR_PAGE_BYTES = 256 * 1024;
  private static final long CURSOR_IDLE_NANOS = java.util.concurrent.TimeUnit.MINUTES.toNanos(5);
  private static final String DESCRIPTOR = "dev.apksim.IRemoteProvider";
  /** How long a call waits for the provider's app to start and hand its provider over. */
  private static final long ACQUIRE_MS = 20_000;

  private RemoteProviders() {}

  /** Endpoint exported by a provider owned by another process of this same APK. */
  record LocalEndpoint(String endpoint, int handle) {}

  /**
   * Export a provider already installed in this APK process without involving the multi-app system broker.
   * The endpoint is returned to the parent process through LocalProviderEndpointStore.
   */
  static LocalEndpoint exportLocal(Application app, ProviderRouteRegistry.Route route) throws java.io.IOException {
    if (app == null || route == null) throw new IllegalArgumentException("application and provider route are required");
    if (!app.getPackageName().equals(route.packageName())) {
      throw new SecurityException("provider route belongs to another package: " + route.packageName());
    }
    ProviderInfo info = app.getPackageManager().resolveContentProvider(route.authority(), 0);
    if (info == null || !app.getPackageName().equals(info.packageName)
        || !route.className().equals(info.name)) {
      throw new IllegalStateException("provider is not installed in process " + System.getProperty("apksim.processName")
          + ": " + route.authority());
    }
    ContentProvider provider = ShadowContentResolver.getProvider(Uri.parse("content://" + route.authority()));
    if (provider == null || provider instanceof Remote) {
      throw new IllegalStateException("local ContentProvider instance is unavailable: " + route.authority());
    }
    Stub stub = stubs.computeIfAbsent(route.authority(), ignored -> new Stub(provider, info));
    return new LocalEndpoint(RemoteBinders.endpoint(), RemoteBinders.export(stub));
  }

  // ---------------------------------------------------------------- the client's side

  /** `system peer APK`: the providers of another app, reachable from this app's ContentResolver. */
  static void peer(Application app, SystemLink.Peer p, boolean visible) {
    var pm = Shadows.shadowOf(app.getPackageManager());
    for (SystemLink.PeerProvider decl : p.providers()) {
      Remote r = new Remote(p.pkg(), decl, visible);
      ProviderInfo info = new ProviderInfo();
      info.authority = String.join(";", decl.authorities());
      info.packageName = p.pkg();
      info.name = decl.className();
      info.exported = true;  // the provider's app checks each call; this one only forwards them
      info.enabled = true;
      info.applicationInfo = app.getApplicationInfo();
      r.attachInfo(app, info);
      for (String a : decl.authorities()) ShadowContentResolver.registerProviderInternal(a, r);
      if (visible && decl.exported()) {
        ProviderInfo shown = new ProviderInfo();
        shown.authority = info.authority;
        shown.packageName = p.pkg();
        shown.name = decl.className();
        shown.exported = true;
        shown.enabled = true;
        shown.grantUriPermissions = decl.grants();
        shown.readPermission = decl.readPermission();
        shown.writePermission = decl.writePermission();
        try {
          shown.applicationInfo = app.getPackageManager().getApplicationInfo(p.pkg(), 0);
          pm.addOrUpdateProvider(shown);
        } catch (Exception e) {
          // Not installed in this app's PackageManager: the resolver still reaches it.
        }
      }
    }
  }

  /**
   * Install resolver-side proxies for providers declared in a secondary process of this same APK.
   * The proxy is local to the parent process; its Binder target is acquired lazily from the child.
   */
  static void installLocalProcessProviders(Application app, ProviderRouteRegistry registry) {
    String mainProcess = registry.mainProcess();
    for (ProviderRouteRegistry.Route route : registry.routes().values()) {
      if (route.multiprocess() || route.processName().equals(mainProcess)) continue;
      Remote remote = new Remote(route);
      ProviderInfo info = new ProviderInfo();
      info.authority = route.authority();
      info.packageName = route.packageName();
      info.name = route.className();
      // This is an in-process resolver proxy, not the provider's security boundary. The remote Stub
      // enforces the real manifest exported/read/write/URI-grant policy in the provider process.
      info.exported = true;
      info.enabled = true;
      info.applicationInfo = app.getApplicationInfo();
      remote.attachInfo(app, info);
      ShadowContentResolver.registerProviderInternal(route.authority(), remote);
    }
  }

  /** URIs other apps granted this one (kept here only to reach an app this one cannot otherwise see). */
  private static final List<Grant> received = new CopyOnWriteArrayList<>();

  /** An intent another app sent here (an activity's, a broadcast): the URIs it grants. */
  static void received(Intent intent) {
    int mode = intent.getFlags() & (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
    if (mode == 0) return;
    boolean prefix = (intent.getFlags() & Intent.FLAG_GRANT_PREFIX_URI_PERMISSION) != 0;
    for (Uri u : uris(intent)) received.add(new Grant(null, u, mode, prefix));
  }

  /** Another app's provider, as this app's ContentResolver holds it. */
  static final class Remote extends ContentProvider {
    final String pkg;
    final SystemLink.PeerProvider decl;
    final boolean visible;
    final ProviderRouteRegistry.Route localRoute;
    private IBinder binder;
    private IBinder observerBinder;
    private IBinder observerUnsupportedBinder;
    private final IBinder notifyCallback = new Binder() {
      @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
        if (code == INTERFACE_TRANSACTION) { reply.writeString(OBSERVER_DESCRIPTOR); return true; }
        if (code != NOTIFY_CHANGED) return super.onTransact(code, data, reply, flags);
        data.enforceInterface(OBSERVER_DESCRIPTOR);
        Uri changed = Uri.parse(data.readString());
        int notifyFlags = data.readInt();
        getContext().getContentResolver().notifyChange(changed, null, notifyFlags);
        if (reply != null) reply.writeNoException();
        return true;
      }
    };

    Remote(String pkg, SystemLink.PeerProvider decl, boolean visible) {
      this.pkg = pkg;
      this.decl = decl;
      this.visible = visible;
      this.localRoute = null;
    }

    Remote(ProviderRouteRegistry.Route route) {
      this.pkg = route.packageName();
      this.decl = new SystemLink.PeerProvider(route.className(), List.of(route.authority()),
          route.exported(), route.grantUriPermissions(), route.readPermission(), route.writePermission());
      this.visible = true;
      this.localRoute = route;
    }

    @Override
    public boolean onCreate() {
      return true;
    }

    /**
     * Robolectric gives instrumented framework classes this accessor as a synthetic method, which javac does not see:
     * a subclass compiled here must declare it (as PickedFiles' provider does).
     */
    public Object $$robo$getData() {
      try {
        return ContentProvider.class.getDeclaredField("__robo_data__").get(this);
      } catch (ReflectiveOperationException e) {
        return null;
      }
    }

    /** Install one reverse notification channel for each live provider-process generation. */
    private void ensureObserverCallback(Uri uri, IBinder target) {
      if (target == null || observerBinder == target || observerUnsupportedBinder == target) return;
      Parcel data = request(uri);
      data.writeStrongBinder(notifyCallback);
      try {
        Parcel reply = callBound(uri, REGISTER_NOTIFY_CALLBACK, data, target);
        if (reply != null) {
          reply.recycle();
          observerBinder = target;
        }
      } catch (UnsupportedOperationException olderPeer) {
        // CRUD remains compatible with peers predating the optional notification callback transaction.
        observerUnsupportedBinder = target;
      }
    }

    /** The provider's binder, asked for on first use and again after its app ended; null if the app does not answer. */
    private IBinder binder(Uri uri) {
      if (localRoute != null) {
        synchronized (this) {
          // Revalidate the child process on every resolver acquisition. BinderProxy.isBinderAlive()
          // alone cannot detect an endpoint that died before its first post-crash transaction.
          binder = LocalProviderProcesses.acquire(localRoute);
          ensureObserverCallback(uri, binder);
          return binder;
        }
      }
      // As acquireProvider: an app this one cannot see has no providers for it, unless it granted one of their URIs
      // (a grant makes the granter visible), and one that is not exported is reached only by a holder of a grant of it.
      // Which URIs a grant covers is for the provider's app to check, call by call.
      boolean granted = grantedAny(received, null, decl.authorities());
      if (!visible && !granted) return null;
      if (!decl.exported() && !(decl.grants() && granted)) {
        throw new SecurityException("Permission Denial: opening provider " + decl.className() + " from " + getContext().getPackageName()
            + " that is not exported from " + pkg);
      }
      synchronized (this) {
        if (binder != null && binder.isBinderAlive()) { ensureObserverCallback(uri, binder); return binder; }
        String authority = decl.authorities().get(0);
        IBinder[] got = new IBinder[1];
        IBinder b = RemoteServices.acquire(pkg, authority, ACQUIRE_MS, () -> {
          synchronized (this) {
            if (binder == got[0]) binder = null;  // a late word about an older binding leaves a newer binder alone
          }
        });
        got[0] = b;
        if (b == null) System.err.println("[apksim] content provider " + authority + ": " + pkg + " did not hand it over");
        binder = b;
        ensureObserverCallback(uri, binder);
        return binder;
      }
    }

    /** One call: null when the provider is unknown here, or its app went during the call (as a device's resolver). */
    private Parcel call(Uri uri, int code, Parcel data) {
      IBinder b;
      try {
        b = binder(uri);
      } catch (RuntimeException failure) {
        data.recycle();
        throw failure;
      }
      if (b == null) {
        data.recycle();
        // A provider this app cannot see is unknown to it: query and getType answer null, the rest throw, as a device's
        // ContentResolver does for an authority it cannot resolve. (One whose app did not answer is as one that died.)
        if (!visible && !grantedAny(received, null, decl.authorities()) && code != QUERY && code != GET_TYPE && code != OPEN) {
          throw new IllegalArgumentException("Unknown URL " + uri);
        }
        return null;
      }
      return callBound(uri, code, data, b);
    }

    /** A Cursor stays bound to the provider process generation that created its handle. */
    private Parcel callBound(Uri uri, int code, Parcel data, IBinder target) {
      if (target == null) {
        data.recycle();
        return null;
      }
      Parcel reply = Parcel.obtain();
      try {
        if (!target.transact(code, data, reply, 0)) {
          throw new UnsupportedOperationException(
              "provider bridge does not support transaction " + code + " for " + uri);
        }
        reply.setDataPosition(0);
        reply.readException();
        return reply;
      } catch (RemoteException e) {
        reply.recycle();
        synchronized (this) {
          if (binder == target) { binder = null; observerBinder = null; observerUnsupportedBinder = null; }
        }
        if (localRoute != null) {
          throw new IllegalStateException("same-APK provider process failed during " + uri, e);
        }
        return null;
      } catch (RuntimeException e) {
        reply.recycle();
        throw e;
      } finally {
        data.recycle();
      }
    }

    private static Parcel request(Uri uri) {
      Parcel p = Parcel.obtain();
      p.writeInterfaceToken(DESCRIPTOR);
      p.writeString(uri.toString());
      return p;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, Bundle queryArgs, CancellationSignal cancellationSignal) {
      if (cancellationSignal != null) cancellationSignal.throwIfCanceled();
      IBinder target = binder(uri);
      if (target == null) return null;
      long requestId = cancellationSignal == null ? 0 : NEXT_QUERY_REQUEST_ID.incrementAndGet();
      boolean cancellationListenerInstalled = false;
      if (requestId != 0) {
        Parcel registration = request(uri);
        registration.writeLong(requestId);
        try {
          Parcel registered = callBound(uri, REGISTER_QUERY_CANCELLATION, registration, target);
          if (registered == null) throw new android.database.StaleDataException("provider disappeared while registering query cancellation");
          registered.recycle();
          final long registeredId = requestId;
          cancellationSignal.setOnCancelListener(() -> cancelQuery(uri, target, registeredId));
          cancellationListenerInstalled = true;
        } catch (UnsupportedOperationException olderPeer) {
          // A peer predating request-scoped cancellation can still serve an ordinary query.
          requestId = 0;
        }
      }
      Parcel data = request(uri);
      data.writeStringArray(projection);
      data.writeBundle(queryArgs);
      if (requestId != 0) data.writeLong(requestId);
      Parcel reply = null;
      try {
        reply = callBound(uri, QUERY, data, target);
        if (reply == null) return null;
        if (requestId != 0) {
          int result = reply.readInt();
          if (result == 1) throw new android.os.OperationCanceledException(reply.readString());
          if (result != 0) throw new android.database.StaleDataException("unknown remote query result: " + result);
        }
        return readCursor(uri, reply, target);
      } finally {
        if (reply != null) reply.recycle();
        if (cancellationListenerInstalled) cancellationSignal.setOnCancelListener(null);
      }
    }

    private void cancelQuery(Uri uri, IBinder target, long requestId) {
      Parcel data = request(uri);
      data.writeLong(requestId);
      try {
        target.transact(CANCEL_QUERY, data, null, IBinder.FLAG_ONEWAY);
      } catch (RemoteException ignored) {
        synchronized (this) {
          if (binder == target) { binder = null; observerBinder = null; }
        }
      } finally {
        data.recycle();
      }
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder,
        CancellationSignal cancellationSignal) {
      return query(uri, projection, ContentResolver.createSqlQueryBundle(selection, selectionArgs, sortOrder), cancellationSignal);
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
      return query(uri, projection, selection, selectionArgs, sortOrder, null);
    }

    /** A lazy client cursor. Only one bounded page is resident in this process at a time. */
    private final class RemoteCursor extends AbstractCursor {
      private final Remote owner;
      private final Uri uri;
      private final long token;
      private final IBinder remoteBinder;
      private final int count;
      private final String[] columns;
      private final Bundle extras;
      private MatrixCursor page;
      private int pageStart = -1;
      private int pageCount;

      RemoteCursor(Remote owner, Uri uri, long token, IBinder remoteBinder, int count, String[] columns, Bundle extras, List<Uri> notificationUris) {
        this.owner = owner;
        this.uri = uri;
        this.token = token;
        this.remoteBinder = remoteBinder;
        this.count = count;
        this.columns = columns == null ? new String[0] : columns.clone();
        this.extras = extras == null ? Bundle.EMPTY : extras;
        if (notificationUris != null && !notificationUris.isEmpty()) {
          setNotificationUris(owner.getContext().getContentResolver(), notificationUris);
        }
      }

      // Robolectric's instrumented AbstractCursor exposes this synthetic accessor to subclasses.
      public Object \u0024\u0024robo\u0024getData() {
        try {
          return AbstractCursor.class.getDeclaredField("__robo_data__").get(this);
        } catch (ReflectiveOperationException e) {
          return null;
        }
      }

      @Override public int getCount() { return count; }
      @Override public String[] getColumnNames() { return columns.clone(); }
      @Override public Bundle getExtras() { return extras; }

      @Override
      public boolean onMove(int oldPosition, int newPosition) {
        if (page == null || newPosition < pageStart || newPosition >= pageStart + pageCount) {
          fetchPage(newPosition);
        }
        return page != null && page.moveToPosition(newPosition - pageStart);
      }

      private void fetchPage(int position) {
        Parcel data = request(uri);
        data.writeLong(token);
        data.writeInt(position);
        data.writeInt(CURSOR_PAGE_ROWS);
        Parcel reply = owner.callBound(uri, FETCH_CURSOR_PAGE, data, remoteBinder);
        if (reply == null) throw new android.database.StaleDataException("remote provider returned no cursor page");
        try {
          int rows = reply.readInt();
          if (rows < 0 || rows > CURSOR_PAGE_ROWS) {
            throw new android.database.StaleDataException("invalid remote cursor page size: " + rows);
          }
          MatrixCursor next = new MatrixCursor(columns, rows);
          for (int r = 0; r < rows; r++) {
            Object[] values = new Object[columns.length];
            for (int c = 0; c < columns.length; c++) {
              values[c] = switch (reply.readInt()) {
                case Cursor.FIELD_TYPE_NULL -> null;
                case Cursor.FIELD_TYPE_INTEGER -> reply.readLong();
                case Cursor.FIELD_TYPE_FLOAT -> reply.readDouble();
                case Cursor.FIELD_TYPE_STRING -> reply.readString();
                case Cursor.FIELD_TYPE_BLOB -> reply.createByteArray();
                default -> throw new android.database.StaleDataException("invalid remote cursor field type");
              };
            }
            next.addRow(values);
          }
          if (rows == 0 && position < count) {
            next.close();
            throw new android.database.StaleDataException("remote cursor ended before its declared count");
          }
          if (page != null) page.close();
          page = next;
          pageStart = position;
          pageCount = rows;
        } finally {
          reply.recycle();
        }
      }

      private MatrixCursor currentPage() {
        if (page == null || page.getPosition() < 0 || page.getPosition() >= pageCount) {
          throw new android.database.StaleDataException("remote cursor is not positioned on a row");
        }
        return page;
      }

      @Override public String getString(int column) { return currentPage().getString(column); }
      @Override public short getShort(int column) { return currentPage().getShort(column); }
      @Override public int getInt(int column) { return currentPage().getInt(column); }
      @Override public long getLong(int column) { return currentPage().getLong(column); }
      @Override public float getFloat(int column) { return currentPage().getFloat(column); }
      @Override public double getDouble(int column) { return currentPage().getDouble(column); }
      @Override public byte[] getBlob(int column) { return currentPage().getBlob(column); }
      @Override public int getType(int column) { return currentPage().getType(column); }
      @Override public boolean isNull(int column) { return currentPage().isNull(column); }

      @Override
      public void close() {
        if (isClosed()) return;
        try {
          Parcel data = request(uri);
          data.writeLong(token);
          Parcel reply = owner.callBound(uri, CLOSE_CURSOR, data, remoteBinder);
          if (reply != null) reply.recycle();
        } catch (RuntimeException ignored) {
          // Closing a cursor after its provider process died must not restart that process or mask close().
        } finally {
          if (page != null) page.close();
          page = null;
          super.close();
        }
      }
    }

    private RemoteCursor readCursor(Uri uri, Parcel reply, IBinder remoteBinder) {
      long token = reply.readLong();
      int count = reply.readInt();
      String[] columns = reply.createStringArray();
      Bundle extras = reply.readBundle();
      ArrayList<String> notificationUriStrings = reply.createStringArrayList();
      List<Uri> notificationUris = new ArrayList<>();
      if (notificationUriStrings != null) {
        if (notificationUriStrings.size() > 64) {
          throw new android.database.StaleDataException("remote cursor has too many notification URIs");
        }
        for (String notificationUri : notificationUriStrings) {
          if (notificationUri == null) throw new android.database.StaleDataException("remote cursor has a null notification URI");
          notificationUris.add(Uri.parse(notificationUri));
        }
      }
      if (token == 0 || count < 0) return null;
      if (columns == null) throw new android.database.StaleDataException("remote cursor omitted its columns");
      return new RemoteCursor(this, uri, token, remoteBinder, count, columns, extras, notificationUris);
    }

    @Override
    public String getType(Uri uri) {
      Parcel reply = call(uri, GET_TYPE, request(uri));
      if (reply == null) return null;
      try {
        return reply.readString();
      } finally {
        reply.recycle();
      }
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
      Parcel data = request(uri);
      writeValues(data, values);
      Parcel reply = call(uri, INSERT, data);
      if (reply == null) return null;
      try {
        String u = reply.readString();
        return u == null ? null : Uri.parse(u);
      } finally {
        reply.recycle();
      }
    }

    @Override
    public int bulkInsert(Uri uri, ContentValues[] values) {
      Parcel data = request(uri);
      data.writeInt(values.length);
      for (ContentValues v : values) writeValues(data, v);
      Parcel reply = call(uri, BULK_INSERT, data);
      if (reply == null) return 0;
      try {
        return reply.readInt();
      } finally {
        reply.recycle();
      }
    }

    @Override
    public ContentProviderResult[] applyBatch(ArrayList<ContentProviderOperation> operations)
        throws android.content.OperationApplicationException {
      if (operations == null || operations.isEmpty()) return new ContentProviderResult[0];
      // Validate the entire batch before sending a potentially mutating operation.
      // A mixed-authority or malformed batch must not partially execute remotely.
      Uri first = null;
      for (ContentProviderOperation operation : operations) {
        if (operation == null) throw new IllegalArgumentException("ContentProviderOperation must not be null");
        Uri target = operation.getUri();
        if (target == null || !ContentResolver.SCHEME_CONTENT.equals(target.getScheme())
            || target.getAuthority() == null) {
          throw new IllegalArgumentException("ContentProviderOperation must have a content URI");
        }
        if (!decl.authorities().contains(target.getAuthority())) {
          throw new IllegalArgumentException("applyBatch authority does not belong to the routed provider");
        }
        if (first == null) first = target;
        else if (!first.getAuthority().equals(target.getAuthority())) {
          throw new IllegalArgumentException("applyBatch operations must target one provider authority");
        }
      }
      Parcel data = request(first);
      data.writeTypedList(operations);
      Parcel reply = call(first, APPLY_BATCH, data);
      if (reply == null) throw new IllegalStateException("provider process did not return an applyBatch result");
      try {
        return reply.createTypedArray(ContentProviderResult.CREATOR);
      } finally {
        reply.recycle();
      }
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
      Parcel data = request(uri);
      writeValues(data, values);
      data.writeString(selection);
      data.writeStringArray(selectionArgs);
      Parcel reply = call(uri, UPDATE, data);
      if (reply == null) return -1;
      try {
        return reply.readInt();
      } finally {
        reply.recycle();
      }
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
      Parcel data = request(uri);
      data.writeString(selection);
      data.writeStringArray(selectionArgs);
      Parcel reply = call(uri, DELETE, data);
      if (reply == null) return -1;
      try {
        return reply.readInt();
      } finally {
        reply.recycle();
      }
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
      return call(decl.authorities().get(0), method, arg, extras);
    }

    @Override
    public Bundle call(String authority, String method, String arg, Bundle extras) {
      if (authority == null || !decl.authorities().contains(authority)) {
        throw new IllegalArgumentException("ContentProvider.call authority is not routed to this provider");
      }
      Uri uri = Uri.parse("content://" + authority);
      Parcel data = request(uri);
      data.writeString(method);
      data.writeString(arg);
      data.writeBundle(extras);
      Parcel reply = call(uri, CALL, data);
      if (reply == null) return null;
      try {
        return reply.readBundle(getContext().getClassLoader());
      } finally {
        reply.recycle();
      }
    }

    @Override
    public AssetFileDescriptor openAssetFile(Uri uri, String mode) throws FileNotFoundException {
      Parcel data = request(uri);
      data.writeString(mode);
      Parcel reply = call(uri, OPEN, data);
      if (reply == null) throw new FileNotFoundException("No content provider: " + uri);
      try {
        if (reply.readInt() == 0) throw new FileNotFoundException(reply.readString());
        ParcelFileDescriptor pfd = ParcelFileDescriptor.CREATOR.createFromParcel(reply);
        long start = reply.readLong(), length = reply.readLong();
        return new AssetFileDescriptor(pfd, start, length);
      } finally {
        reply.recycle();
      }
    }

    @Override
    public AssetFileDescriptor openTypedAssetFile(Uri uri, String mimeTypeFilter, Bundle opts)
        throws FileNotFoundException {
      if (mimeTypeFilter == null || mimeTypeFilter.isBlank()) {
        throw new IllegalArgumentException("MIME type filter is required for typed asset opens");
      }
      Parcel data = request(uri);
      data.writeString(mimeTypeFilter);
      data.writeBundle(opts);
      Parcel reply = call(uri, OPEN_TYPED, data);
      if (reply == null) throw new FileNotFoundException("No content provider: " + uri);
      try {
        if (reply.readInt() == 0) throw new FileNotFoundException(reply.readString());
        ParcelFileDescriptor pfd = ParcelFileDescriptor.CREATOR.createFromParcel(reply);
        long start = reply.readLong(), length = reply.readLong();
        return new AssetFileDescriptor(pfd, start, length);
      } finally {
        reply.recycle();
      }
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
      return openAssetFile(uri, mode).getParcelFileDescriptor();
    }
  }

  // ---------------------------------------------------------------- the provider's side

  /** Stubs handed out, by authority: one per provider, whoever asks. */
  private static final Map<String, Stub> stubs = new ConcurrentHashMap<>();

  /** `system bind TOKEN INTENT` for RemoteServices.PROVIDER: this app's provider for AUTHORITY, for another app. */
  static String serve(Application app, int token, String authority) {
    String refused = null;
    ProviderInfo info = null;
    if (authority == null) refused = "no authority";
    else {
      info = app.getPackageManager().resolveContentProvider(authority, 0);
      if (info == null || !app.getPackageName().equals(info.packageName)) refused = "no provider " + authority + " in " + app.getPackageName();
      else if (!info.exported && !info.grantUriPermissions) refused = info.name + " is not exported";
    }
    if (refused == null) {
      ContentProvider cp = ShadowContentResolver.getProvider(Uri.parse("content://" + authority));
      if (cp == null || cp instanceof Remote) refused = "no provider " + authority;
      else {
        ProviderInfo pi = info;
        Stub stub = stubs.computeIfAbsent(authority, a -> new Stub(cp, pi));
        try {
          SystemLink.send("bound " + token + " " + RemoteBinders.endpoint() + " " + RemoteBinders.export(stub));
          return "ok";
        } catch (java.io.IOException e) {
          refused = e.toString();
        }
      }
    }
    SystemLink.send("unbound " + token);
    return "error: " + refused;
  }

  /** A provider of this app, as other apps call it (ContentProvider.Transport). */
  static final class Stub extends Binder {
    final ContentProvider provider;
    final ProviderInfo info;
    private final Map<Long, CursorState> cursors = new ConcurrentHashMap<>();
    private final AtomicLong nextCursorId = new AtomicLong();
    private final Map<Long, QueryCancellation> activeQueries = new ConcurrentHashMap<>();
    private final List<ContentObserver> notificationObservers = new CopyOnWriteArrayList<>();
    /** Each caller process owns its own reverse callback; one client must not replace another. */
    private final Map<IBinder, IBinder.DeathRecipient> notificationCallbacks = new ConcurrentHashMap<>();

    Stub(ContentProvider provider, ProviderInfo info) {
      this.provider = provider;
      this.info = info;
      attachInterface(null, DESCRIPTOR);
    }

    private static final class QueryCancellation {
      final CancellationSignal signal = new CancellationSignal();
      final long createdNanos = System.nanoTime();
    }

    private void expireQueries() {
      long now = System.nanoTime();
      for (Map.Entry<Long, QueryCancellation> entry : activeQueries.entrySet()) {
        QueryCancellation state = entry.getValue();
        if (now - state.createdNanos > QUERY_CANCELLATION_IDLE_NANOS
            && activeQueries.remove(entry.getKey(), state)) {
          state.signal.cancel();
        }
      }
    }

    private synchronized void installNotificationCallback(IBinder callback) {
      if (callback == null) throw new IllegalArgumentException("notification callback is required");
      IBinder.DeathRecipient existing = notificationCallbacks.get(callback);
      if (existing != null && callback.isBinderAlive()) return;
      IBinder.DeathRecipient death = () -> removeNotificationCallback(callback);
      try { callback.linkToDeath(death, 0); }
      catch (RemoteException dead) { throw new IllegalStateException("notification callback is already dead", dead); }
      notificationCallbacks.put(callback, death);
      if (!callback.isBinderAlive()) { removeNotificationCallback(callback); return; }
      if (!notificationObservers.isEmpty()) return;
      ContentResolver resolver = provider.getContext().getContentResolver();
      String authority = info.authority;
      if (authority == null) return;
      for (String item : authority.split(";")) {
        if (item == null || item.isBlank()) continue;
        Uri root = Uri.parse("content://" + item);
        ContentObserver observer = new ContentObserver(null) {
          public Object $$robo$getData() {
            try { return ContentObserver.class.getDeclaredField("__robo_data__").get(this); }
            catch (ReflectiveOperationException e) { return null; }
          }
          @Override public void onChange(boolean selfChange, Uri changed) { dispatchNotification(changed == null ? root : changed, 0); }
          @Override public void onChange(boolean selfChange, Uri changed, int flags) { dispatchNotification(changed == null ? root : changed, flags); }
        };
        notificationObservers.add(observer);
        resolver.registerContentObserver(root, true, observer);
      }
    }

    private synchronized void removeNotificationCallback(IBinder callback) {
      IBinder.DeathRecipient death = notificationCallbacks.remove(callback);
      if (death != null) { try { callback.unlinkToDeath(death, 0); } catch (RuntimeException ignored) { } }
      if (!notificationCallbacks.isEmpty()) return;
      if (provider.getContext() != null) {
        ContentResolver resolver = provider.getContext().getContentResolver();
        for (ContentObserver observer : notificationObservers) {
          try { resolver.unregisterContentObserver(observer); } catch (RuntimeException ignored) { }
        }
      }
      notificationObservers.clear();
    }

    private void dispatchNotification(Uri uri, int notifyFlags) {
      for (IBinder callback : new ArrayList<>(notificationCallbacks.keySet())) {
        if (!callback.isBinderAlive()) { removeNotificationCallback(callback); continue; }
        Parcel data = Parcel.obtain();
        try {
          data.writeInterfaceToken(OBSERVER_DESCRIPTOR);
          data.writeString(uri.toString());
          data.writeInt(notifyFlags);
          callback.transact(NOTIFY_CHANGED, data, null, IBinder.FLAG_ONEWAY);
        } catch (RemoteException ignored) { removeNotificationCallback(callback); }
        finally { data.recycle(); }
      }
    }

    @Override
    protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
      if (code == INTERFACE_TRANSACTION) {
        reply.writeString(DESCRIPTOR);
        return true;
      }
      // Reject unknown bridge operations before consuming their payload. Otherwise an
      // unsupported Binder code may be mistaken for an empty successful response.
      if (code < QUERY || code > CANCEL_QUERY) {
        throw new UnsupportedOperationException("unsupported provider bridge transaction: " + code);
      }
      data.enforceInterface(DESCRIPTOR);
      Uri uri = Uri.parse(data.readString());
      String caller = RemoteBinders.packageOf(Binder.getCallingUid());
      Object before = callingAs(provider, caller);
      try {
        switch (code) {
          case QUERY -> {
            check(caller, uri, false);
            String[] projection = data.createStringArray();
            Bundle args = data.readBundle(provider.getContext().getClassLoader());
            long requestId = data.dataAvail() >= 8 ? data.readLong() : 0;
            QueryCancellation cancellation = requestId == 0 ? null : activeQueries.get(requestId);
            if (requestId != 0 && cancellation == null) {
              throw new android.database.StaleDataException("query cancellation registration expired: " + requestId);
            }
            try {
              if (cancellation != null) cancellation.signal.throwIfCanceled();
              Cursor c = provider.query(uri, projection, args, cancellation == null ? null : cancellation.signal);
              reply.writeNoException();
              if (requestId != 0) reply.writeInt(0);
              writeCursorHandle(reply, c);
            } catch (android.os.OperationCanceledException cancelled) {
              if (requestId == 0) throw cancelled;
              reply.writeNoException();
              reply.writeInt(1);
              reply.writeString(cancelled.getMessage());
            } finally {
              if (requestId != 0 && cancellation != null) activeQueries.remove(requestId, cancellation);
            }
          }
          case FETCH_CURSOR_PAGE -> {
            check(caller, uri, false);
            long id = data.readLong();
            int offset = data.readInt();
            int requested = data.readInt();
            expireCursors(cursors);
            CursorState state = cursors.get(id);
            if (state == null) throw new android.database.StaleDataException("remote cursor expired or closed: " + id);
            synchronized (state) {
              state.lastAccessNanos = System.nanoTime();
              reply.writeNoException();
              writeCursorPage(reply, state.cursor, offset, requested);
            }
          }
          case CLOSE_CURSOR -> {
            check(caller, uri, false);
            long id = data.readLong();
            closeCursor(cursors.remove(id));
            reply.writeNoException();
          }
          case REGISTER_NOTIFY_CALLBACK -> {
            check(caller, uri, false);
            IBinder callback = data.readStrongBinder();
            if (callback == null) throw new IllegalArgumentException("notification callback is required");
            installNotificationCallback(callback);
            reply.writeNoException();
          }
          case REGISTER_QUERY_CANCELLATION -> {
            check(caller, uri, false);
            long requestId = data.readLong();
            if (requestId <= 0) throw new IllegalArgumentException("query request ID must be positive");
            expireQueries();
            if (activeQueries.putIfAbsent(requestId, new QueryCancellation()) != null) {
              throw new IllegalArgumentException("duplicate query request ID: " + requestId);
            }
            reply.writeNoException();
          }
          case CANCEL_QUERY -> {
            check(caller, uri, false);
            long requestId = data.readLong();
            QueryCancellation cancellation = activeQueries.get(requestId);
            if (cancellation != null) cancellation.signal.cancel();
            if (reply != null) reply.writeNoException();
          }
          case GET_TYPE -> {
            // Android's current ContentProvider.Transport applies read-permission checks to getType.
            // Unlike call(), MIME lookup is URI-scoped and must honor the URI's read grant.
            check(caller, uri, false);
            String type = provider.getType(uri);
            reply.writeNoException();
            reply.writeString(type);
          }
          case INSERT -> {
            check(caller, uri, true);
            Uri u = provider.insert(uri, readValues(data));
            reply.writeNoException();
            reply.writeString(u == null ? null : u.toString());
          }
          case BULK_INSERT -> {
            check(caller, uri, true);
            int n = data.readInt();
            ContentValues[] values = new ContentValues[n];
            for (int i = 0; i < n; i++) values[i] = readValues(data);
            int r = provider.bulkInsert(uri, values);
            reply.writeNoException();
            reply.writeInt(r);
          }
          case APPLY_BATCH -> {
            ArrayList<ContentProviderOperation> operations = data.createTypedArrayList(ContentProviderOperation.CREATOR);
            if (operations == null || operations.isEmpty()) {
              reply.writeNoException();
              reply.writeTypedArray(new ContentProviderResult[0], Parcelable.PARCELABLE_WRITE_RETURN_VALUE);
              return true;
            }
            if (info.authority == null
                || !java.util.Arrays.asList(info.authority.split(";")).contains(uri.getAuthority())) {
              throw new IllegalArgumentException("applyBatch authority is not declared by this provider");
            }
            for (ContentProviderOperation operation : operations) {
              Uri operationUri = operation == null ? null : operation.getUri();
              if (operationUri == null
                  || !ContentResolver.SCHEME_CONTENT.equals(operationUri.getScheme())
                  || !uri.getAuthority().equals(operationUri.getAuthority())) {
                throw new IllegalArgumentException("applyBatch operations must target the routed content authority");
              }
              check(caller, operationUri, operation.isWriteOperation());
            }
            try {
              ContentProviderResult[] results = provider.applyBatch(operations);
              reply.writeNoException();
              reply.writeTypedArray(results, Parcelable.PARCELABLE_WRITE_RETURN_VALUE);
            } catch (android.content.OperationApplicationException e) {
              reply.writeException(e);
            }
          }
          case UPDATE -> {
            check(caller, uri, true);
            ContentValues v = readValues(data);
            int r = provider.update(uri, v, data.readString(), data.createStringArray());
            reply.writeNoException();
            reply.writeInt(r);
          }
          case DELETE -> {
            check(caller, uri, true);
            int r = provider.delete(uri, data.readString(), data.createStringArray());
            reply.writeNoException();
            reply.writeInt(r);
          }
          case CALL -> {
            reachable(caller, uri);
            String method = data.readString(), arg = data.readString();
            Bundle extras = data.readBundle(provider.getContext().getClassLoader());
            Bundle r = provider.call(uri.getAuthority(), method, arg, extras);
            reply.writeNoException();
            reply.writeBundle(r);
          }
          case OPEN, OPEN_TYPED -> {
            String mode = code == OPEN ? data.readString() : null;
            String mime = code == OPEN_TYPED ? data.readString() : null;
            Bundle opts = code == OPEN_TYPED ? data.readBundle(provider.getContext().getClassLoader()) : null;
            if (code == OPEN && (mode == null || mode.isBlank())) {
              throw new IllegalArgumentException("file mode is required");
            }
            if (code == OPEN_TYPED && (mime == null || mime.isBlank())) {
              throw new IllegalArgumentException("MIME type filter is required");
            }
            check(caller, uri, code == OPEN && (mode.contains("w") || mode.contains("a") || mode.contains("t")));
            AssetFileDescriptor afd;
            try {
              afd = code == OPEN ? provider.openAssetFile(uri, mode) : provider.openTypedAssetFile(uri, mime, opts);
            } catch (FileNotFoundException e) {
              reply.writeNoException();
              reply.writeInt(0);
              reply.writeString(String.valueOf(e.getMessage()));
              return true;
            }
            reply.writeNoException();
            if (afd == null) {
              reply.writeInt(0);
              reply.writeString("No file for " + uri);
              return true;
            }
            reply.writeInt(1);
            // Preserve the descriptor path, start offset and length without materializing file contents.
            afd.getParcelFileDescriptor().writeToParcel(reply, Parcelable.PARCELABLE_WRITE_RETURN_VALUE);
            reply.writeLong(afd.getStartOffset());
            reply.writeLong(afd.getDeclaredLength());
          }
          default -> {
            return super.onTransact(code, data, reply, flags);
          }
        }
      } catch (RuntimeException e) {
        // One-way cancellation transactions intentionally have no reply Parcel.
        if (reply != null) {
          reply.setDataPosition(0);
          reply.setDataSize(0);
          reply.writeException(e);
        }
      } finally {
        restoreCalling(provider, before);
      }
      return true;
    }

  private void writeCursorHandle(Parcel reply, Cursor cursor) {
    if (cursor == null) {
      reply.writeLong(0);
      reply.writeInt(-1);
      reply.writeStringArray(new String[0]);
      reply.writeBundle(Bundle.EMPTY);
      reply.writeStringList(new ArrayList<>());
      return;
    }
    try {
      int count = cursor.getCount();
      String[] columns = cursor.getColumnNames();
      Bundle extras = cursor.getExtras();
      List<Uri> notificationUris = cursor.getNotificationUris();
      if (notificationUris == null || notificationUris.isEmpty()) {
        Uri notificationUri = cursor.getNotificationUri();
        notificationUris = notificationUri == null ? java.util.Collections.emptyList() : java.util.Collections.singletonList(notificationUri);
      }
      if (notificationUris.size() > 64) {
        throw new IllegalStateException("cursor has too many notification URIs: " + notificationUris.size());
      }
      ArrayList<String> notificationUriStrings = new ArrayList<>(notificationUris.size());
      for (Uri notificationUri : notificationUris) {
        if (notificationUri == null) throw new IllegalStateException("cursor contains a null notification URI");
        notificationUriStrings.add(notificationUri.toString());
      }
      expireCursors(cursors);
      long id = nextCursorId.incrementAndGet();
      cursors.put(id, new CursorState(cursor));
      // The token is scoped to this Binder Stub. A child-process death drops all handles.
      reply.writeLong(id);
      reply.writeInt(count);
      reply.writeStringArray(columns);
      reply.writeBundle(extras == null ? Bundle.EMPTY : extras);
      reply.writeStringList(notificationUriStrings);
    } catch (RuntimeException failure) {
      try { cursor.close(); } catch (RuntimeException ignored) { }
      throw failure;
    }
  }

    /**
     * For the calls Transport does not check (getType, call): a provider that is not exported answers only an app that
     * holds a grant of it, as acquireProvider would have refused any other.
     */
    private void reachable(String caller, Uri uri) {
      if (provider.getContext() != null && provider.getContext().getPackageName().equals(caller)) return;
      if (info.exported) return;
      if (caller != null && grantedAny(grants, caller, java.util.Arrays.asList(info.authority.split(";")))) return;
      throw new SecurityException("Permission Denial: opening provider " + info.name + " from " + (caller == null ? "uid " + Binder.getCallingUid() : caller)
          + " that is not exported");
    }

    /** ContentProvider.Transport's checks for a call from another app's package. */
    /** Resolve provider defaults and the first matching path-specific permission as Android does. */
    private String requiredPermission(Uri uri, boolean write) {
      String permission = write ? info.writePermission : info.readPermission;
      PathPermission[] paths = info.pathPermissions;
      String uriPath = uri == null ? null : uri.getPath();
      if (uriPath != null && paths != null) {
        for (PathPermission candidate : paths) {
          if (candidate != null && candidate.match(uriPath)) {
            String override = write ? candidate.getWritePermission() : candidate.getReadPermission();
            if (override != null) permission = override;
            // Android uses the first matching PathPermission, even when one side falls back
            // to the provider-level permission.
            break;
          }
        }
      }
      return permission;
    }

    private void check(String caller, Uri uri, boolean write) {
      // Sibling processes of the same APK share its UID and may access its own non-exported providers.
      if (provider.getContext() != null && provider.getContext().getPackageName().equals(caller)) return;
      int mode = write ? Intent.FLAG_GRANT_WRITE_URI_PERMISSION : Intent.FLAG_GRANT_READ_URI_PERMISSION;
      String permission = requiredPermission(uri, write);
      if (caller != null) {
        if (info.exported && (permission == null || holds(provider.getContext(), caller, permission))) return;
        if (granted(grants, caller, uri, mode)) return;
      }
      throw new SecurityException("Permission Denial: " + (write ? "writing " : "reading ") + info.name + " uri " + uri
          + " from " + (caller == null ? "uid " + Binder.getCallingUid() : caller)
          + (permission != null ? " requires " + permission + "," : "") + " or grantUriPermission()");
    }
  }

  /**
   * A manifest request is not sufficient for a signature permission: the caller must also be signed
   * with the certificate of the package that declared that permission. Unknown permission metadata
   * fails closed rather than silently treating a request as a grant.
   */
  private static boolean holds(Context context, String pkg, String permission) {
    SystemLink.Peer caller = SystemLink.peer(pkg);
    if (context == null || caller == null || !caller.permissions().contains(permission)) return false;
    try {
      android.content.pm.PackageManager pm = context.getPackageManager();
      android.content.pm.PermissionInfo declared = pm.getPermissionInfo(permission, 0);
      int protection = declared.protectionLevel & android.content.pm.PermissionInfo.PROTECTION_MASK_BASE;
      if (protection == android.content.pm.PermissionInfo.PROTECTION_SIGNATURE
          || protection == android.content.pm.PermissionInfo.PROTECTION_SIGNATURE_OR_SYSTEM) {
        // Package visibility must not decide permission enforcement: inspect the caller APK's signer
        // directly because a legitimate caller may not be visible to the provider app's PackageManager.
        int flags = android.content.pm.PackageManager.GET_SIGNATURES;
        if (android.os.Build.VERSION.SDK_INT >= 28) {
          flags |= android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES;
        }
        android.content.pm.PackageInfo owner;
        if (context.getPackageName().equals(declared.packageName)) {
          owner = pm.getPackageArchiveInfo(context.getApplicationInfo().sourceDir, flags);
          if (owner == null) owner = pm.getPackageInfo(declared.packageName, flags);
        } else {
          owner = pm.getPackageInfo(declared.packageName, flags);
        }
        android.content.pm.PackageInfo callerApk = pm.getPackageArchiveInfo(caller.apk(), flags);
        if (owner == null || callerApk == null || !pkg.equals(callerApk.packageName)) return false;
        return sameSigningCertificates(owner, callerApk);
      }
      return true;
    } catch (android.content.pm.PackageManager.NameNotFoundException | RuntimeException unavailable) {
      return false;
    }
  }

  /** Compare current APK signers as sets; an unknown or empty signer set is never a grant. */
  private static boolean sameSigningCertificates(
      android.content.pm.PackageInfo left, android.content.pm.PackageInfo right) {
    android.content.pm.Signature[] a = left.signatures;
    android.content.pm.Signature[] b = right.signatures;
    if (android.os.Build.VERSION.SDK_INT >= 28) {
      if (left.signingInfo != null) a = left.signingInfo.getApkContentsSigners();
      if (right.signingInfo != null) b = right.signingInfo.getApkContentsSigners();
    }
    if (a == null || b == null || a.length == 0 || b.length == 0) return false;
    return new java.util.HashSet<>(java.util.Arrays.asList(a))
        .equals(new java.util.HashSet<>(java.util.Arrays.asList(b)));
  }

  /** ContentProvider.getCallingPackage() for the call: the caller's package, by reflection (best effort). */
  private static Object callingAs(ContentProvider provider, String pkg) {
    if (pkg == null) return null;
    try {
      var source = new android.content.AttributionSource.Builder(Binder.getCallingUid()).setPackageName(pkg).build();
      var m = ContentProvider.class.getDeclaredMethod("setCallingAttributionSource", android.content.AttributionSource.class);
      m.setAccessible(true);
      return new Object[] {m.invoke(provider, source)};
    } catch (ReflectiveOperationException | RuntimeException e) {
      return null;
    }
  }

  private static void restoreCalling(ContentProvider provider, Object before) {
    if (before == null) return;
    try {
      var m = ContentProvider.class.getDeclaredMethod("setCallingAttributionSource", android.content.AttributionSource.class);
      m.setAccessible(true);
      m.invoke(provider, ((Object[]) before)[0]);
    } catch (ReflectiveOperationException | RuntimeException e) {
      // Left as the call set it.
    }
  }

  // ---------------------------------------------------------------- grants

  /** A URI granted to a package (null: to this app, by another), read and/or write, or every URI under it. */
  record Grant(String pkg, Uri uri, int mode, boolean prefix) {
    boolean covers(Uri candidate) {
      if (uri.equals(candidate)) return true;
      if (!prefix || candidate == null
          || !java.util.Objects.equals(uri.getScheme(), candidate.getScheme())
          || !java.util.Objects.equals(uri.getAuthority(), candidate.getAuthority())) return false;
      String base = uri.getEncodedPath();
      String path = candidate.getEncodedPath();
      if (base == null || path == null) return false;
      if (base.isEmpty()) base = "/";
      if (path.equals(base)) return true;
      return path.startsWith(base.endsWith("/") ? base : base + "/");
    }
  }

  /** Grants this app made for its own providers' URIs, which its Stubs check. */
  private static final List<Grant> grants = new CopyOnWriteArrayList<>();

  private static boolean granted(List<Grant> list, String pkg, Uri uri, int mode) {
    for (Grant g : list) {
      if (pkg != null && !pkg.equals(g.pkg())) continue;
      if ((g.mode() & mode) != mode) continue;
      if (g.covers(uri)) return true;
    }
    return false;
  }

  /** Whether any grant in LIST (to PKG, or to anyone) is for a URI of one of AUTHORITIES. */
  private static boolean grantedAny(List<Grant> list, String pkg, List<String> authorities) {
    for (Grant g : list) {
      if (pkg != null && !pkg.equals(g.pkg())) continue;
      if (authorities.contains(g.uri().getAuthority())) return true;
    }
    return false;
  }

  /**
   * Whether URI is one of this app's own providers' that may be granted: its authority resolves to this app, and the
   * provider says grantUriPermissions (a device refuses a grant of any other: "does not allow granting of Uri
   * permissions").
   */
  private static boolean grantable(Context context, Uri uri) {
    if (uri == null || !ContentResolver.SCHEME_CONTENT.equals(uri.getScheme()) || uri.getAuthority() == null) return false;
    ProviderInfo info = context.getPackageManager().resolveContentProvider(uri.getAuthority(), 0);
    return info != null && context.getPackageName().equals(info.packageName) && grantable(info, uri);
  }

  /** Provider-wide grants allow every URI; otherwise only matching manifest grant-uri-permission paths do. */
  private static boolean grantable(ProviderInfo info, Uri uri) {
    if (info == null || uri == null || !ContentResolver.SCHEME_CONTENT.equals(uri.getScheme())
        || uri.getAuthority() == null) return false;
    if (info.grantUriPermissions) return true;
    String path = uri.getPath();
    PatternMatcher[] patterns = info.uriPermissionPatterns;
    if (path == null || patterns == null) return false;
    for (PatternMatcher pattern : patterns) {
      if (pattern != null && pattern.match(path)) return true;
    }
    return false;
  }

  /** Context.grantUriPermission: TO_PACKAGE may use URI, one of this app's, as MODE allows. */
  static void grant(Context context, String toPackage, Uri uri, int mode) {
    mode &= Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
    if (toPackage == null || mode == 0 || uri == null || uri.getAuthority() == null) return;
    ProviderInfo info = context.getPackageManager().resolveContentProvider(uri.getAuthority(), 0);
    if (info == null || !context.getPackageName().equals(info.packageName)) return;  // another app's: not kept here
    if (!grantable(context, uri)) {
      throw new SecurityException("Provider " + info.packageName + "/" + info.name + " does not allow granting of Uri permissions (uri " + uri + ")");
    }
    grants.add(new Grant(toPackage, uri, mode, false));
  }

  /** Context.revokeUriPermission: the grants of URI (and those under it), to one package or to all. */
  static void revoke(Context context, String pkg, Uri uri, int mode) {
    mode &= Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
    if (uri == null) return;
    // Revocation covers the exact URI and descendants on the same content authority.
    // Reuse Grant's scheme/authority/encoded-path boundary logic; raw URI string prefixes
    // can cross encoded path and authority boundaries.
    Grant revoked = new Grant(null, uri, mode, true);
    List<Grant> gone = new ArrayList<>();
    for (Grant g : grants) {
      if (pkg != null && !pkg.equals(g.pkg())) continue;
      if (!revoked.covers(g.uri())) continue;
      gone.add(g);
      int left = g.mode() & ~mode;
      if (left != 0) grants.add(new Grant(g.pkg(), g.uri(), left, g.prefix()));
    }
    grants.removeAll(gone);
  }

  /**
   * An intent leaving this app for TO_PACKAGE (a copy, which this may change): the grants its flags make for this app's
   * own URIs in it. ACTIVITY: an activity's intent, whose EXTRA_STREAM moves into its ClipData first.
   */
  static void grantFor(Intent intent, String toPackage, boolean activity) {
    int mode = intent.getFlags() & (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
    Context app = org.robolectric.RuntimeEnvironment.getApplication();
    // As Instrumentation.execStartActivity does before an activity starts: EXTRA_STREAM into the ClipData, with a read
    // grant for ACTION_SEND.
    try {
      if (activity && intent.migrateExtraStreamToClipData(app)) {
        mode = intent.getFlags() & (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
      }
    } catch (RuntimeException e) {
      // Extras of a class this app lacks: what can be read below still counts.
    }
    if (mode == 0) return;
    boolean prefix = (intent.getFlags() & Intent.FLAG_GRANT_PREFIX_URI_PERMISSION) != 0;
    for (Uri u : uris(intent)) if (grantable(app, u)) grants.add(new Grant(toPackage, u, mode, prefix));
  }

  /** The URIs an intent carries: its data, its ClipData's, and EXTRA_STREAM. */
  static List<Uri> uris(Intent intent) {
    List<Uri> out = new ArrayList<>();
    if (intent.getData() != null) out.add(intent.getData());
    ClipData clip = intent.getClipData();
    if (clip != null) {
      for (int i = 0; i < clip.getItemCount(); i++) {
        Uri u = clip.getItemAt(i).getUri();
        if (u != null && !out.contains(u)) out.add(u);
      }
    }
    try {
      Object stream = intent.getExtras() == null ? null : intent.getExtras().get(Intent.EXTRA_STREAM);
      if (stream instanceof Uri u && !out.contains(u)) out.add(u);
      if (stream instanceof List<?> list) for (Object o : list) if (o instanceof Uri u && !out.contains(u)) out.add(u);
    } catch (RuntimeException e) {
      // Extras this app cannot read.
    }
    return out;
  }

  // ---------------------------------------------------------------- cursor handles and bounded pages

  private static final class CursorState {
    final Cursor cursor;
    volatile long lastAccessNanos = System.nanoTime();
    CursorState(Cursor cursor) { this.cursor = cursor; }
  }

  private static void closeCursor(CursorState state) {
    if (state == null) return;
    synchronized (state) {
      try { state.cursor.close(); } catch (RuntimeException ignored) { }
    }
  }

  private static void expireCursors(Map<Long, CursorState> cursors) {
    long now = System.nanoTime();
    for (Map.Entry<Long, CursorState> entry : cursors.entrySet()) {
      CursorState state = entry.getValue();
      if (now - state.lastAccessNanos > CURSOR_IDLE_NANOS && cursors.remove(entry.getKey(), state)) {
        closeCursor(state);
      }
    }
  }

  private static void writeCursorPage(Parcel reply, Cursor cursor, int offset, int requested) {
    int count = cursor.getCount();
    if (offset < 0 || offset > count) throw new IllegalArgumentException("invalid cursor page offset: " + offset);
    int limit = Math.max(1, Math.min(requested, CURSOR_PAGE_ROWS));
    Parcel page = Parcel.obtain();
    try {
      page.writeInt(0); // patched with the number of complete rows below
      int rows = 0;
      while (rows < limit && offset + rows < count) {
        if (!cursor.moveToPosition(offset + rows)) break;
        Parcel row = Parcel.obtain();
        try {
          writeCursorRow(row, cursor);
          int bytes = row.dataSize();
          if (bytes > CURSOR_PAGE_BYTES) {
            throw new IllegalStateException("cursor row exceeds the " + CURSOR_PAGE_BYTES + " byte IPC row limit");
          }
          if (rows > 0 && page.dataSize() + bytes > CURSOR_PAGE_BYTES) break;
          page.appendFrom(row, 0, bytes);
          rows++;
        } finally {
          row.recycle();
        }
      }
      page.setDataPosition(0);
      page.writeInt(rows);
      reply.appendFrom(page, 0, page.dataSize());
    } finally {
      page.recycle();
    }
  }

  private static void writeCursorRow(Parcel p, Cursor cursor) {
    for (int column = 0; column < cursor.getColumnCount(); column++) {
      int type = cursor.getType(column);
      p.writeInt(type);
      switch (type) {
        case Cursor.FIELD_TYPE_NULL -> { }
        case Cursor.FIELD_TYPE_INTEGER -> p.writeLong(cursor.getLong(column));
        case Cursor.FIELD_TYPE_FLOAT -> p.writeDouble(cursor.getDouble(column));
        case Cursor.FIELD_TYPE_STRING -> p.writeString(cursor.getString(column));
        case Cursor.FIELD_TYPE_BLOB -> p.writeByteArray(cursor.getBlob(column));
        default -> throw new IllegalStateException("unsupported cursor field type: " + type);
      }
    }
  }

  // ---------------------------------------------------------------- what crosses

  private static void writeValues(Parcel p, ContentValues v) {
    if (v == null) {
      p.writeInt(0);
      return;
    }
    p.writeInt(1);
    v.writeToParcel(p, 0);
  }

  private static ContentValues readValues(Parcel p) {
    return p.readInt() == 0 ? null : ContentValues.CREATOR.createFromParcel(p);
  }
}
