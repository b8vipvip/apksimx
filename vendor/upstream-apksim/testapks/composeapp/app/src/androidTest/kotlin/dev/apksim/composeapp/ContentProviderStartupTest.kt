package dev.apksim.composeapp

import android.os.Bundle
import android.app.Application
import android.content.ContentProviderOperation
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.nio.file.Path
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Provider startup ordering and the basic ContentProvider contract used by AndroidX Startup-style libraries. */
@RunWith(AndroidJUnit4::class)
class ContentProviderStartupTest {
  @Test
  fun theAppsProvidersAreCreatedBeforeItsOnCreate() {
    assertTrue("StartupProvider.onCreate ran before ComposeApp.onCreate", ComposeApp.providerBeforeCreate)
  }

  @Test
  fun providerInitOrderIsDescendingAndCompletedBeforeApplicationOnCreate() {
    val ctx = ApplicationProvider.getApplicationContext<Context>()
    assertEquals(
      "Providers must initialize in descending android:initOrder before Application.onCreate",
      listOf("high", "low"),
      ComposeApp.providerInitOrderAtCreate,
    )
    val high = ctx.packageManager.resolveContentProvider("${ctx.packageName}.initorder.high", 0)
    val low = ctx.packageManager.resolveContentProvider("${ctx.packageName}.initorder.low", 0)
    assertNotNull("high initOrder provider must resolve", high)
    assertNotNull("low initOrder provider must resolve", low)
    assertEquals(200, high!!.initOrder)
    assertEquals(100, low!!.initOrder)
  }

  @Test
  fun providerAttachInfoOnCreateAuthorityCrudAndCallAreConsistent() {
    val ctx = ApplicationProvider.getApplicationContext<Context>()
    val authority = "${ctx.packageName}.lifecycle"
    val uri = Uri.parse("content://$authority/items")

    val info = ctx.packageManager.resolveContentProvider(authority, 0)
    assertNotNull("Provider authority must resolve from the package manager", info)
    assertEquals("Provider manifest authority mismatch", authority, info!!.authority)
    assertFalse("The test provider must remain private", info.exported)

    val probe = ctx.contentResolver.call(uri, "probe", null, null)
    assertNotNull("Provider.call must return lifecycle metadata", probe)
    assertEquals(ctx.packageName, probe!!.getString("package"))
    assertEquals(authority, probe.getString("authority"))
    assertTrue("Provider onCreate must run before call", probe.getBoolean("created"))
    assertTrue("Provider must report a valid process id", probe.getInt("pid") > 0)
    assertEquals(authority, LifecycleContractProvider.attachedAuthority)
    assertEquals(false, LifecycleContractProvider.attachedExported)
    assertEquals(ctx.packageName, LifecycleContractProvider.initializedPackage)
    assertTrue("filesDir must be initialized during provider onCreate", LifecycleContractProvider.filesDirAtCreate?.isNotBlank() == true)
    assertTrue("cacheDir must be initialized during provider onCreate", LifecycleContractProvider.cacheDirAtCreate?.isNotBlank() == true)
    assertTrue("externalFilesDir must be initialized during provider onCreate", LifecycleContractProvider.externalFilesDirAtCreate?.isNotBlank() == true)
    assertTrue("app-specific storage directories must exist during provider onCreate", LifecycleContractProvider.storageDirsReadyAtCreate)

    val values = ContentValues().apply { put("value", "first") }
    assertEquals(uri.buildUpon().appendPath("1").build(), ctx.contentResolver.insert(uri, values))
    ctx.contentResolver.query(uri, arrayOf("value"), null, null, null).use { cursor ->
      assertNotNull(cursor)
      assertTrue(cursor!!.moveToFirst())
      assertEquals("first", cursor.getString(0))
    }

    val updated = ContentValues().apply { put("value", "second") }
    assertEquals(1, ctx.contentResolver.update(uri, updated, null, null))
    ctx.contentResolver.query(uri, arrayOf("value"), null, null, null).use { cursor ->
      assertNotNull(cursor)
      assertTrue(cursor!!.moveToFirst())
      assertEquals("second", cursor.getString(0))
    }
    assertEquals(1, ctx.contentResolver.delete(uri, null, null))
  }

