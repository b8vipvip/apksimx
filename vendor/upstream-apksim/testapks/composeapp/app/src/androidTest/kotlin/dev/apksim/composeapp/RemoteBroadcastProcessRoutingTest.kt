package dev.apksim.composeapp

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A manifest receiver is deferred only when it belongs to another valid secondary process. */
class RemoteBroadcastProcessRoutingTest {
  private fun plan(): Any {
    val componentType = Class.forName("dev.apksim.ProcessExecutionPlan\$Component")
    val components = listOf(
      componentType.getConstructor(String::class.java, String::class.java, String::class.java)
        .newInstance("receiver", "com.example.app.MainReceiver", null),
      componentType.getConstructor(String::class.java, String::class.java, String::class.java)
        .newInstance("receiver", "com.example.app.RemoteReceiver", ":remote"),
      componentType.getConstructor(String::class.java, String::class.java, String::class.java)
        .newInstance("receiver", "com.example.app.GlobalReceiver", "com.example.app:global"),
    )
    return Class.forName("dev.apksim.ProcessExecutionPlan")
      .getConstructor(String::class.java, String::class.java, java.util.List::class.java)
      .newInstance("com.example.app", null, components)
  }

  private fun deferred(plan: Any, className: String, currentProcess: String): Boolean {
    val type = Class.forName("dev.apksim.RemoteBroadcasts")
    val method = type.getDeclaredMethod(
      "deferredManifestReceiver",
      Class.forName("dev.apksim.ProcessExecutionPlan"),
      String::class.java,
      String::class.java,
    ).apply { isAccessible = true }
    return method.invoke(null, plan, className, currentProcess) as Boolean
  }

  @Test
  fun onlyAnotherSecondaryProcessIsReportedAsDeferred() {
    val plan = plan()
    assertFalse(deferred(plan, "com.example.app.MainReceiver", "com.example.app"))
    assertFalse(deferred(plan, "com.example.app.RemoteReceiver", "com.example.app:remote"))
    assertTrue(deferred(plan, "com.example.app.RemoteReceiver", "com.example.app"))
    assertTrue(deferred(plan, "com.example.app.GlobalReceiver", "com.example.app"))
  }

  @Test
  fun unknownReceiverIsNotMisreportedAsDeferred() {
    assertFalse(deferred(plan(), "com.example.app.NotDeclared", "com.example.app"))
  }
}
