package dev.apksim;

import android.content.pm.ProviderInfo;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Immutable authority-to-provider routing table derived from one installed APK manifest.
 *
 * <p>This class only describes routing and access metadata. It does not start processes,
 * grant permissions, or pretend that a provider is remotely reachable. A transport must
 * enforce the exported/permission fields before dispatching a request.
 */
public final class ProviderRouteRegistry {
  public record Route(
      String authority,
      String packageName,
      String className,
      String processName,
      boolean exported,
      String readPermission,
      String writePermission,
      boolean grantUriPermissions,
      boolean multiprocess) {
    public Route {
      requireText(authority, "authority");
      requireText(packageName, "packageName");
      requireText(className, "className");
      requireText(processName, "processName");
    }
  }

  private final String packageName;
  private final String mainProcess;
  private final Map<String, Route> byAuthority;

  private ProviderRouteRegistry(String packageName, String mainProcess, Map<String, Route> routes) {
    this.packageName = packageName;
    this.mainProcess = mainProcess;
    this.byAuthority = Collections.unmodifiableMap(new LinkedHashMap<>(routes));
  }

  public static ProviderRouteRegistry fromProviderInfos(
      String packageName, String applicationProcess, List<ProviderInfo> providers) {
    requireText(packageName, "packageName");
    String main = normalizeProcess(packageName, applicationProcess);
    Map<String, Route> routes = new LinkedHashMap<>();
    if (providers == null) return new ProviderRouteRegistry(packageName, main, routes);

    for (ProviderInfo info : providers) {
      if (info == null) continue;
      String rawAuthorities = info.authority;
      if (rawAuthorities == null || rawAuthorities.isBlank()) continue;
      String className = info.name;
      requireText(className, "provider class name");
      String processName = normalizeProcess(packageName,
          info.processName == null || info.processName.isBlank() ? main : info.processName);
      for (String raw : rawAuthorities.split(";")) {
        String authority = raw.trim();
        if (authority.isEmpty()) continue;
        Route route = new Route(authority, packageName, className, processName,
            info.exported, info.readPermission, info.writePermission,
            info.grantUriPermissions, info.multiprocess);
        Route previous = routes.putIfAbsent(authority, route);
        if (previous != null) {
          throw new IllegalArgumentException("duplicate ContentProvider authority '" + authority
              + "' declared by " + previous.className() + " and " + className);
        }
      }
    }
    return new ProviderRouteRegistry(packageName, main, routes);
  }

  public String packageName() { return packageName; }
  public String mainProcess() { return mainProcess; }
  public Map<String, Route> routes() { return byAuthority; }
  public Route find(String authority) {
    if (authority == null || authority.isBlank()) return null;
    return byAuthority.get(authority.trim());
  }

  public List<Route> routesForProcess(String processName) {
    String normalized = normalizeProcess(packageName, processName);
    List<Route> result = new ArrayList<>();
    for (Route route : byAuthority.values()) {
      // android:multiprocess providers are instantiated in each application process,
      // even though PackageParser's declared/default process remains the main process.
      if (route.multiprocess() || route.processName().equals(normalized)) result.add(route);
    }
    return List.copyOf(result);
  }

  static String normalizeProcess(String packageName, String processName) {
    requireText(packageName, "packageName");
    if (processName == null || processName.isBlank()) return packageName;
    String value = processName.trim();
    return value.startsWith(":") ? packageName + value : value;
  }

  private static void requireText(String value, String name) {
    if (value == null || value.isBlank()) throw new IllegalArgumentException(name + " must not be blank");
  }
}
