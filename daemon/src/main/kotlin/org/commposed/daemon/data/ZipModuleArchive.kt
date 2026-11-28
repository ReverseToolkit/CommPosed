package org.commposed.daemon.data

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Properties
import java.util.zip.CRC32
import java.util.zip.ZipFile

/** Pure archive parsing. No package manager, Binder, or module code is invoked. */
object ZipModuleArchive {
  const val MAX_ARCHIVE = 64L * 1024 * 1024
  const val MAX_EXPANDED = 256L * 1024 * 1024
  const val MAX_STORAGE = 1024L * 1024 * 1024
  const val MAX_FILE = 64L * 1024 * 1024
  const val CHUNK = 65536
  val moduleIdPattern = Regex("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)+")
  private val dexName = Regex("classes(?:[2-9][0-9]*|1[0-9]+)?\\.dex")
  private val abis = setOf("arm64-v8a", "armeabi-v7a", "x86", "x86_64")

  data class Resource(val path: String, val blob: String, val size: Long, val sha256: String)

  data class ConfigOption(val value: String, val label: String)

  data class ConfigField(
    val key: String,
    val type: String,
    val title: String,
    val description: String = "",
    val defaultValue: Any? = null,
    val min: Long? = null,
    val max: Long? = null,
    val options: List<ConfigOption> = emptyList(),
  )

  data class ConfigGroup(
    val name: String,
    val title: String,
    val fields: List<ConfigField>,
  )

  data class ConfigSchema(
    val formatVersion: Int,
    val groups: List<ConfigGroup>,
  ) {
    fun group(name: String): ConfigGroup? = groups.firstOrNull { it.name == name }

    fun defaultsFor(groupName: String): Map<String, Any> {
      val group = group(groupName) ?: return emptyMap()
      return buildMap {
        for (field in group.fields) {
          val value = field.defaultValue ?: continue
          put(
            field.key,
            if (value is Set<*>) java.util.HashSet(value.map { it.toString() }) else value,
          )
        }
      }
    }

    fun coerceValue(field: ConfigField, raw: Any?): Any? {
      if (raw == null) return null
      return when (field.type) {
        "boolean" ->
          when (raw) {
            is Boolean -> raw
            is String -> raw.toBooleanStrictOrNull() ?: throw IOException("Invalid boolean for ${field.key}")
            else -> throw IOException("Invalid boolean for ${field.key}")
          }
        "int" -> {
          val n =
            when (raw) {
              is Number -> raw.toLong()
              is String -> raw.toLongOrNull() ?: throw IOException("Invalid int for ${field.key}")
              else -> throw IOException("Invalid int for ${field.key}")
            }
          if (n !in Int.MIN_VALUE..Int.MAX_VALUE) throw IOException("Int out of range for ${field.key}")
          if (field.min != null && n < field.min || field.max != null && n > field.max)
            throw IOException("Value for ${field.key} out of bounds")
          n.toInt()
        }
        "long" -> {
          val n =
            when (raw) {
              is Number -> raw.toLong()
              is String -> raw.toLongOrNull() ?: throw IOException("Invalid long for ${field.key}")
              else -> throw IOException("Invalid long for ${field.key}")
            }
          if (field.min != null && n < field.min || field.max != null && n > field.max)
            throw IOException("Value for ${field.key} out of bounds")
          n
        }
        "float" -> {
          val f =
            when (raw) {
              is Number -> raw.toFloat()
              is String -> raw.toFloatOrNull() ?: throw IOException("Invalid float for ${field.key}")
              else -> throw IOException("Invalid float for ${field.key}")
            }
          if (!f.isFinite()) throw IOException("Non-finite float for ${field.key}")
          f
        }
        "string" -> {
          val s = raw as? String ?: raw.toString()
          if (field.max != null && s.length > field.max)
            throw IOException("String for ${field.key} exceeds max length ${field.max}")
          s
        }
        "select" -> {
          val s = raw as? String ?: throw IOException("Invalid select value for ${field.key}")
          if (field.options.none { it.value == s })
            throw IOException("Unknown option '$s' for ${field.key}")
          s
        }
        "multi_select" -> {
          val items =
            when (raw) {
              is Collection<*> -> raw.map { it?.toString() ?: throw IOException("Null option") }
              is Array<*> -> raw.map { it?.toString() ?: throw IOException("Null option") }
              is String ->
                if (raw.isBlank()) emptyList() else raw.split(',').map { it.trim() }
              else -> throw IOException("Invalid multi_select value for ${field.key}")
            }
          val allowed = field.options.mapTo(hashSetOf()) { it.value }
          if (items.any { it !in allowed })
            throw IOException("Unknown option in ${field.key}")
          java.util.HashSet(items)
        }
        else -> throw IOException("Unsupported field type: ${field.type}")
      }
    }
  }

