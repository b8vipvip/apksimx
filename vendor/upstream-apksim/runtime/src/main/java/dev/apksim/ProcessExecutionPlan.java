package dev.apksim;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.LinkedHashSet;

/**
 * Immutable inventory of the Android processes declared by one APK.
 *
 * <p>This is planning metadata only. It does not start JVMs or claim that components have
 * been bootstrapped in their assigned process.
 */
public final class ProcessExecutionPlan {
  public record Component(String kind, String className, String declaredProcess, boolean isolatedProcess) {
    public Component(String kind, String className, String declaredProcess) {
      this(kind, className, declaredProcess, false);
    }

    public Component {
      if (kind == null || kind.isBlank()) throw new IllegalArgumentException("kind must not be blank");
      if (className == null || className.isBlank()) throw new IllegalArgumentException("className must not be blank");
      if (isolatedProcess && !"service".equals(kind)) {
        throw new IllegalArgumentException("isolatedProcess is supported only for services");
      }
    }
  }

  private final String packageName;
  private final String mainProcess;
  private final List<Component> components;
  private final List<Component> isolatedComponents;
  private final Map<String, List<Component>> byProcess;

  public ProcessExecutionPlan(String packageName, String applicationProcess, List<Component> components) {
    if (packageName == null || packageName.isBlank()) {
      throw new IllegalArgumentException("packageName must not be blank");
    }
    this.packageName = packageName;
    this.mainProcess = normalize(packageName, applicationProcess);
    List<Component> source = components == null ? List.of() : components;
    Map<String, Component> identities = new LinkedHashMap<>();
    for (Component component : source) {
      if (component == null) throw new IllegalArgumentException("component entries must not be null");
      String identity = component.kind() + "\\0" + component.className();
      Component previous = identities.putIfAbsent(identity, component);
      if (previous != null) {
        throw new IllegalArgumentException("duplicate manifest component: "
            + component.kind() + " " + component.className());
      }
    }
    List<Component> copy = List.copyOf(source);
    Map<String, List<Component>> grouped = new LinkedHashMap<>();
    List<Component> isolated = new ArrayList<>();
    grouped.put(mainProcess, new ArrayList<>());
    for (Component component : copy) {
      if (component.isolatedProcess()) {
        // Isolated services have a distinct UID and OS process. Never fold them into an ordinary app JVM.
        isolated.add(component);
        continue;
      }
      String process = normalize(packageName,
          component.declaredProcess() == null || component.declaredProcess().isBlank()
              ? mainProcess : component.declaredProcess());
      grouped.computeIfAbsent(process, ignored -> new ArrayList<>()).add(component);
    }
    Map<String, List<Component>> immutable = new LinkedHashMap<>();
    grouped.forEach((name, entries) -> immutable.put(name, List.copyOf(entries)));
    this.components = copy;
    this.isolatedComponents = List.copyOf(isolated);
    this.byProcess = Collections.unmodifiableMap(immutable);
  }

  public String packageName() { return packageName; }
  public String mainProcess() { return mainProcess; }
  public List<Component> components() { return components; }
  /** Components intentionally excluded from ordinary app-UID process groups. */
  public List<Component> isolatedComponents() { return isolatedComponents; }
  /** Fail closed when a caller attempts to launch an isolated service as a regular app process. */
  public void requireSupportedProcess(String processName) {
    String normalized = normalize(packageName, processName);
    List<String> unsupported = isolatedComponents.stream()
        .filter(component -> normalize(packageName,
            component.declaredProcess() == null || component.declaredProcess().isBlank()
                ? mainProcess : component.declaredProcess()).equals(normalized))
        .map(Component::className).toList();
    if (!unsupported.isEmpty()) {
      throw new UnsupportedOperationException("isolatedProcess services require a separate Android UID and are not supported: "
          + String.join(", ", unsupported));
    }
  }
  public Set<String> processNames() { return Collections.unmodifiableSet(new LinkedHashSet<>(byProcess.keySet())); }
  public List<Component> componentsFor(String processName) {
    return byProcess.getOrDefault(normalize(packageName, processName), List.of());
  }

  /** Components of one manifest kind assigned to a normalized Android process. */
  public List<Component> componentsOfKindForProcess(String kind, String processName) {
    if (kind == null || kind.isBlank()) throw new IllegalArgumentException("component kind must not be blank");
    return componentsFor(processName).stream().filter(component -> component.kind().equals(kind)).toList();
  }

  /**
   * Return the normalized owning process for a manifest component. Isolated services are
   * intentionally rejected: their Android UID boundary cannot be represented by an ordinary
   * same-APK child JVM. Unknown component identities fail closed instead of defaulting to main.
   */
  public String processFor(String kind, String className) {
    if (kind == null || kind.isBlank() || className == null || className.isBlank()) {
      throw new IllegalArgumentException("component kind and class name are required");
    }
    for (Component component : components) {
      if (!component.kind().equals(kind) || !component.className().equals(className)) continue;
      if (component.isolatedProcess()) {
        throw new UnsupportedOperationException("isolatedProcess component requires a separate Android UID: " + className);
      }
      String declared = component.declaredProcess();
      return normalize(packageName, declared == null || declared.isBlank() ? mainProcess : declared);
    }
    throw new IllegalArgumentException("component is not declared by the APK: " + kind + " " + className);
  }

  /** Whether a manifest component belongs to the currently booted APK process. */
  public boolean belongsToProcess(String kind, String className, String currentProcess) {
    if (currentProcess == null || currentProcess.isBlank()) {
      throw new IllegalArgumentException("currentProcess must not be blank");
    }
    return processFor(kind, className).equals(normalize(packageName, currentProcess));
  }

  private static String normalize(String pkg, String process) {
    if (process == null || process.isBlank()) return pkg;
    String value = process.trim();
    return value.startsWith(":") ? pkg + value : value;
  }
}