  // A provider declared with android:process=":other" must start lazily in a distinct child JVM and answer
  // ContentResolver calls through the same-APK Binder endpoint, never in the main process (issue 799).
  @Test
  fun otherProcessProviderStartsOnFirstUseAndAnswersThroughBinder() {
    val ctx = ApplicationProvider.getApplicationContext<Context>()
    val authority = "${ctx.packageName}.otherprocess"
    val uri = Uri.parse("content://$authority")
    val marker = ctx.filesDir.resolve("other-process-provider-ready")
    marker.delete()
    val info = ctx.packageManager.resolveContentProvider(authority, 0)
    assertNotNull("the secondary-process provider declaration must remain discoverable", info)
    assertEquals("${ctx.packageName}:other", info!!.processName)
    assertEquals(ctx.packageName, android.os.Process.myProcessName())
    assertFalse("OtherProcessProvider.onCreate must not run at startup", OtherProcessProvider.created)

    val appInfo = Class.forName("dev.apksim.AppInfo")
    val registry = appInfo.getDeclaredMethod("providerRouteRegistry").apply { isAccessible = true }.invoke(null)
    val route = registry.javaClass.getMethod("find", String::class.java).invoke(registry, authority)
    assertNotNull("AppInfo must publish the APK's provider route registry before Host startup", route)
    assertEquals("${ctx.packageName}:other", route.javaClass.getMethod("processName").invoke(route))

    // Instrumentation tests do not run Host.run(); reproduce its data-slot and resolver-proxy bootstrap explicitly.
    val host = Class.forName("dev.apksim.Host")
    host.getDeclaredMethod("usePersistentDataDir", Application::class.java).apply { isAccessible = true }.invoke(null, ctx)
    val localProcesses = Class.forName("dev.apksim.LocalProviderProcesses")
    localProcesses.getDeclaredMethod("install", Application::class.java).apply { isAccessible = true }.invoke(null, ctx)
    val shadowResolver = Class.forName("org.robolectric.shadows.ShadowContentResolver")
    val resolverProvider = shadowResolver.getMethod("getProvider", Uri::class.java).invoke(null, uri)
    assertEquals("dev.apksim.RemoteProviders\$Remote", resolverProvider.javaClass.name)

    val reply = ctx.contentResolver.call(uri, "ping", null, null)
    val appMarker = ctx.filesDir.resolve("other-process-application-started")
    val callMarker = ctx.filesDir.resolve("other-process-provider-call")
    // Host.dataDir() is the real target of Robolectric's data-dir symlink; filesDir.parentFile is only the link name.
    val dataDir = host.getDeclaredMethod("dataDir").apply { isAccessible = true }.invoke(null) as Path
    val slot = dataDir.fileName.toString()
    val endpointRoot = Path.of(System.getProperty("apksim.cacheRoot"))
      .resolve("work").resolve("provider-endpoints").resolve(slot)
    val endpointManifest = Class.forName("dev.apksim.LocalProviderEndpointStore")
      .getMethod("manifest", Path::class.java, String::class.java, String::class.java)
      .invoke(null, endpointRoot, ctx.packageName, "${ctx.packageName}:other") as Path
    assertTrue(
      "child provider must start before its Binder call: provider=${marker.takeIf { it.isFile }?.readText()} " +
        "application=${appMarker.takeIf { it.isFile }?.readText()} endpointManifestExists=${endpointManifest.toFile().isFile}",
      marker.isFile,
    )
    assertTrue("remote call must reach the child provider; marker=${callMarker.takeIf { it.isFile }?.readText()}", callMarker.isFile)
    assertNotNull("the remote provider call must return a Bundle; marker=${callMarker.readText()}", reply)
    assertTrue("first resolver use must start the secondary process and create its provider", marker.isFile)
    val identity = marker.readText().trim().split("|")
    assertEquals("Binder reply must come from the child process", identity[1].toInt(), reply!!.getInt("pid"))
    assertEquals("Binder reply must preserve the manifest process identity",
      "${ctx.packageName}:other", reply!!.getString("process"))
    assertEquals("provider must run in its manifest-declared process", "${ctx.packageName}:other", identity[0])
    assertEquals("primary authority must reach the child's authority-aware call", authority, reply.getString("authority"))

    // ContentObserver registrations live in the caller JVM; child-process notifyChange must
    // cross the reverse Binder callback and dispatch the original changed URI in this process.
    val observerUri = uri.buildUpon().appendPath("items").build()
    val secondObserverUri = uri.buildUpon().appendPath("items-after-unregister").build()
    val observed = java.util.concurrent.CountDownLatch(1)
    val secondObserverFirstNotification = java.util.concurrent.CountDownLatch(1)
    val secondObserverAfterUnregister = java.util.concurrent.CountDownLatch(1)
    val observedUris = java.util.concurrent.CopyOnWriteArrayList<Uri>()
    val secondObservedUris = java.util.concurrent.CopyOnWriteArrayList<Uri>()
    val firstObserverReceivedAfterUnregister = java.util.concurrent.CountDownLatch(1)
    val observer = object : android.database.ContentObserver(null) {
      override fun onChange(selfChange: Boolean, changed: Uri?) {
        if (changed != null) { observedUris.add(changed); if (changed == secondObserverUri) firstObserverReceivedAfterUnregister.countDown() }
        observed.countDown()
      }
    }
    val secondObserver = object : android.database.ContentObserver(null) {
      override fun onChange(selfChange: Boolean, changed: Uri?) {
        if (changed != null) {
          secondObservedUris.add(changed)
          if (changed == observerUri) secondObserverFirstNotification.countDown()
          if (changed == secondObserverUri) secondObserverAfterUnregister.countDown()
        }
      }
    }
    ctx.contentResolver.registerContentObserver(uri, true, observer)
    ctx.contentResolver.registerContentObserver(uri, true, secondObserver)
    try {
      val notifyExtras = Bundle().apply { putString("uri", observerUri.toString()) }
      assertNotNull("child notify call must return", ctx.contentResolver.call(uri, "notify", null, notifyExtras))
      assertTrue("first parent observer receives child notification", observed.await(5, java.util.concurrent.TimeUnit.SECONDS))
      assertTrue("one provider callback fans out to multiple caller observers", secondObserverFirstNotification.await(5, java.util.concurrent.TimeUnit.SECONDS))
      assertEquals(listOf(observerUri), observedUris.toList())
      assertEquals(listOf(observerUri), secondObservedUris.toList())
      ctx.contentResolver.unregisterContentObserver(observer)
      val secondNotify = Bundle().apply { putString("uri", secondObserverUri.toString()) }
      assertNotNull("second child notify call must return", ctx.contentResolver.call(uri, "notify", null, secondNotify))
      assertTrue("remaining observer continues receiving notifications", secondObserverAfterUnregister.await(5, java.util.concurrent.TimeUnit.SECONDS))
      assertFalse("unregistered observer receives no later notifications", firstObserverReceivedAfterUnregister.await(250, java.util.concurrent.TimeUnit.MILLISECONDS))
      assertEquals(listOf(observerUri), observedUris.toList())
      assertEquals(listOf(observerUri, secondObserverUri), secondObservedUris.toList())
    } finally {
      ctx.contentResolver.unregisterContentObserver(observer)
      ctx.contentResolver.unregisterContentObserver(secondObserver)
    }

    // CancellationSignal must cross Binder and interrupt the actual provider query, not merely drop its reply.
    val slowUri = uri.buildUpon().appendPath("slow").build()
    val slowStarted = ctx.filesDir.resolve("other-process-slow-query-started")
    val slowCancelled = ctx.filesDir.resolve("other-process-slow-query-cancelled")
    slowStarted.delete()
    slowCancelled.delete()
    val cancellation = android.os.CancellationSignal()
    val queryExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
    try {
      val pending = queryExecutor.submit<Cursor?> {
        ctx.contentResolver.query(slowUri, null, Bundle.EMPTY, cancellation)
      }
      val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
      while (!slowStarted.isFile && System.nanoTime() < deadline) Thread.sleep(10)
      assertTrue("slow query must enter the provider child before cancellation", slowStarted.isFile)
      cancellation.cancel()
      var cancelledAtCaller = false
      try {
        pending.get(5, java.util.concurrent.TimeUnit.SECONDS)?.close()
      } catch (e: java.util.concurrent.ExecutionException) {
        cancelledAtCaller = e.cause is android.os.OperationCanceledException
      }
      assertTrue("cancelled provider query must propagate OperationCanceledException", cancelledAtCaller)
      assertTrue("CancellationSignal must reach the provider's actual work", slowCancelled.isFile)
    } finally {
      cancellation.cancel()
      queryExecutor.shutdownNow()
      queryExecutor.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS)
    }