  private val configKeyPattern = Regex("[A-Za-z0-9_.-]{1,128}")

  fun parseConfigSchema(json: String): ConfigSchema {
    val root =
      try {
        com.google.gson.JsonParser.parseString(json).asJsonObject
      } catch (e: Exception) {
        throw IOException("Malformed config schema JSON", e)
      }
    requireArchive(
      root.get("formatVersion")?.takeIf { it.isJsonPrimitive }?.asInt == 1,
      "Unsupported config schema formatVersion",
    )
    val groupsArray =
      root.get("groups")?.takeIf { it.isJsonArray }?.asJsonArray
        ?: throw IOException("Missing config groups")
    requireArchive(groupsArray.size() in 1..32, "Config schema must declare 1..32 groups")
    val groupNames = mutableSetOf<String>()
    val groups =
      groupsArray.map { groupElem ->
        requireArchive(groupElem.isJsonObject, "Invalid config group")
        val g = groupElem.asJsonObject
        val name =
          g.get("name")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
        requireArchive(
          configKeyPattern.matches(name) && groupNames.add(name),
          "Invalid or duplicate config group name: $name",
        )
        val title =
          g.get("title")?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.takeIf { it.isNotEmpty() }
            ?: name
        val fieldsArray =
          g.get("fields")?.takeIf { it.isJsonArray }?.asJsonArray
            ?: throw IOException("Missing fields in config group $name")
        requireArchive(fieldsArray.size() in 1..128, "Config group $name must declare 1..128 fields")
        val fieldKeys = mutableSetOf<String>()
        val fields =
          fieldsArray.map { fieldElem ->
            requireArchive(fieldElem.isJsonObject, "Invalid config field in $name")
            val f = fieldElem.asJsonObject
            val key = f.get("key")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
            requireArchive(
              configKeyPattern.matches(key) && fieldKeys.add(key),
              "Invalid or duplicate config field key: $key",
            )
            val type = f.get("type")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
            requireArchive(
              type in setOf("boolean", "int", "long", "float", "string", "select", "multi_select"),
              "Unsupported config field type '$type' for $key",
            )
            val fieldTitle =
              f.get("title")
                ?.takeIf { it.isJsonPrimitive }
                ?.asString
                ?.trim()
                ?.takeIf { it.isNotEmpty() } ?: key
            val description =
              f.get("description")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
            val min =
              f.get("min")?.takeIf { !it.isJsonNull }?.let {
                requireArchive(it.isJsonPrimitive && it.asJsonPrimitive.isNumber, "Invalid min for $key")
                it.asLong
              }
            val max =
              f.get("max")?.takeIf { !it.isJsonNull }?.let {
                requireArchive(it.isJsonPrimitive && it.asJsonPrimitive.isNumber, "Invalid max for $key")
                it.asLong
              }
            requireArchive(min == null || max == null || min <= max, "min > max for $key")
            val options =
              if (type in setOf("select", "multi_select")) {
                val optsArray =
                  f.get("options")?.takeIf { it.isJsonArray }?.asJsonArray
                    ?: throw IOException("Missing options for $key")
                requireArchive(optsArray.size() in 1..128, "Invalid options count for $key")
                val optValues = mutableSetOf<String>()
                optsArray.map { optElem ->
                  requireArchive(optElem.isJsonObject, "Invalid option for $key")
                  val o = optElem.asJsonObject
                  val v = o.get("value")?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
                  requireArchive(v.isNotEmpty() && optValues.add(v), "Invalid or duplicate option value in $key")
                  val l =
                    o.get("label")
                      ?.takeIf { it.isJsonPrimitive }
                      ?.asString
                      ?.trim()
                      ?.takeIf { it.isNotEmpty() } ?: v
                  ConfigOption(v, l)
                }
              } else emptyList()
            val rawDefault: Any? =
              f.get("default")?.takeIf { !it.isJsonNull }?.let { defElem ->
                when (type) {
                  "boolean" -> {
                    requireArchive(
                      defElem.isJsonPrimitive && defElem.asJsonPrimitive.isBoolean,
                      "Invalid boolean default for $key",
                    )
                    defElem.asBoolean
                  }
                  "int",
                  "long",
                  "float" -> {
                    requireArchive(
                      defElem.isJsonPrimitive && defElem.asJsonPrimitive.isNumber,
                      "Invalid number default for $key",
                    )
                    defElem.asNumber
                  }
                  "string",
                  "select" -> {
                    requireArchive(
                      defElem.isJsonPrimitive && defElem.asJsonPrimitive.isString,
                      "Invalid string default for $key",
                    )
                    defElem.asString
                  }
                  "multi_select" -> {
                    requireArchive(defElem.isJsonArray, "Invalid multi_select default for $key")
                    defElem.asJsonArray.map {
                      requireArchive(
                        it.isJsonPrimitive && it.asJsonPrimitive.isString,
                        "Invalid multi_select default element for $key",
                      )
                      it.asString
                    }
                  }
                  else -> null
                }
              }
            val prototype = ConfigField(key, type, fieldTitle, description, null, min, max, options)
            val validatedDefault = prototype.let {
              if (rawDefault == null) null
              else ConfigSchema(1, emptyList()).coerceValue(it, rawDefault)
            }
            prototype.copy(defaultValue = validatedDefault)
          }
        ConfigGroup(name, title, fields)
      }
    return ConfigSchema(1, groups)
  }

