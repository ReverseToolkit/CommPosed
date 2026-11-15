package org.commposed.daemon.data

import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ZipModuleArchiveTest {
  @get:Rule val temporary = TemporaryFolder()

  private val properties = """
      formatVersion=1
      id=com.example.module
      name=Example
      version=1.0
      versionCode=1
      minApiVersion=101
      targetApiVersion=102
      """.trimIndent()

  private fun dex(): ByteArray = ByteArray(112).also {
    "dex\n035\u0000".toByteArray().copyInto(it)
    ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).apply {
      putInt(32, it.size)
      putInt(40, 0x12345678)
      putInt(100, 112)
    }
  }
  private fun archive(props: String = properties, extra: Map<String, ByteArray> = emptyMap()): File {
    val file = temporary.newFile()
    ZipOutputStream(file.outputStream()).use { output ->
      val entries = mapOf("module.prop" to props.toByteArray(), "classes.dex" to dex(),
          "META-INF/xposed/java_init.list" to "com.example.Entry\n".toByteArray(),
          "assets/中文 rules.json" to "{\"ok\":true}".toByteArray()) + extra
      for ((name, data) in entries) {
        output.putNextEntry(ZipEntry(name))
        output.write(data)
        output.closeEntry()
      }
    }
    return file
  }
  private fun validate(file: File) = ZipModuleArchive.validate(file, temporary.newFolder().toPath())
  private fun rejects(file: File) {
    assertThrows(IOException::class.java) { validate(file) }
  }
  @Test fun validArchiveExtractsResourcesAndIdentity() {
    val file = archive()
    val manifest = validate(file)
    assertEquals("com.example.module", manifest.id)
    assertEquals(ZipModuleArchive.digest(file), manifest.revision)
    assertEquals(listOf("assets/中文 rules.json"), manifest.resources.map { it.path })
    assertFalse(manifest.hasNativeLibraries)
  }
  @Test fun rejectsDuplicatePropertiesAfterEscapeDecoding() {
    rejects(archive(properties + "\n\\u0069d=com.other.module"))
  }
  @Test fun rejectsLegacyAndSecondMetadata() {
    for (path in listOf("assets/xposed_init", "assets/native_init", "META-INF/xposed/module.prop")) {
      rejects(archive(extra = mapOf(path to byteArrayOf(1))))
    }
  }
  @Test fun rejectsTraversalAndDirectoryConflicts() {
    for (path in listOf("../escape", "/absolute", "assets/../escape", "a//b", "a\\b", "assets/中文 rules.json/child")) {
      rejects(archive(extra = mapOf(path to byteArrayOf(1))))
    }
  }
  @Test fun rejectsDexGapsAndEmptyStaticScope() {
    rejects(archive(extra = mapOf("classes3.dex" to dex())))
    rejects(archive(properties + "\nstaticScope=true"))
  }
  @Test fun rejectsUnsupportedApiAndOverflow() {
    rejects(archive(properties.replace("minApiVersion=101", "minApiVersion=100")))
    rejects(archive(properties.replace("versionCode=1", "versionCode=9223372036854775808")))
  }
  @Test fun rejectsSymlinkAttribute() {
    val file = archive()
    val bytes = file.readBytes()
    val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    val offset = (0 until bytes.size - 46).first { b.getInt(it) == 0x02014b50 }
    b.putInt(offset + 38, 0xa1ff shl 16)
    file.writeBytes(bytes)
    rejects(file)
  }
  @Test fun rejectsCrcCorruption() {
    val file = archive()
    val bytes = file.readBytes()
    val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    val offset = (0 until bytes.size - 46).first { b.getInt(it) == 0x02014b50 }
    b.putInt(offset + 16, b.getInt(offset + 16) xor 1)
    file.writeBytes(bytes)
    rejects(file)
  }
  @Test fun validatesPathsWithoutNormalizingUnicodeOrPercent() {
    assertTrue(ZipModuleArchive.validPath("assets/中文 %2e.png"))
    assertFalse(ZipModuleArchive.validPath("assets/./x"))
    assertFalse(ZipModuleArchive.validPath("assets/\u0000x"))
  }
}