    // Cursor notification URIs must cross with the paged Cursor metadata, and child notifyChange
    // must reach the caller-side cursor observer through the reverse Binder callback.
    val notifyCursorUri = uri.buildUpon().appendPath("notifycursor").build()
    val notifyCursor = ctx.contentResolver.query(notifyCursorUri, null, null, null, null)
    assertNotNull("remote cursor with notification URI must be returned", notifyCursor)
    assertEquals("cursor notification URI must be preserved", notifyCursorUri, notifyCursor!!.notificationUri)
    val cursorChanged = java.util.concurrent.CountDownLatch(1)
    val cursorObserver = object : android.database.ContentObserver(null) {
      override fun onChange(selfChange: Boolean, changed: Uri?) {
        cursorChanged.countDown()
      }
    }
    notifyCursor.registerContentObserver(cursorObserver)
    val descendantUri = notifyCursorUri.buildUpon().appendPath("changed").build()
    val notifyCursorExtras = Bundle().apply {
      putString("uri", descendantUri.toString())
      putInt("flags", android.content.ContentResolver.NOTIFY_INSERT)
    }
    try {
      ctx.contentResolver.call(uri, "notify", null, notifyCursorExtras)
      assertTrue("child notification must trigger the caller-side remote cursor observer",
        cursorChanged.await(5, java.util.concurrent.TimeUnit.SECONDS))
    } finally {
      notifyCursor.unregisterContentObserver(cursorObserver)
      notifyCursor.close()
    }

