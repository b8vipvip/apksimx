package dev.apksim;

import static org.robolectric.util.reflector.Reflector.reflector;

import android.content.pm.ApplicationInfo;
import android.content.pm.ComponentInfo;
import android.content.pm.PackageParser;
import android.content.pm.ProviderInfo;
import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.util.reflector.Direct;
import org.robolectric.util.reflector.ForType;

/**
 * An app launched as a set of splits (Splits): the package Robolectric parses from the base APK gets its splits, as
 * PackageManagerService records a package installed with several APKs. ApplicationInfo.splitSourceDirs is what
 * LoadedApk hands ResourcesManager, which then adds each split's resource table to the app's AssetManager after the
 * base's (through apksim's copy of CppApkAssets), and splitNames is what the app reads (Play's split checks,
 * Context.createContextForSplit). Every other parse (a single APK, a test APK, a peer) is the framework's own.
 */
@Implements(value = PackageParser.class, isInAndroidSdk = false)
public class ShadowSimPackageParser {
  @RealObject private PackageParser real;

  @Implementation
  protected PackageParser.Package parsePackage(File packageFile, int flags) throws PackageParser.PackageParserException {
    PackageParser.Package pkg = reflector(Parser.class, real).parsePackage(packageFile, flags);
    boolean launchApk = isLaunchApk(packageFile);
    if (pkg != null) addInstalled(pkg, launchApk ? System.getProperty("apksim.processName") : null, launchApk);
    if (pkg != null) addSplits(pkg, packageFile);
    if (pkg != null) addNativeLibraryDir(pkg, packageFile);
    return pkg;
  }

  /**
   * What PackageManagerService fills in when it installs a parsed package, here before anything makes a copy of it:
   * the process names (the parser leaves the application's null without an {@code android:process}, and with it those of
   * the components that name none) and FLAG_INSTALLED. Robolectric sets them on the ApplicationInfo it registers with
   * the package manager, which is the app's own object unless the framework had a reason to copy it: with
   * {@code <meta-data>} on the application, the app's getApplicationInfo() had neither (issue 896).
   */
  private static void addInstalled(PackageParser.Package pkg, String runtimeProcessName, boolean launchApk) {
    ApplicationInfo app = pkg.applicationInfo;
    if (app == null) return;
    app.flags |= ApplicationInfo.FLAG_INSTALLED;
    String declaredAppProcess = app.processName == null || app.processName.isBlank()
        ? pkg.packageName : app.processName;
    if (app.processName == null || app.processName.isBlank()) app.processName = declaredAppProcess;
    List<ComponentInfo> components = new ArrayList<>();
    for (PackageParser.Activity a : pkg.activities) components.add(a.info);
    for (PackageParser.Activity r : pkg.receivers) components.add(r.info);
    for (PackageParser.Service s : pkg.services) components.add(s.info);
    for (PackageParser.Provider p : pkg.providers) components.add(p.info);
    if (launchApk) {
      List<ProviderInfo> providers = new ArrayList<>();
      for (PackageParser.Provider provider : pkg.providers) providers.add(provider.info);
      AppInfo.publishProviderRouteRegistry(
          ProviderRouteRegistry.fromProviderInfos(app.packageName, declaredAppProcess, providers));
    }
    applyProcessIdentity(app, components, runtimeProcessName);
  }

  /**
   * Keep each component's manifest-assigned process, then expose the JVM's actual process on its
   * ApplicationInfo. A multiprocess provider is local to every app process that loads this APK.
   */
  static void applyProcessIdentity(
      ApplicationInfo app, List<? extends ComponentInfo> components, String runtimeProcessName) {
    if (app == null) return;
    String declaredAppProcess = app.processName == null || app.processName.isBlank()
        ? app.packageName : app.processName;
    if (declaredAppProcess == null || declaredAppProcess.isBlank()) {
      throw new IllegalArgumentException("application package/process identity is missing");
    }
    for (ComponentInfo component : components) {
      if (component.processName == null || component.processName.isBlank()) {
        component.processName = declaredAppProcess;
      }
    }
    if (runtimeProcessName == null || runtimeProcessName.isBlank()) return;
    for (ComponentInfo component : components) {
      if (component instanceof ProviderInfo provider && provider.multiprocess) {
        provider.processName = runtimeProcessName;
      }
    }
    app.processName = runtimeProcessName;
  }

  /**
   * The app's own package (not a test APK's or a peer's) gets ApplicationInfo.nativeLibraryDir, the folder its
   * libraries are extracted to. Robolectric leaves it null; SoLoader (React Native) makes a File of it in
   * Application.onCreate and threw a NullPointerException.
   */
  private static boolean isLaunchApk(File packageFile) {
    String apk = System.getProperty("apksim.apk");
    return apk != null && Path.of(packageFile.getPath()).toAbsolutePath().normalize()
        .equals(Path.of(apk).toAbsolutePath().normalize());
  }

  private static void addNativeLibraryDir(PackageParser.Package pkg, File packageFile) {
    String apk = System.getProperty("apksim.apk");
    if (pkg.applicationInfo == null || apk == null) return;
    // The launch's APK (a set's base: Splits); the path Robolectric parses is the one apksim.apk names.
    if (!Path.of(packageFile.getPath()).toAbsolutePath().normalize().equals(Path.of(apk).toAbsolutePath().normalize())) return;
    try {
      Timing.detail("native-lib-dir");
      String dir = ElfLoader.libraryDir().toString();
      Timing.detail("native-lib-dir-done");
      pkg.applicationInfo.nativeLibraryDir = dir;
      pkg.applicationInfo.nativeLibraryRootDir = dir;
    } catch (java.io.IOException e) {
      System.err.println("[apksim] native libraries not extracted: " + e);
    }
  }

  private static void addSplits(PackageParser.Package pkg, File packageFile) {
    Splits.Apks set = Splits.current();
    if (set == null || set.splits().isEmpty() || !Path.of(packageFile.getPath()).equals(set.base())) return;
    List<Path> paths = set.splits();
    int n = paths.size();
    String[] names = set.names().toArray(new String[0]);
    String[] codePaths = new String[n];
    for (int i = 0; i < n; i++) codePaths[i] = paths.get(i).toString();
    pkg.splitNames = names;
    pkg.splitCodePaths = codePaths;
    pkg.splitFlags = new int[n];
    pkg.splitPrivateFlags = new int[n];
    pkg.splitRevisionCodes = new int[n];
    if (pkg.applicationInfo != null) {
      pkg.applicationInfo.splitNames = names.clone();
      pkg.applicationInfo.splitSourceDirs = codePaths.clone();
      pkg.applicationInfo.splitPublicSourceDirs = codePaths.clone();
    }
  }

  @ForType(PackageParser.class)
  interface Parser {
    @Direct
    PackageParser.Package parsePackage(File packageFile, int flags) throws PackageParser.PackageParserException;
  }
}
