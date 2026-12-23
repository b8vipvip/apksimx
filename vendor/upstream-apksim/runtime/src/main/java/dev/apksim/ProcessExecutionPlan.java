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
  public record Component(String kind, String className, String declaredProcess) {
    public Component {
      if (kind == null || kind.isBlank()) throw new IllegalArgumentException("kind must not be blank");
      if (className == null || className.isBlank()) throw new IllegalArgumentException("className must not be blank");
    }
  }

  private final String packageName;
  private final String mainProcess;
  private final List<Component> components;
  private final Map<String, List<Component>> byProcess;

  public ProcessExecutionPlan(String packageName, String applicationProcess, List<Component> components) {
    if (packageName == null || packageName.isBlank()) {
      throw new IllegalArgumentException("packageName must not be blank");
    }
    this.packageName = packageName;
    this.mainProcess = normalize(packageName, applicationProcess);
    List<Component> copy = List.copyOf(components == null ? List.of() : components);
    Map<String, List<Component>> grouped = new LinkedHashMap<>();
    grouped.put(mainProcess, new ArrayList<>());
    for (Component component : copy) {
      String process = normalize(packageName,
          component.declaredProcess() == null || component.declaredProcess().isBlank()
              ? mainProcess : component.declaredProcess());
      grouped.computeIfAbsent(process, ignored -> new ArrayList<>()).add(component);
    }
    Map<String, List<Component>> immutable = new LinkedHashMap<>();
    grouped.forEach((name, entries) -> immutable.put(name, List.copyOf(entries)));
    this.components = copy;
    this.byProcess = Collections.unmodifiableMap(immutable);
  }

  public String packageName() { return packageName; }
  public String mainProcess() { return mainProcess; }
  public List<Component> components() { return components; }
  public Set<String> processNames() { return Collections.unmodifiableSet(new LinkedHashSet<>(byProcess.keySet())); }
  public List<Component> componentsFor(String processName) {
    return byProcess.getOrDefault(normalize(packageName, processName), List.of());
  }

  private static String normalize(String pkg, String process) {
    if (process == null || process.isBlank()) return pkg;
    String value = process.trim();
    return value.startsWith(":") ? pkg + value : value;
  }
}