    // Two authorities can resolve to the same child provider. Binder CALL must retain
    // the requested alias instead of substituting the first manifest authority.
    val alias = "${ctx.packageName}.otherprocess.alias"
    assertNotNull("secondary authority alias must be registered", ctx.packageManager.resolveContentProvider(alias, 0))
    val aliasReply = ctx.contentResolver.call(Uri.parse("content://$alias"), "alias-ping", null, null)
    assertNotNull("alias call must be routed to the child", aliasReply)
    assertEquals("alias authority must survive the remote Binder round-trip", alias, aliasReply!!.getString("authority"))
    assertEquals("alias and primary authority must share child PID", identity[1].toInt(), aliasReply.getInt("pid"))

    // Typed assets traverse a ParcelFileDescriptor, not a byte array in a Binder reply.
    val typedOpts = android.os.Bundle().apply { putString("tag", "child") }
    ctx.contentResolver.openTypedAssetFileDescriptor(uri, "text/plain", typedOpts).use { asset ->
      assertNotNull("text/plain typed asset must reach child provider", asset)
      assertEquals("typed-asset:text/plain:child",
        asset!!.createInputStream().bufferedReader().use { it.readText() })
    }
    var rejectedMime = false
    try {
      ctx.contentResolver.openTypedAssetFileDescriptor(uri, "image/png", null)?.close()
    } catch (e: java.io.FileNotFoundException) {
      rejectedMime = true
    }
    assertTrue("unsupported typed-asset MIME must fail with FileNotFoundException", rejectedMime)

