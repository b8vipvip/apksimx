package dev.apksim.composeapp

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.nio.file.Files
import java.nio.file.Path
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Runtime grants are device-slot state and must survive a process restart, unlike per-process UI state. */
@RunWith(AndroidJUnit4::class)
class RuntimePermissionStoreTest {
  private val store = Class.forName("dev.apksim.RuntimePermissionStore")
  private val save = store.getDeclaredMethod("save", Path::class.java, String::class.java, Set::class.java)
    .apply { isAccessible = true }
  private val load = store.getDeclaredMethod("load", Path::class.java, String::class.java, Set::class.java)
    .apply { isAccessible = true }

  @Test
  fun grantsAreSavedAndFilteredAgainstTheCurrentManifestClassification() {
    val dir = Files.createTempDirectory("apksim-permission-store")
    try {
      save.invoke(null, dir, "com.example.app", setOf("android.permission.CAMERA", "android.permission.READ_CONTACTS"))
      @Suppress("UNCHECKED_CAST")
      val restored = load.invoke(
        null, dir, "com.example.app",
        setOf("android.permission.CAMERA", "android.permission.READ_CONTACTS", "android.permission.POST_NOTIFICATIONS"),
      ) as Set<String>
      assertEquals(setOf("android.permission.CAMERA", "android.permission.READ_CONTACTS"), restored)
    } finally {
      dir.toFile().deleteRecursively()
    }
  }

  @Test
  fun grantsAreNotReusedForAnotherInstalledPackage() {
    val dir = Files.createTempDirectory("apksim-permission-package")
    try {
      save.invoke(null, dir, "com.example.first", setOf("android.permission.CAMERA"))
      @Suppress("UNCHECKED_CAST")
      val restored = load.invoke(null, dir, "com.example.second", setOf("android.permission.CAMERA")) as Set<String>
      assertTrue(restored.isEmpty())
    } finally {
      dir.toFile().deleteRecursively()
    }
  }

  @Test
  fun slotGrantsAreRestoredBeforeApplicationStartupPermissionChecks() {
    val app = ApplicationProvider.getApplicationContext<Application>()
    val dir = Files.createTempDirectory("apksim-permission-before-oncreate")
    val slotDevice = Class.forName("dev.apksim.SlotDevice")
    val slotDir = slotDevice.getDeclaredField("dir").apply { isAccessible = true }
    val previous = slotDir.get(null)
    try {
      slotDir.set(null, dir)
      save.invoke(null, dir, app.packageName, setOf(Manifest.permission.CAMERA, Manifest.permission.READ_CALENDAR))

      val installState = Class.forName("dev.apksim.InstallState")
      installState.getDeclaredMethod("grantInstallPermissions", Application::class.java)
        .apply { isAccessible = true }.invoke(null, app)

      assertEquals(PackageManager.PERMISSION_GRANTED, app.checkSelfPermission(Manifest.permission.CAMERA))
      @Suppress("UNCHECKED_CAST")
      val pruned = load.invoke(
        null, dir, app.packageName, setOf(Manifest.permission.CAMERA, Manifest.permission.READ_CALENDAR),
      ) as Set<String>
      assertEquals(setOf(Manifest.permission.CAMERA), pruned)
    } finally {
      val permissions = Class.forName("dev.apksim.Permissions")
      val instance = permissions.getDeclaredConstructor(Application::class.java)
        .apply { isAccessible = true }.newInstance(app)
      permissions.getDeclaredMethod("run", Array<String>::class.java).apply { isAccessible = true }
        .invoke(instance, arrayOf("permission", "revoke", "CAMERA"))
      slotDir.set(null, previous)
      dir.toFile().deleteRecursively()
    }
  }

  @Test
  fun explicitDenyPolicyOverridesButDoesNotEraseSavedGrants() {
    val app = ApplicationProvider.getApplicationContext<Application>()
    val dir = Files.createTempDirectory("apksim-permission-deny-policy")
    val slotDevice = Class.forName("dev.apksim.SlotDevice")
    val slotDir = slotDevice.getDeclaredField("dir").apply { isAccessible = true }
    val previousDir = slotDir.get(null)
    val previousPolicy = System.getProperty("apksim.permissions")
    try {
      slotDir.set(null, dir)
      System.setProperty("apksim.permissions", "deny")
      val permissions = Class.forName("dev.apksim.Permissions")
      val instance = permissions.getDeclaredConstructor(Application::class.java)
        .apply { isAccessible = true }.newInstance(app)
      permissions.getDeclaredMethod("run", Array<String>::class.java).apply { isAccessible = true }
        .invoke(instance, arrayOf("permission", "revoke", "CAMERA"))
      save.invoke(null, dir, app.packageName, setOf(Manifest.permission.CAMERA))
      Class.forName("dev.apksim.InstallState")
        .getDeclaredMethod("grantInstallPermissions", Application::class.java)
        .apply { isAccessible = true }.invoke(null, app)
      assertEquals(PackageManager.PERMISSION_DENIED, app.checkSelfPermission(Manifest.permission.CAMERA))

      @Suppress("UNCHECKED_CAST")
      val stillSaved = load.invoke(null, dir, app.packageName, setOf(Manifest.permission.CAMERA)) as Set<String>
      assertEquals(setOf(Manifest.permission.CAMERA), stillSaved)
    } finally {
      if (previousPolicy == null) System.clearProperty("apksim.permissions")
      else System.setProperty("apksim.permissions", previousPolicy)
      slotDir.set(null, previousDir)
      dir.toFile().deleteRecursively()
    }
  }

