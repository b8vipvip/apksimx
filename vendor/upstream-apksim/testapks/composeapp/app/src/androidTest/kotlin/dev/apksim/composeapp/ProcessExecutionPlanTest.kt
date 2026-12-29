package dev.apksim.composeapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Contract tests for APK component-to-process planning; this does not launch Android components. */
class ProcessExecutionPlanTest {
  @Test
  fun rejectsDuplicateComponentIdentityInsteadOfChoosingAnArbitraryProcess() {
    val planType = Class.forName("dev.apksim.ProcessExecutionPlan")
    val componentType = Class.forName("dev.apksim.ProcessExecutionPlan\\$Component")
    val ctor = componentType.getConstructor(String::class.java, String::class.java, String::class.java)
    val first = ctor.newInstance("service", "com.example.app.SyncService", ":one")
    val duplicate = ctor.newInstance("service", "com.example.app.SyncService", ":two")
    val failure = try {
      planType.getConstructor(String::class.java, String::class.java, java.util.List::class.java)
        .newInstance("com.example.app", null, listOf(first, duplicate))
      throw AssertionError("duplicate component identity must be rejected")
    } catch (e: java.lang.reflect.InvocationTargetException) {
      e.targetException
    }
    assertTrue(failure is IllegalArgumentException)
    assertTrue(failure.message!!.contains("duplicate manifest component"))
    assertTrue(failure.message!!.contains("SyncService"))
  }

  @Test
  fun rejectsNullComponentEntriesWithAnActionableError() {
    val planType = Class.forName("dev.apksim.ProcessExecutionPlan")
    val failure = try {
      planType.getConstructor(String::class.java, String::class.java, java.util.List::class.java)
        .newInstance("com.example.app", null, listOf(null))
      throw AssertionError("null component entries must be rejected")
    } catch (e: java.lang.reflect.InvocationTargetException) {
      e.targetException
    }
    assertTrue(failure is IllegalArgumentException)
    assertTrue(failure.message!!.contains("must not be null"))
  }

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

  @Test
  fun resolvesComponentOwnerAndFailsClosedForUnknownOrIsolatedComponents() {
    val planType = Class.forName("dev.apksim.ProcessExecutionPlan")
    val componentType = Class.forName("dev.apksim.ProcessExecutionPlan\$Component")
    val ctor = componentType.getConstructor(String::class.java, String::class.java, String::class.java)
    val mainService = ctor.newInstance("service", "com.example.app.MainService", null)
    val remoteReceiver = ctor.newInstance("receiver", "com.example.app.RemoteReceiver", ":events")
    val plan = planType.getConstructor(String::class.java, String::class.java, java.util.List::class.java)
      .newInstance("com.example.app", null, listOf(mainService, remoteReceiver))
    val processFor = planType.getMethod("processFor", String::class.java, String::class.java)
    assertEquals("com.example.app", processFor.invoke(plan, "service", "com.example.app.MainService"))
    assertEquals("com.example.app:events", processFor.invoke(plan, "receiver", "com.example.app.RemoteReceiver"))
    val belongs = planType.getMethod("belongsToProcess", String::class.java, String::class.java, String::class.java)
    assertTrue(belongs.invoke(plan, "service", "com.example.app.MainService", "com.example.app") as Boolean)
    assertTrue(!(belongs.invoke(plan, "receiver", "com.example.app.RemoteReceiver", "com.example.app") as Boolean))
    assertTrue(belongs.invoke(plan, "receiver", "com.example.app.RemoteReceiver", ":events") as Boolean)
    @Suppress("UNCHECKED_CAST")
    val remoteReceivers = planType.getMethod("componentsOfKindForProcess", String::class.java, String::class.java)
      .invoke(plan, "receiver", ":events") as List<Any>
    assertEquals(listOf(remoteReceiver), remoteReceivers)
    @Suppress("UNCHECKED_CAST")
    val mainServices = planType.getMethod("componentsOfKindForProcess", String::class.java, String::class.java)
      .invoke(plan, "service", "com.example.app") as List<Any>
    assertEquals(listOf(mainService), mainServices)
    val unknown = try {
      processFor.invoke(plan, "service", "com.example.app.MissingService")
      throw AssertionError("unknown component must not silently map to the main process")
    } catch (e: java.lang.reflect.InvocationTargetException) { e.targetException }
    assertTrue(unknown is IllegalArgumentException)

    val isolatedCtor = componentType.getConstructor(
      String::class.java, String::class.java, String::class.java, Boolean::class.javaPrimitiveType,
    )
    val isolatedService = isolatedCtor.newInstance("service", "com.example.app.IsolatedService", null, true)
    val isolatedPlan = planType.getConstructor(String::class.java, String::class.java, java.util.List::class.java)
      .newInstance("com.example.app", null, listOf(isolatedService))
    val isolated = try {
      processFor.invoke(isolatedPlan, "service", "com.example.app.IsolatedService")
      throw AssertionError("isolated service must not be mapped to an ordinary app process")
    } catch (e: java.lang.reflect.InvocationTargetException) { e.targetException }
    assertTrue(isolated is UnsupportedOperationException)
  }

