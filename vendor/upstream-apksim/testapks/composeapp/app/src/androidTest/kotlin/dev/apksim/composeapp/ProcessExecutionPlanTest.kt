package dev.apksim.composeapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Contract tests for APK component-to-process planning; this does not launch Android components. */
class ProcessExecutionPlanTest {
  @Test
  fun groupsDefaultAndNamedComponentsByNormalizedAndroidProcess() {
    val planType = Class.forName("dev.apksim.ProcessExecutionPlan")
    val componentType = Class.forName("dev.apksim.ProcessExecutionPlan\$Component")
    val componentCtor = componentType.getConstructor(String::class.java, String::class.java, String::class.java)
    val activity = componentCtor.newInstance("activity", "com.example.app.MainActivity", null)
    val provider = componentCtor.newInstance("provider", "com.example.app.RemoteProvider", ":remote")
    val service = componentCtor.newInstance("service", "com.example.app.SyncService", "com.example.shared")
    val components = listOf(activity, provider, service)
    val plan = planType.getConstructor(String::class.java, String::class.java, java.util.List::class.java)
      .newInstance("com.example.app", null, components)

    assertEquals("com.example.app", planType.getMethod("mainProcess").invoke(plan))
    @Suppress("UNCHECKED_CAST")
    val names = planType.getMethod("processNames").invoke(plan) as Set<String>
    assertEquals(setOf("com.example.app", "com.example.app:remote", "com.example.shared"), names)
    @Suppress("UNCHECKED_CAST")
    val remote = planType.getMethod("componentsFor", String::class.java)
      .invoke(plan, ":remote") as List<Any>
    assertEquals(listOf(provider), remote)
    @Suppress("UNCHECKED_CAST")
    val main = planType.getMethod("componentsFor", String::class.java)
      .invoke(plan, "com.example.app") as List<Any>
    assertEquals(listOf(activity), main)
    assertTrue(planType.getMethod("components").invoke(plan) is List<*>)
  }

  @Test
  fun expandsApplicationAndComponentColonNamesAgainstPackage() {
    val planType = Class.forName("dev.apksim.ProcessExecutionPlan")
    val componentType = Class.forName("dev.apksim.ProcessExecutionPlan\$Component")
    val component = componentType.getConstructor(String::class.java, String::class.java, String::class.java)
      .newInstance("service", "com.example.app.Worker", ":worker")
    val plan = planType.getConstructor(String::class.java, String::class.java, java.util.List::class.java)
      .newInstance("com.example.app", ":main", listOf(component))
    assertEquals("com.example.app:main", planType.getMethod("mainProcess").invoke(plan))
    @Suppress("UNCHECKED_CAST")
    val names = planType.getMethod("processNames").invoke(plan) as Set<String>
    assertEquals(setOf("com.example.app:main", "com.example.app:worker"), names)
  }
}