  @Test
  fun corruptOrOversizedStateFailsClosed() {
    val dir = Files.createTempDirectory("apksim-permission-corrupt")
    val file = dir.resolve("runtime-permissions.properties")
    try {
      Files.writeString(file, "package=com.example.app\ngranted=android.permission.CAMERA\\u12ZZ\n")
      @Suppress("UNCHECKED_CAST")
      val corrupt = load.invoke(null, dir, "com.example.app", setOf("android.permission.CAMERA")) as Set<String>
      assertTrue(corrupt.isEmpty())

      Files.writeString(file, "x".repeat(70 * 1024))
      @Suppress("UNCHECKED_CAST")
      val oversized = load.invoke(null, dir, "com.example.app", setOf("android.permission.CAMERA")) as Set<String>
      assertTrue(oversized.isEmpty())
    } finally {
      dir.toFile().deleteRecursively()
    }
  }

  @Test
  fun symbolicLinkStateIsNotReadOrOverwritten() {
    val dir = Files.createTempDirectory("apksim-permission-symlink")
    val target = Files.createTempFile("apksim-permission-target", ".properties")
    try {
      Files.writeString(target, "package=com.example.app\ngranted=android.permission.CAMERA\n")
      Files.createSymbolicLink(dir.resolve("runtime-permissions.properties"), target)
      @Suppress("UNCHECKED_CAST")
      val restored = load.invoke(null, dir, "com.example.app", setOf("android.permission.CAMERA")) as Set<String>
      assertTrue(restored.isEmpty())
      try {
        save.invoke(null, dir, "com.example.app", setOf("android.permission.CAMERA"))
        throw AssertionError("store must not overwrite a symlink")
      } catch (e: java.lang.reflect.InvocationTargetException) {
        assertTrue(e.cause is java.io.IOException)
      }
    } finally {
      dir.toFile().deleteRecursively()
      Files.deleteIfExists(target)
    }
  }

  @Test
  fun permissionGrantRevokeAndResetCommandsUpdateTheSlotStore() {
    val app = ApplicationProvider.getApplicationContext<Application>()
    val dir = Files.createTempDirectory("apksim-permission-commands")
    val slotDevice = Class.forName("dev.apksim.SlotDevice")
    val slotDir = slotDevice.getDeclaredField("dir").apply { isAccessible = true }
    val previousDir = slotDir.get(null)
    val previousPolicy = System.getProperty("apksim.permissions")
    try {
      slotDir.set(null, dir)
      System.setProperty("apksim.permissions", "ask")
      val permissions = Class.forName("dev.apksim.Permissions")
      val instance = permissions.getDeclaredConstructor(Application::class.java)
        .apply { isAccessible = true }.newInstance(app)
      val run = permissions.getDeclaredMethod("run", Array<String>::class.java).apply { isAccessible = true }

      assertEquals("ok", run.invoke(instance, arrayOf("permission", "grant", "CAMERA")))
      @Suppress("UNCHECKED_CAST")
      val granted = load.invoke(null, dir, app.packageName, setOf(Manifest.permission.CAMERA)) as Set<String>
      assertEquals(setOf(Manifest.permission.CAMERA), granted)

      assertEquals("ok", run.invoke(instance, arrayOf("permission", "revoke", "CAMERA")))
      @Suppress("UNCHECKED_CAST")
      val revoked = load.invoke(null, dir, app.packageName, setOf(Manifest.permission.CAMERA)) as Set<String>
      assertTrue(revoked.isEmpty())

      assertEquals("ok", run.invoke(instance, arrayOf("permission", "grant", "CAMERA")))
      assertEquals("ok", run.invoke(instance, arrayOf("permission", "reset")))
      @Suppress("UNCHECKED_CAST")
      val reset = load.invoke(null, dir, app.packageName, setOf(Manifest.permission.CAMERA)) as Set<String>
      assertTrue(reset.isEmpty())
    } finally {
      if (previousPolicy == null) System.clearProperty("apksim.permissions")
      else System.setProperty("apksim.permissions", previousPolicy)
      Shadows.shadowOf(app).denyPermissions(Manifest.permission.CAMERA)
      slotDir.set(null, previousDir)
      dir.toFile().deleteRecursively()
    }
  }