  @Test
  fun isolatedServicesAreNotGroupedIntoOrdinaryAppUidProcesses() {
    val planType = Class.forName("dev.apksim.ProcessExecutionPlan")
    val componentType = Class.forName("dev.apksim.ProcessExecutionPlan\$Component")
    val ordinaryCtor = componentType.getConstructor(String::class.java, String::class.java, String::class.java)
    val isolatedCtor = componentType.getConstructor(
      String::class.java, String::class.java, String::class.java, Boolean::class.javaPrimitiveType,
    )
    val activity = ordinaryCtor.newInstance("activity", "com.example.app.MainActivity", null)
    val isolated = isolatedCtor.newInstance("service", "com.example.app.SecretService", null, true)
    val plan = planType.getConstructor(String::class.java, String::class.java, java.util.List::class.java)
      .newInstance("com.example.app", null, listOf(activity, isolated))

    @Suppress("UNCHECKED_CAST")
    val names = planType.getMethod("processNames").invoke(plan) as Set<String>
    assertEquals(setOf("com.example.app"), names)
    @Suppress("UNCHECKED_CAST")
    val main = planType.getMethod("componentsFor", String::class.java)
      .invoke(plan, "com.example.app") as List<Any>
    assertEquals(listOf(activity), main)
    @Suppress("UNCHECKED_CAST")
    val isolatedComponents = planType.getMethod("isolatedComponents").invoke(plan) as List<Any>
    assertEquals(listOf(isolated), isolatedComponents)

    val requireSupported = planType.getMethod("requireSupportedProcess", String::class.java)
    val failure = try {
      requireSupported.invoke(plan, "com.example.app")
      throw AssertionError("isolated service was accepted as a regular app process")
    } catch (e: java.lang.reflect.InvocationTargetException) {
      e.targetException
    }
    assertTrue(failure is UnsupportedOperationException)
    assertTrue(failure.message!!.contains("SecretService"))
    assertTrue(failure.message!!.contains("separate Android UID"))
  }

  @Test
  fun isolatedServiceWithNamedProcessIsRejectedWithoutCreatingAProcessGroup() {
    val planType = Class.forName("dev.apksim.ProcessExecutionPlan")
    val componentType = Class.forName("dev.apksim.ProcessExecutionPlan\$Component")
    val isolatedCtor = componentType.getConstructor(
      String::class.java, String::class.java, String::class.java, Boolean::class.javaPrimitiveType,
    )
    val isolated = isolatedCtor.newInstance("service", "com.example.app.WorkerService", ":worker", true)
    val plan = planType.getConstructor(String::class.java, String::class.java, java.util.List::class.java)
      .newInstance("com.example.app", null, listOf(isolated))
    @Suppress("UNCHECKED_CAST")
    val names = planType.getMethod("processNames").invoke(plan) as Set<String>
    assertEquals(setOf("com.example.app"), names)
    val failure = try {
      planType.getMethod("requireSupportedProcess", String::class.java).invoke(plan, ":worker")
      throw AssertionError("named isolated service was accepted as an ordinary child")
    } catch (e: java.lang.reflect.InvocationTargetException) {
      e.targetException
    }
    assertTrue(failure is UnsupportedOperationException)
  }

}