    // openFile must transfer a file-backed descriptor in bounded chunks, preserve the requested mode, and avoid Binder-sized payloads.
    val client = ctx.contentResolver.acquireContentProviderClient(uri)
      ?: throw AssertionError("provider client must be available for direct openAssetFile calls")
    client.use { providerClient ->
      val largeUri = uri.buildUpon().appendPath("large").build()
      val largeAsset = providerClient.openAssetFile(largeUri, "r")
      assertNotNull("openAssetFile must return a remote descriptor", largeAsset)
      android.os.ParcelFileDescriptor.AutoCloseInputStream(largeAsset!!.parcelFileDescriptor).use { input ->
        val buffer = ByteArray(8192)
        var total = 0
        var firstByte = -1
        var lastByte = -1
        while (true) {
          val count = input.read(buffer)
          if (count < 0) break
          if (total == 0 && count > 0) firstByte = buffer[0].toInt() and 0xff
          if (count > 0) lastByte = buffer[count - 1].toInt() and 0xff
          total += count
        }
        assertEquals("large remote file must stream completely", 2 * 1024 * 1024, total)
        assertEquals("large file first byte must be preserved", 0, firstByte)
        assertEquals("large file last byte must be preserved", ((2 * 1024 * 1024 - 1) % 251), lastByte)
      }

      // The ContentProviderClient path reaches the bridge's OPEN transaction and preserves write mode.
      val writeUri = uri.buildUpon().appendPath("write").build()
      val writeAsset = providerClient.openAssetFile(writeUri, "rwt")
      assertNotNull("rwt openAssetFile must return a writable remote descriptor", writeAsset)
      android.os.ParcelFileDescriptor.AutoCloseOutputStream(writeAsset!!.parcelFileDescriptor).use { output ->
        output.write("rewritten".toByteArray(Charsets.UTF_8))
      }
      val readBack = providerClient.openAssetFile(writeUri, "r")
      assertNotNull("written remote file must be readable", readBack)
      readBack!!.createInputStream().bufferedReader().use { reader ->
        assertEquals("rewritten", reader.readText())
      }
      readBack.close()

      // openAssetFile must retain a non-zero start offset and declared length.
      val sliceUri = uri.buildUpon().appendPath("slice").build()
      val sliceAsset = providerClient.openAssetFile(sliceUri, "r")
      assertNotNull("openAssetFile must return a remote AssetFileDescriptor", sliceAsset)
      assertEquals(5L, sliceAsset!!.startOffset)
      assertEquals(9L, sliceAsset.length)
      assertEquals("56789ABCD", sliceAsset.createInputStream().bufferedReader().use { it.readText() })
      sliceAsset.close()
    }
    fun endpointIdentity(): String {
      val root = Path.of(System.getProperty("apksim.cacheRoot"))
        .resolve("work").resolve("provider-endpoints").resolve(slot)
      val store = Class.forName("dev.apksim.LocalProviderEndpointStore")
      val endpoints = store.getMethod("read", Path::class.java, String::class.java, String::class.java)
        .invoke(null, root, ctx.packageName, "${ctx.packageName}:other") as Map<*, *>
      val endpoint = endpoints[authority] ?: throw AssertionError("provider endpoint manifest lost $authority")
      return "${endpoint.javaClass.getMethod("endpoint").invoke(endpoint)}#${endpoint.javaClass.getMethod("handle").invoke(endpoint)}"
    }
    val firstEndpoint = endpointIdentity()
    assertEquals(2, identity.size)
    assertEquals("vnd.android.cursor.item/vnd.apksim.process", ctx.contentResolver.getType(uri))
    ctx.contentResolver.query(uri, arrayOf("value", "pid", "process"), null, null, null).use { cursor ->
      assertNotNull(cursor)
      assertTrue("secondary provider query must return its row", cursor!!.moveToFirst())
      assertEquals("ready", cursor.getString(0))
      assertEquals(identity[1].toInt(), cursor.getInt(1))
      assertEquals("${ctx.packageName}:other", cursor.getString(2))
    }
    val inserted = ContentValues().apply { put("value", "inserted") }
    assertEquals(uri.buildUpon().appendPath("1").build(), ctx.contentResolver.insert(uri, inserted))
    ctx.contentResolver.query(uri, arrayOf("value"), null, null, null).use { cursor ->
      assertTrue(cursor!!.moveToFirst())
      assertEquals("inserted", cursor.getString(0))
    }
    val updated = ContentValues().apply { put("value", "updated") }
    assertEquals(1, ctx.contentResolver.update(uri, updated, null, null))
    ctx.contentResolver.query(uri, arrayOf("value"), null, null, null).use { cursor ->
      assertTrue(cursor!!.moveToFirst())
      assertEquals("updated", cursor.getString(0))
    }
    assertEquals(1, ctx.contentResolver.delete(uri, null, null))
    ctx.contentResolver.query(uri, arrayOf("value"), null, null, null).use { cursor ->
      assertFalse(cursor!!.moveToFirst())
    }

    // bulkInsert is part of the public ContentResolver contract and must cross the same-APK
    // Binder bridge without silently falling back to a zero-row result.
    val bulk = arrayOf(
      ContentValues().apply { put("value", "bulk-first") },
      ContentValues().apply { put("value", "bulk-second") },
    )
    assertEquals(2, ctx.contentResolver.bulkInsert(uri, bulk))
    ctx.contentResolver.query(uri, arrayOf("value"), null, null, null).use { cursor ->
      assertNotNull(cursor)
      assertTrue(cursor!!.moveToFirst())
      assertEquals("bulk-second", cursor.getString(0))
    }

