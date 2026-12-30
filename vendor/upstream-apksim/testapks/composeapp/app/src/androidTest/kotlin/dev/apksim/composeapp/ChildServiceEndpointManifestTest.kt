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
        Long::class.javaPrimitiveType, String::class.java, Int::class.javaPrimitiveType,
      ).newInstance("com.example.app", "com.example.app:remote", 1234L, 7L, "43210:0123456789abcdef", 41)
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
      deleteDirectory(directory)
    }
  }

  @Test
  fun staleGenerationCannotDeleteReplacementEndpoint() {
    val directory = Files.createTempDirectory("apksim-service-endpoint-owner")
    try {
      val descriptorType = Class.forName("dev.apksim.ChildServiceEndpointManifest\$Descriptor")
      val constructor = descriptorType.getConstructor(
        String::class.java, String::class.java, Long::class.javaPrimitiveType,
        Long::class.javaPrimitiveType, String::class.java, Int::class.javaPrimitiveType,
      )
      val manifest = Class.forName("dev.apksim.ChildServiceEndpointManifest")
      val publish = manifest.getMethod("publish", java.nio.file.Path::class.java, descriptorType)
      val old = constructor.newInstance("com.example.app", "com.example.app:remote", 1234L, 7L, "43210:0123456789abcdef", 41)
      val replacement = constructor.newInstance("com.example.app", "com.example.app:remote", 1234L, 8L, "43211:fedcba9876543210", 42)
      publish.invoke(null, directory, old)
      publish.invoke(null, directory, replacement)
      val delete = manifest.getMethod(
        "deleteIfOwned", java.nio.file.Path::class.java, String::class.java, String::class.java,
        Long::class.javaPrimitiveType, Long::class.javaPrimitiveType,
      )
      assertThrows(java.lang.reflect.InvocationTargetException::class.java) {
        delete.invoke(null, directory, "com.example.app", "com.example.app:remote", 1234L, 7L)
      }
      val read = manifest.getMethod(
        "read", java.nio.file.Path::class.java, String::class.java, String::class.java,
        Long::class.javaPrimitiveType, Long::class.javaPrimitiveType,
      )
      assertEquals(replacement, read.invoke(null, directory, "com.example.app", "com.example.app:remote", 1234L, 8L))
    } finally {
      deleteDirectory(directory)
    }
  }

  @Test
  fun rejectsMalformedBinderEndpointAndInvalidGeneration() {
    val descriptorType = Class.forName("dev.apksim.ChildServiceEndpointManifest\$Descriptor")
    val constructor = descriptorType.getConstructor(
      String::class.java, String::class.java, Long::class.javaPrimitiveType,
      Long::class.javaPrimitiveType, String::class.java, Int::class.javaPrimitiveType,
    )
    assertThrows(java.lang.reflect.InvocationTargetException::class.java) {
      constructor.newInstance("com.example.app", "com.example.app:remote", 1234L, 0L, "43210:0123456789abcdef", 41)
    }
    assertThrows(java.lang.reflect.InvocationTargetException::class.java) {
      constructor.newInstance("com.example.app", "com.example.app:remote", 1234L, 7L, "0:not-a-key", 41)
    }
  }

  @Test
  fun rejectsWrongPackageProcessPidAndMissingManifest() {
    val directory = Files.createTempDirectory("apksim-service-endpoint-identity")
    try {
      val descriptorType = Class.forName("dev.apksim.ChildServiceEndpointManifest\$Descriptor")
      val descriptor = descriptorType.getConstructor(
        String::class.java, String::class.java, Long::class.javaPrimitiveType,
        Long::class.javaPrimitiveType, String::class.java, Int::class.javaPrimitiveType,
      ).newInstance("com.example.app", "com.example.app:remote", 1234L, 7L, "43210:0123456789abcdef", 41)
      val manifest = Class.forName("dev.apksim.ChildServiceEndpointManifest")
      val publish = manifest.getMethod("publish", java.nio.file.Path::class.java, descriptorType)
      val read = manifest.getMethod(
        "read", java.nio.file.Path::class.java, String::class.java, String::class.java,
        Long::class.javaPrimitiveType, Long::class.javaPrimitiveType,
      )
      assertThrows(java.lang.reflect.InvocationTargetException::class.java) {
        read.invoke(null, directory, "com.example.app", "com.example.app:remote", 1234L, 7L)
      }
      publish.invoke(null, directory, descriptor)
      listOf(
        arrayOf<Any>("com.other.app", "com.example.app:remote", 1234L, 7L),
        arrayOf<Any>("com.example.app", "com.example.app:other", 1234L, 7L),
        arrayOf<Any>("com.example.app", "com.example.app:remote", 4321L, 7L),
      ).forEach { args ->
        assertThrows(java.lang.reflect.InvocationTargetException::class.java) {
          read.invoke(null, directory, args[0], args[1], args[2], args[3])
        }
      }
    } finally {
      deleteDirectory(directory)
    }
  }


  @Test
  fun differentSecondaryProcessesKeepIndependentEndpointManifests() {
    val directory = Files.createTempDirectory("apksim-service-endpoint-multiple")
    try {
      val descriptorType = Class.forName("dev.apksim.ChildServiceEndpointManifest\$Descriptor")
      val constructor = descriptorType.getConstructor(
        String::class.java, String::class.java, Long::class.javaPrimitiveType,
        Long::class.javaPrimitiveType, String::class.java, Int::class.javaPrimitiveType,
      )
      val remote = constructor.newInstance(
        "com.example.app", "com.example.app:remote", 1234L, 7L, "43210:0123456789abcdef", 41)
      val worker = constructor.newInstance(
        "com.example.app", "com.example.app:worker", 5678L, 3L, "43211:fedcba9876543210", 42)
      val manifest = Class.forName("dev.apksim.ChildServiceEndpointManifest")
      val publish = manifest.getMethod("publish", java.nio.file.Path::class.java, descriptorType)
      val read = manifest.getMethod(
        "read", java.nio.file.Path::class.java, String::class.java, String::class.java,
        Long::class.javaPrimitiveType, Long::class.javaPrimitiveType,
      )
      publish.invoke(null, directory, remote)
      publish.invoke(null, directory, worker)
      assertEquals(remote, read.invoke(null, directory, "com.example.app", "com.example.app:remote", 1234L, 7L))
      assertEquals(worker, read.invoke(null, directory, "com.example.app", "com.example.app:worker", 5678L, 3L))
      assertEquals("each process owns a separate manifest and lock", 4L, Files.list(directory).use { it.count() })
    } finally {
      deleteDirectory(directory)
    }
  }

  private fun deleteDirectory(directory: java.nio.file.Path) {
    Files.list(directory).use { entries -> entries.forEach { Files.deleteIfExists(it) } }
    Files.deleteIfExists(directory)
  }

  @Test
  fun rejectsNonPositiveBinderHandles() {
    val descriptorType = Class.forName("dev.apksim.ChildServiceEndpointManifest\$Descriptor")
    val constructor = descriptorType.getConstructor(
      String::class.java, String::class.java, Long::class.javaPrimitiveType,
      Long::class.javaPrimitiveType, String::class.java, Int::class.javaPrimitiveType,
    )
    assertThrows(java.lang.reflect.InvocationTargetException::class.java) {
      constructor.newInstance("com.example.app", "com.example.app:remote", 1234L, 7L, "43210:0123456789abcdef", 0)
    }
    assertThrows(java.lang.reflect.InvocationTargetException::class.java) {
      constructor.newInstance("com.example.app", "com.example.app:remote", 1234L, 7L, "43210:0123456789abcdef", -1)
    }
  }

}