  data class Manifest(
    val id: String,
    val name: String,
    val version: String,
    val versionCode: Long,
    val description: String,
    val author: String,
    val minApiVersion: Int,
    val targetApiVersion: Int,
    val staticScope: Boolean,
    val autoHotReload: Boolean,
    val exceptionMode: String,
    val icon: String?,
    val entries: List<String>,
    val scope: List<String>,
    val nativeEntries: List<String>,
    val hasNativeLibraries: Boolean,
    val revision: String,
    val resources: List<Resource>,
    val dexCount: Int,
    val config: String? = null,
  )

  fun validPath(path: String): Boolean =
    path.isNotEmpty() &&
      path.toByteArray(Charsets.UTF_8).size <= 1024 &&
      !path.startsWith('/') &&
      '\\' !in path &&
      path.none { it.code < 32 || it.code == 127 } &&
      path.split('/').none { it.isEmpty() || it == "." || it == ".." }

  fun digest(bytes: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(bytes))

  fun digest(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
      val buffer = ByteArray(CHUNK)
      while (true) {
        val count = input.read(buffer)
        if (count < 0) break
        digest.update(buffer, 0, count)
      }
    }
    return hex(digest.digest())
  }

  private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }

  private fun requireArchive(value: Boolean, message: String) {
    if (!value) throw IOException(message)
  }

  /** Validates central-directory attributes Java ZipEntry does not expose, including symlinks. */
  private fun centralDirectory(file: File) {
    RandomAccessFile(file, "r").use { input ->
      val tail = ByteArray(minOf(input.length(), 65557L).toInt())
      input.seek(input.length() - tail.size)
      input.readFully(tail)
      val b = ByteBuffer.wrap(tail).order(ByteOrder.LITTLE_ENDIAN)
      val eocd =
        (tail.size - 22 downTo 0).firstOrNull {
          b.getInt(it) == 0x06054b50 &&
            it + 22 + (b.getShort(it + 20).toInt() and 65535) == tail.size
        } ?: throw IOException("Missing ZIP directory")
      val count = b.getShort(eocd + 10).toInt() and 65535
      val offset = b.getInt(eocd + 16).toLong() and 0xffffffffL
      val size = b.getInt(eocd + 12).toLong() and 0xffffffffL
      requireArchive(
        b.getShort(eocd + 4).toInt() == 0 &&
          b.getShort(eocd + 6).toInt() == 0 &&
          count == (b.getShort(eocd + 8).toInt() and 65535),
        "Multipart ZIP unsupported",
      )
      requireArchive(
        count in 1..8192 && offset + size == input.length() - tail.size + eocd,
        "Invalid ZIP directory",
      )
      input.seek(offset)
      repeat(count) {
        val header = ByteArray(46)
        input.readFully(header)
        val h = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        requireArchive(h.getInt(0) == 0x02014b50, "Invalid ZIP entry")
        val flags = h.getShort(8).toInt() and 65535
        val method = h.getShort(10).toInt() and 65535
        requireArchive(
          flags and 1 == 0 && method in setOf(0, 8),
          "Encrypted or unsupported ZIP entry",
        )
        val unixMode = h.getInt(38) ushr 16
        requireArchive(
          unixMode and 0xf000 in setOf(0, 0x8000, 0x4000),
          "Special ZIP entry unsupported",
        )
        val nameLength = h.getShort(28).toInt() and 65535
        requireArchive(nameLength in 1..1025, "Invalid entry name")
        val name = ByteArray(nameLength)
        input.readFully(name)
        Charsets.UTF_8.newDecoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .decode(ByteBuffer.wrap(name))
        val extra = (h.getShort(30).toInt() and 65535) + (h.getShort(32).toInt() and 65535)
        input.seek(input.filePointer + extra)
      }
      requireArchive(input.filePointer == offset + size, "Invalid ZIP directory length")
    }
  }

  fun validate(file: File, output: Path): Manifest {
    requireArchive(file.length() in 1..MAX_ARCHIVE, "Archive exceeds size limit")
    centralDirectory(file)
    Files.createDirectories(output.resolve("resources"))
    val paths = mutableSetOf<String>()
    val files = mutableSetOf<String>()
    val directories = mutableSetOf<String>()
    val small = mutableMapOf<String, ByteArray>()
    val resources = mutableListOf<Resource>()
    val dexes = mutableListOf<String>()
    var total = 0L
    var dexTotal = 0L
    var native = false
    ZipFile(file).use { zip ->
      val entries = zip.entries().toList()
      requireArchive(entries.size <= 8192, "Too many ZIP entries")
      for (entry in entries) {
        val path = if (entry.isDirectory) entry.name.removeSuffix("/") else entry.name
        requireArchive(validPath(path) && paths.add(entry.name), "Invalid or duplicate ZIP path")
        val parents =
          path
            .split('/')
            .dropLast(1)
            .runningFold("") { prefix, part -> if (prefix.isEmpty()) part else "$prefix/$part" }
            .drop(1)
        requireArchive(parents.none { it in files }, "File/directory conflict")
        directories.addAll(parents)
        if (entry.isDirectory) {
          requireArchive(path !in files, "File/directory conflict")
          directories.add(path)
          continue
        }
        requireArchive(path !in directories && files.add(path), "File/directory conflict")
        requireArchive(
          path !in setOf("assets/xposed_init", "assets/native_init", "META-INF/xposed/module.prop"),
          "Legacy or duplicate module metadata",
        )
        val metadata =
          path == "module.prop" ||
            path in
              setOf(
                "META-INF/xposed/java_init.list",
                "META-INF/xposed/scope.list",
                "META-INF/xposed/native_init.list",
              )
        val dex = dexName.matches(path)
        requireArchive(
          !path.startsWith("classes") || '/' in path || !path.endsWith(".dex") || dex,
          "Invalid DEX numbering",
        )
        val library = path.startsWith("lib/")
        if (library) {
          val parts = path.split('/')
          requireArchive(
            parts.size == 3 &&
              parts[1] in abis &&
              Regex("lib[A-Za-z0-9_.+-]+\\.so").matches(parts[2]),
            "Invalid native library",
          )
          native = true
        }
        val limit = if (metadata) 65536L else if (dex) 128L * 1024 * 1024 else MAX_FILE
        val target =
          when {
            library -> output.resolve(path)
            dex -> output.resolve("dex/$path")
            metadata -> null
            else -> output.resolve("resources/${digest(path.toByteArray())}")
          }
        target?.parent?.let { Files.createDirectories(it) }
        val collected = if (metadata || dex) java.io.ByteArrayOutputStream() else null
        val checksum = CRC32()
        val digest = MessageDigest.getInstance("SHA-256")
        var size = 0L
        zip.getInputStream(entry).use { input ->
          val out = target?.toFile()?.outputStream()
          try {
            val buffer = ByteArray(CHUNK)
            while (true) {
              val count = input.read(buffer)
              if (count < 0) break
              size += count
              total += count
              requireArchive(size <= limit && total <= MAX_EXPANDED, "Expanded ZIP exceeds limit")
              checksum.update(buffer, 0, count)
              digest.update(buffer, 0, count)
              out?.write(buffer, 0, count)
              collected?.write(buffer, 0, count)
            }
            out?.fd?.sync()
          } finally {
            out?.close()
          }
        }
        requireArchive(
          size == entry.size && checksum.value == entry.crc,
          "ZIP size or CRC mismatch",
        )
        when {
          metadata -> small[path] = collected!!.toByteArray()
          dex -> {
            dexes.add(path)
            dexTotal += size
            requireArchive(dexes.size <= 16 && dexTotal <= 128L * 1024 * 1024, "Too many DEX bytes")
            validateDex(collected!!.toByteArray())
          }
          !library ->
            resources.add(Resource(path, target!!.fileName.toString(), size, hex(digest.digest())))
        }
      }
    }
    requireArchive(
      dexes.isNotEmpty() &&
        (1..dexes.size).all { (if (it == 1) "classes.dex" else "classes$it.dex") in dexes },
      "Missing or non-contiguous DEX",
    )
    val props =
      object : Properties() {
        override fun put(key: Any, value: Any): Any? {
          requireArchive(!containsKey(key), "Duplicate module property: $key")
          return super.put(key, value)
        }
      }
    val propertyBytes = small["module.prop"] ?: throw IOException("Missing module.prop")
    fun utf8(bytes: ByteArray): String =
      Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes))
        .toString()
    props.load(utf8(propertyBytes).reader())
    fun required(key: String) =
      props.getProperty(key)?.trim()?.takeIf { it.isNotEmpty() }
        ?: throw IOException("Missing property: $key")
    fun boolean(key: String): Boolean =
      when (props.getProperty(key, "false").trim()) {
        "true" -> true
        "false" -> false
        else -> throw IOException("Invalid boolean: $key")
      }
    fun list(path: String): List<String> =
      small[path]
        ?.let(::utf8)
        ?.lineSequence()
        ?.map { it.trim() }
        ?.filter { it.isNotEmpty() && !it.startsWith('#') }
        ?.distinct()
        ?.toList() ?: emptyList()
    requireArchive(required("formatVersion") == "1", "Unsupported ZIP module format")
    val id = required("id")
    requireArchive(
      moduleIdPattern.matches(id) && id.toByteArray(Charsets.UTF_8).size <= 255 && id != "lspd",
      "Invalid module id",
    )
    requireArchive(props.getProperty("api") != "legacy", "Legacy API unsupported")
    val code = required("versionCode").toLongOrNull() ?: throw IOException("Invalid versionCode")
    val min = required("minApiVersion").toIntOrNull() ?: throw IOException("Invalid minApiVersion")
    val target =
      required("targetApiVersion").toIntOrNull() ?: throw IOException("Invalid targetApiVersion")
    requireArchive(
      code > 0 && min in 101..102 && target >= min,
      "Unsupported module API or version",
    )
    val mode = props.getProperty("exceptionMode", "protective").trim()
    requireArchive(mode in setOf("protective", "passthrough"), "Invalid exceptionMode")
    val init = list("META-INF/xposed/java_init.list")
    val scope = list("META-INF/xposed/scope.list")
    val static = boolean("staticScope")
    requireArchive(
      init.isNotEmpty() && init.all { Regex("[A-Za-z_$][A-Za-z0-9_.$]*").matches(it) },
      "Missing or invalid Java entry",
    )
    requireArchive(!static || scope.isNotEmpty(), "Empty static scope")
    requireArchive(scope.all { it == "system" || moduleIdPattern.matches(it) }, "Invalid scope")
    val icon = props.getProperty("icon")?.takeIf { it.isNotBlank() }
    requireArchive(icon == null || resources.any { it.path == icon }, "Missing module icon")
    val explicitConfig = props.getProperty("config")?.trim()?.takeIf { it.isNotEmpty() }
    val config =
      explicitConfig
        ?: listOf("META-INF/xposed/config.json", "assets/config.json").firstOrNull { candidate ->
          resources.any { it.path == candidate }
        }
    if (config != null) {
      val configResource =
        resources.firstOrNull { it.path == config } ?: throw IOException("Missing module config")
      requireArchive(configResource.size in 1..65536L, "Module config schema exceeds 64 KiB")
      val configBytes = output.resolve("resources/${configResource.blob}").toFile().readBytes()
      parseConfigSchema(utf8(configBytes))
    }
    return Manifest(
      id,
      required("name"),
      required("version"),
      code,
      props.getProperty("description", ""),
      props.getProperty("author", ""),
      min,
      target,
      static,
      boolean("autoHotReload"),
      mode,
      icon,
      init,
      scope,
      list("META-INF/xposed/native_init.list").also { names ->
        requireArchive(
          names.all { name ->
            Regex("lib[A-Za-z0-9_.+-]+\\.so").matches(name) &&
              files.any { it.startsWith("lib/") && it.endsWith("/$name") }
          },
          "Missing or invalid native entry",
        )
      },
      native,
      digest(file),
      resources,
      dexes.size,
      config,
    )
  }

  private fun validateDex(bytes: ByteArray) {
    requireArchive(
      bytes.size >= 112 && bytes.copyOfRange(0, 4).contentEquals(byteArrayOf(100, 101, 120, 10)),
      "Invalid DEX header",
    )
    val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    fun value(offset: Int): Int {
      requireArchive(offset >= 0 && offset <= bytes.size - 4, "Invalid DEX offset")
      return b.getInt(offset)
    }
    requireArchive(value(32) == bytes.size && value(40) == 0x12345678, "Invalid DEX size or endian")
    val strings = value(60)
    val types = value(68)
    val count = value(96)
    val classes = value(100)
    requireArchive(
      count >= 0 && count.toLong() * 32 <= bytes.size - classes.toLong(),
      "Invalid DEX classes",
    )
    repeat(count) { index ->
      val type = value(classes + index * 32)
      val string = value(types + Math.multiplyExact(type, 4))
      var offset = value(strings + Math.multiplyExact(string, 4))
      var leb = 0
      do {
        requireArchive(offset in bytes.indices && leb++ < 5, "Invalid DEX string")
      } while (bytes[offset++].toInt() and 128 != 0)
      val end =
        (offset until bytes.size).firstOrNull { bytes[it].toInt() == 0 }
          ?: throw IOException("Invalid DEX string")
      val descriptor = String(bytes, offset, end - offset, Charsets.UTF_8)
      requireArchive(
        !descriptor.startsWith("Lio/github/libxposed/api/") &&
          !descriptor.startsWith("Lorg/commposed/api/"),
        "Framework API compiled into module",
      )
    }
  }
}