    // applyBatch must preserve operation order and return each ContentProviderResult over Binder.
    val batch = arrayListOf(
      ContentProviderOperation.newInsert(uri).withValue("value", "batch-first").build(),
      ContentProviderOperation.newInsert(uri).withValue("value", "batch-second").build(),
    )
    val batchResults = ctx.contentResolver.applyBatch(authority, batch)
    assertEquals(2, batchResults.size)
    assertEquals(uri.buildUpon().appendPath("1").build(), batchResults[0].uri)
    assertEquals(uri.buildUpon().appendPath("1").build(), batchResults[1].uri)
    ctx.contentResolver.query(uri, arrayOf("value"), null, null, null).use { cursor ->
      assertTrue(cursor!!.moveToFirst())
      assertEquals("batch-second", cursor.getString(0))
    }
    // Invalid mixed-authority batches must be rejected before the first write reaches
    // the child process. A partial execution here would corrupt the provider's state.
    val foreign = Uri.parse("content://${ctx.packageName}.lifecycle/items")
    val invalidBatch = arrayListOf(
      ContentProviderOperation.newInsert(uri).withValue("value", "should-not-write").build(),
      ContentProviderOperation.newInsert(foreign).withValue("value", "foreign").build(),
    )
    var rejectedMixedAuthority = false
    try {
      ctx.contentResolver.applyBatch(authority, invalidBatch)
    } catch (e: IllegalArgumentException) {
      rejectedMixedAuthority = true
    }
    assertTrue("a batch spanning two authorities must be rejected", rejectedMixedAuthority)
    ctx.contentResolver.query(uri, arrayOf("value"), null, null, null).use { cursor ->
      assertTrue(cursor!!.moveToFirst())
      assertEquals("batch-second", cursor.getString(0))
    }

    // Even when every operation agrees on a *different* authority, the selected
    // provider proxy must refuse to forward the batch to the wrong provider.
    val allForeign = arrayListOf(
      ContentProviderOperation.newInsert(foreign).withValue("value", "misrouted").build(),
    )
    var rejectedWrongRoute = false
    try {
      ctx.contentResolver.applyBatch(authority, allForeign)
    } catch (e: IllegalArgumentException) {
      rejectedWrongRoute = true
    }
    assertTrue("a batch must not target a different provider than the selected authority", rejectedWrongRoute)
    ctx.contentResolver.query(uri, arrayOf("value"), null, null, null).use { cursor ->
      assertTrue(cursor!!.moveToFirst())
      assertEquals("batch-second", cursor.getString(0))
    }

    assertTrue("provider must run in a distinct OS process", identity[1].toLong() != android.os.Process.myPid().toLong())
    assertFalse("OtherProcessProvider.onCreate must never run in the main JVM", OtherProcessProvider.created)

    // A second call reuses the ready child process rather than launching another generation.
    assertNotNull(ctx.contentResolver.call(uri, "ping", null, null))
    val firstPid = identity[1].toLong()
    assertEquals("a healthy child must be reused", firstPid,
      marker.readText().trim().split("|")[1].toLong())

    // Cursor results are fetched in bounded windows, not materialized into one Binder reply.
    val pagedUri = uri.buildUpon().appendPath("paged").build()
    val cursorClosed = ctx.filesDir.resolve("other-process-cursor-closed")
    cursorClosed.delete()
    val paged = ctx.contentResolver.query(pagedUri, null, null, null, null)
    assertNotNull("paged remote query must return a cursor", paged)
    assertEquals("cursor count must be available without downloading every row", 257, paged!!.count)
    assertEquals(listOf("index", "label", "nullable", "payload", "ratio"), paged.columnNames.toList())
    assertEquals("preserved", paged.extras.getString("cursor-extra"))
    assertTrue("first page must load", paged.moveToPosition(0))
    assertEquals("row-0", paged.getString(1))
    assertTrue("last row of first page must load", paged.moveToPosition(31))
    assertEquals(31, paged.getInt(0))
    assertTrue("first row of second page must load", paged.moveToPosition(32))
    assertEquals("row-32", paged.getString(1))
    assertTrue("random access must load the appropriate page", paged.moveToPosition(200))
    assertEquals(200, paged.getInt(0))
    assertTrue("null cell must remain null across the page protocol", paged.isNull(2))
    assertEquals(android.database.Cursor.FIELD_TYPE_NULL, paged.getType(2))
    assertTrue("last page must be readable", paged.moveToPosition(256))
    assertTrue("blob cell must retain its bytes", paged.getBlob(3).contentEquals(byteArrayOf(0, 1, 2)))
    assertEquals(25.6, paged.getDouble(4), 0.0001)
    assertFalse("move past the declared count must fail", paged.moveToPosition(257))
    assertFalse("remote cursor must remain open until caller closes it", cursorClosed.isFile)
    paged.close()
    assertTrue("closing the client cursor must release the provider-side cursor", cursorClosed.isFile)

