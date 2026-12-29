package dev.apksim.composeapp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class ChildServiceEndpointManifestTest {
  @Test
  fun publishesAndReadsOnlyTheExpectedChildGeneration() {
    val directory = Files.createTempDirectory("apksim-service-endpoint")
    try {
      val descriptorType = Class.forName("dev.apksim.ChildServiceEndpointManifest\$Descriptor")
      val descriptor = descriptorType.getConstructor(
        String::class.java, String::class.java, Long::class.javaPrimitiveType,
        Long::class.javaPrimitiveType, String::class.java,
      ).newInstance("com.example.app", "com.example.app:remote", 1234L, 7L, "43210:0123456789abcdef")
      val manifest = Class.forName("dev.apksim.ChildServiceEndpointManifest")
      manifest.getMethod("publish", java.nio.file.Path::class.java, descriptorType)
        .invoke(null, directory, descriptor)

      val read = manifest.getMethod(
        "read", java.nio.file.Path::class.java, String::class.java, String::class.java,
        Long::class.javaPrimitiveType, Long::class.javaPrimitiveType,
      )
      val actual = read.invoke(null, directory, "com.example.app", "com.example.app:remote", 1234L, 7L)
      assertEquals(descriptor, actual)
      assertThrows(java.lang.reflect.InvocationTargetException::class.java) {
        read.invoke(null, directory, "com.example.app", "com.example.app:remote", 1234L, 6L)
      }
    } finally {
      Files.deleteIfExists(directory.resolve("service-endpoint.properties"))
      Files.deleteIfExists(directory)
    }
  }

  @Test
  fun rejectsMalformedBinderEndpointAndInvalidGeneration() {
    val descriptorType = Class.forName("dev.apksim.ChildServiceEndpointManifest\$Descriptor")
    val constructor = descriptorType.getConstructor(
      String::class.java, String::class.java, Long::class.javaPrimitiveType,
      Long::class.javaPrimitiveType, String::class.java,
    )
    assertThrows(java.lang.reflect.InvocationTargetException::class.java) {
      constructor.newInstance("com.example.app", "com.example.app:remote", 1234L, 0L, "43210:0123456789abcdef")
    }
    assertThrows(java.lang.reflect.InvocationTargetException::class.java) {
      constructor.newInstance("com.example.app", "com.example.app:remote", 1234L, 7L, "0:not-a-key")
    }
  }
}
