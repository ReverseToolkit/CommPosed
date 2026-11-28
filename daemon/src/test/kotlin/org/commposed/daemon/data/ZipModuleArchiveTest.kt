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

  private val properties =
    """
    formatVersion=1
    id=com.example.module
    name=Example
    version=1.0
    versionCode=1
    minApiVersion=101
    targetApiVersion=102
    """
      .trimIndent()

  private fun dex(): ByteArray =
    ByteArray(112).also {
      "dex\n035\u0000".toByteArray().copyInto(it)
      ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).apply {
        putInt(32, it.size)
        putInt(40, 0x12345678)
        putInt(100, 112)
      }
    }

  private fun archive(
    props: String = properties,
    extra: Map<String, ByteArray> = emptyMap(),
  ): File {
    val file = temporary.newFile()
    ZipOutputStream(file.outputStream()).use { output ->
      val entries =
        mapOf(
          "module.prop" to props.toByteArray(),
          "classes.dex" to dex(),
          "META-INF/xposed/java_init.list" to "com.example.Entry\n".toByteArray(),
          "assets/中文 rules.json" to "{\"ok\":true}".toByteArray(),
        ) + extra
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

  @Test
  fun validArchiveExtractsResourcesAndIdentity() {
    val file = archive()
    val manifest = validate(file)
    assertEquals("com.example.module", manifest.id)
    assertEquals(ZipModuleArchive.digest(file), manifest.revision)
    assertEquals(listOf("assets/中文 rules.json"), manifest.resources.map { it.path })
    assertFalse(manifest.hasNativeLibraries)
  }

  @Test
  fun rejectsDuplicatePropertiesAfterEscapeDecoding() {
    rejects(archive(properties + "\n\\u0069d=com.other.module"))
  }

  @Test
  fun rejectsLegacyAndSecondMetadata() {
    for (path in
      listOf("assets/xposed_init", "assets/native_init", "META-INF/xposed/module.prop")) {
      rejects(archive(extra = mapOf(path to byteArrayOf(1))))
    }
  }

  @Test
  fun rejectsTraversalAndDirectoryConflicts() {
    for (path in
      listOf(
        "../escape",
        "/absolute",
        "assets/../escape",
        "a//b",
        "a\\b",
        "assets/中文 rules.json/child",
      )) {
      rejects(archive(extra = mapOf(path to byteArrayOf(1))))
    }
  }

  @Test
  fun rejectsDexGapsAndEmptyStaticScope() {
    rejects(archive(extra = mapOf("classes3.dex" to dex())))
    rejects(archive(properties + "\nstaticScope=true"))
  }

  @Test
  fun rejectsUnsupportedApiAndOverflow() {
    rejects(archive(properties.replace("minApiVersion=101", "minApiVersion=100")))
    rejects(archive(properties.replace("versionCode=1", "versionCode=9223372036854775808")))
  }

  @Test
  fun rejectsSymlinkAttribute() {
    val file = archive()
    val bytes = file.readBytes()
    val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    val offset = (0 until bytes.size - 46).first { b.getInt(it) == 0x02014b50 }
    b.putInt(offset + 38, 0xa1ff shl 16)
    file.writeBytes(bytes)
    rejects(file)
  }

  @Test
  fun rejectsCrcCorruption() {
    val file = archive()
    val bytes = file.readBytes()
    val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    val offset = (0 until bytes.size - 46).first { b.getInt(it) == 0x02014b50 }
    b.putInt(offset + 16, b.getInt(offset + 16) xor 1)
    file.writeBytes(bytes)
    rejects(file)
  }

  @Test
  fun rejectsMalformedMetadataEncoding() {
    rejects(
      archive(
        extra =
          mapOf("module.prop" to (properties.toByteArray() + byteArrayOf(0xc3.toByte(), 0x28)))
      )
    )
    rejects(
      archive(extra = mapOf("META-INF/xposed/java_init.list" to byteArrayOf(0xc3.toByte(), 0x28)))
    )
  }

  @Test
  fun recordsEveryDexAndNativeEntry() {
    val manifest =
      validate(
        archive(
          extra =
            mapOf(
              "classes2.dex" to dex(),
              "lib/arm64-v8a/libexample.so" to byteArrayOf(1),
              "META-INF/xposed/native_init.list" to "libexample.so".toByteArray(),
            )
        )
      )
    assertEquals(2, manifest.dexCount)
    assertTrue(manifest.hasNativeLibraries)
    assertEquals(listOf("libexample.so"), manifest.nativeEntries)
    rejects(
      archive(extra = mapOf("META-INF/xposed/native_init.list" to "libmissing.so".toByteArray()))
    )
  }

  @Test
  fun rejectsBundledFrameworkApiDefinition() {
    val descriptor = "Lorg/commposed/api/ModuleResources;".toByteArray()
    val bytes = ByteArray(112 + 4 + 4 + 32 + 1 + descriptor.size + 1)
    dex().copyInto(bytes)
    ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).apply {
      putInt(32, bytes.size)
      putInt(56, 1)
      putInt(60, 112)
      putInt(64, 1)
      putInt(68, 116)
      putInt(96, 1)
      putInt(100, 120)
      putInt(112, 152)
      putInt(116, 0)
      putInt(120, 0)
    }
    bytes[152] = descriptor.size.toByte()
    descriptor.copyInto(bytes, 153)
    rejects(archive(extra = mapOf("classes.dex" to bytes)))
  }

  @Test
  fun validatesPathsWithoutNormalizingUnicodeOrPercent() {
    assertTrue(ZipModuleArchive.validPath("assets/中文 %2e.png"))
    assertFalse(ZipModuleArchive.validPath("assets/./x"))
    assertFalse(ZipModuleArchive.validPath("assets/\u0000x"))
  }

  @Test
  fun resourceIndexCachesPositiveAndNegativeLookupsWithoutReopeningFile() {
    val file = archive()
    val dir = temporary.newFolder()
    val manifest = ZipModuleArchive.validate(file, dir.toPath())
    val indexFile = File(dir, "resources.index")
    indexFile.writeText(com.google.gson.Gson().toJson(manifest.resources))
    val version =
      ModuleDatabase.ZipVersion(manifest, File(dir, "module.zip").path, null, 0L)
    val key = "${manifest.id}/${manifest.revision}"

    val found = ModuleResourceStore.lookupInVersion(key, version, "assets/中文 rules.json")
    assertEquals(11L, found.size)
    // Delete the on-disk index to prove subsequent hits and misses are served from the index cache.
    assertTrue(indexFile.delete())
    assertEquals(
      found,
      ModuleResourceStore.lookupInVersion(key, version, "assets/中文 rules.json"),
    )
    val failure =
      assertThrows(ModuleFileFailure::class.java) {
        ModuleResourceStore.lookupInVersion(key, version, "assets/nonexistent.json")
      }
    assertEquals(ModuleFileStatus.NOT_FOUND, failure.status)
  }

  @Test
  fun validatesAndCoercesDeclarativeConfigSchema() {
    val schemaJson =
      """
      {
        "formatVersion": 1,
        "groups": [
          {
            "name": "default",
            "title": "General",
            "fields": [
              { "key": "enabled", "type": "boolean", "title": "Enable", "default": true },
              { "key": "limit", "type": "int", "title": "Limit", "default": 10, "min": 1, "max": 20 },
              {
                "key": "mode",
                "type": "select",
                "title": "Mode",
                "default": "fast",
                "options": [
                  { "value": "fast", "label": "Fast" },
                  { "value": "safe", "label": "Safe" }
                ]
              },
              {
                "key": "tags",
                "type": "multi_select",
                "title": "Tags",
                "default": ["a"],
                "options": [
                  { "value": "a", "label": "A" },
                  { "value": "b", "label": "B" }
                ]
              }
            ]
          }
        ]
      }
      """
        .trimIndent()
    val manifest =
      validate(
        archive(
          properties + "\nconfig=assets/config.json",
          extra = mapOf("assets/config.json" to schemaJson.toByteArray()),
        )
      )
    assertEquals("assets/config.json", manifest.config)
    val schema = ZipModuleArchive.parseConfigSchema(schemaJson)
    val defaults = schema.defaultsFor("default")
    assertEquals(true, defaults["enabled"])
    assertEquals(10, defaults["limit"])
    assertEquals("fast", defaults["mode"])
    assertEquals(setOf("a"), defaults["tags"])

    val limitField = schema.group("default")!!.fields.first { it.key == "limit" }
    assertEquals(15, schema.coerceValue(limitField, "15"))
    assertThrows(IOException::class.java) { schema.coerceValue(limitField, "25") }

    rejects(
      archive(
        properties + "\nconfig=assets/config.json",
        extra = mapOf("assets/config.json" to """{"formatVersion":2,"groups":[]}""".toByteArray()),
      )
    )
  }
}