    // Keep one remote Cursor open across child death. Its handle belongs to the old Binder
    // generation; closing it later must not acquire/restart a provider just to release a stale token.
    val staleCursor = ctx.contentResolver.query(pagedUri, null, null, null, null)
    assertNotNull("cursor must be created before the child exits", staleCursor)

    // An already-open descriptor belongs to the caller after Binder transfer and must survive
    // provider child death without reacquiring or restarting that provider.
    val retainedFileUri = uri.buildUpon().appendPath("large").build()
    val retainedProviderClient = ctx.contentResolver.acquireContentProviderClient(uri)
      ?: throw AssertionError("provider client must be available before child death")
    val retainedFileDescriptor = retainedProviderClient.openFile(retainedFileUri, "r")
    // Keep the provider client lease until after the child is deliberately killed. Closing the
    // last client here can release the child before the death-lifetime assertion starts.
    assertNotNull("remote file descriptor must be opened before child death", retainedFileDescriptor)

    val restartedNotification = uri.buildUpon().appendPath("after-restart").build()
    val restartedNotificationLatch = java.util.concurrent.CountDownLatch(1)
    val restartedObserver = object : android.database.ContentObserver(null) {
      override fun onChange(selfChange: Boolean, changed: Uri?) {
        if (changed == restartedNotification) restartedNotificationLatch.countDown()
      }
    }
    ctx.contentResolver.registerContentObserver(uri, true, restartedObserver)
    try {
      // Kill the real child JVM. The next resolver acquisition must observe the dead generation,
      // launch a replacement, and use its new endpoint key even if the OS reuses the old port.
      val firstProcess = ProcessHandle.of(firstPid).orElseThrow()
      firstProcess.destroyForcibly()
      firstProcess.onExit().get(10, java.util.concurrent.TimeUnit.SECONDS)
      android.os.ParcelFileDescriptor.AutoCloseInputStream(retainedFileDescriptor).use { input ->
        val bytes = input.readBytes()
        assertEquals("open descriptor remains readable after provider process death", 2 * 1024 * 1024, bytes.size)
        assertEquals("retained descriptor preserves first byte", 0, bytes.first().toInt() and 0xff)
        assertEquals("retained descriptor preserves last byte",
          ((2 * 1024 * 1024 - 1) % 251), bytes.last().toInt() and 0xff)
      }
      assertFalse("reading an already-open descriptor must not restart the dead child",
        ProcessHandle.of(firstPid).orElseThrow().isAlive)
      retainedProviderClient.close()
      val recovered = ctx.contentResolver.call(uri, "ping", null, null)
      assertNotNull("provider request must recover after the child process exits", recovered)
      val restartNotifyExtras = Bundle().apply { putString("uri", restartedNotification.toString()) }
      ctx.contentResolver.call(uri, "notify", null, restartNotifyExtras)
      assertTrue("observer re-registers after provider child restart", restartedNotificationLatch.await(5, java.util.concurrent.TimeUnit.SECONDS))
    val replacement = marker.readText().trim().split("|")
    assertEquals("replacement provider must keep the declared process name", "${ctx.packageName}:other", replacement[0])
    assertNotEquals("replacement child must publish a fresh Binder endpoint generation",
      firstEndpoint, endpointIdentity())
    assertEquals("recovered Binder reply must come from the replacement child",
      replacement[1].toInt(), recovered!!.getInt("pid"))
    val replacementPid = replacement[1].toLong()
    staleCursor!!.close()
    assertTrue(
      "closing a cursor tied to a dead Binder generation must not start another child",
      ProcessHandle.of(replacementPid).orElseThrow().isAlive,
    )
    assertEquals("stale cursor close must not replace the recovered provider generation",
      replacementPid, marker.readText().trim().split("|")[1].toLong())
      assertFalse("restarted provider must still stay out of the main JVM", OtherProcessProvider.created)
    } finally {
      ctx.contentResolver.unregisterContentObserver(restartedObserver)
    }
  }
}
