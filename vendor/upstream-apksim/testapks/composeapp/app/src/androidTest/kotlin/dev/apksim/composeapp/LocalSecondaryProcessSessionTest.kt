package dev.apksim.composeapp

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The shared child-process lifecycle must cover every ordinary manifest component kind. */
class LocalSecondaryProcessSessionTest {
  private fun plan(vararg entries: Any): Any {
    val planType = Class.forName("dev.apksim.ProcessExecutionPlan")
    return planType.getConstructor(String::class.java, String::class.java, java.util.List::class.java)
      .newInstance("com.example.app", null, entries.toList())
  }

  private fun component(kind: String, name: String, process: String? = null): Any {
    val type = Class.forName("dev.apksim.ProcessExecutionPlan\$Component")
    return type.getConstructor(String::class.java, String::class.java, String::class.java)
      .newInstance(kind, name, process)
  }

  private fun hasSecondary(plan: Any): Boolean {
    val type = Class.forName("dev.apksim.LocalProviderProcesses")
    val method = type.getDeclaredMethod(
      "hasSecondaryProcess",
      Class.forName("dev.apksim.ProcessExecutionPlan"),
    )
    method.isAccessible = true
    return method.invoke(null, plan) as Boolean
  }

  @Test
  fun secondaryServiceCreatesSharedProcessLifecycleSession() {
    assertTrue(hasSecondary(plan(component("service", "com.example.app.RemoteService", ":services"))))
  }

  @Test
  fun secondaryReceiverCreatesSharedProcessLifecycleSession() {
    assertTrue(hasSecondary(plan(component("receiver", "com.example.app.RemoteReceiver", ":receivers"))))
  }

  @Test
  fun secondaryActivityCreatesSharedProcessLifecycleSession() {
    assertTrue(hasSecondary(plan(component("activity", "com.example.app.RemoteActivity", ":activities"))))
  }

  @Test
  fun mainOnlyAndIsolatedOnlyPlansDoNotCreateOrdinaryChildSessions() {
    assertFalse(hasSecondary(plan(component("service", "com.example.app.MainService"))))
    val type = Class.forName("dev.apksim.ProcessExecutionPlan\$Component")
    val isolated = type.getConstructor(
      String::class.java, String::class.java, String::class.java, Boolean::class.javaPrimitiveType!!,
    ).newInstance("service", "com.example.app.IsolatedService", ":isolated", true)
    assertFalse(hasSecondary(plan(isolated)))
  }
}
