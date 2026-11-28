package org.commposed.daemon.ipc

import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import io.github.libxposed.service.IXposedService
import org.commposed.ipc.ScopeEntry
import org.commposed.daemon.BuildConfig
import org.commposed.daemon.CliRequest
import org.commposed.daemon.CliResponse
import org.commposed.daemon.data.ConfigCache
import org.commposed.daemon.data.ModuleDatabase
import org.commposed.daemon.data.PreferenceStore

object CliHandler {

  /**
   * Executes the requested CLI command within the daemon's memory space. Returns a structured
   * CliResponse.
   */
  fun execute(request: CliRequest): CliResponse {
    return try {
      val responseData =
          when (request.command) {
            "status" -> handleStatus()
            "modules" -> handleModules(request)
            "scope" -> handleScope(request)
            "config" -> handleConfig(request)
            "module-config" -> handleModuleConfig(request)
            "db" -> handleDatabase(request)
            "log" -> handleLog(request)
            else -> throw IllegalArgumentException("Unknown command: ${request.command}")
          }
      CliResponse(success = true, data = responseData)
    } catch (e: Exception) {
      CliResponse(success = false, error = e.message ?: "Unknown error occurred")
    }
  }

  private fun handleStatus(): Map<String, Any> {
    return mapOf(
        "Framework Version" to BuildConfig.VERSION_NAME,
        "Version Code" to BuildConfig.VERSION_CODE,
        "API Version" to IXposedService.LIB_API,
        "Enabled Modules" to ModuleDatabase.enabledModules().size,
        "Status Notification" to PreferenceStore.isStatusNotificationEnabled())
  }

  private fun handleModules(request: CliRequest): Any {
    return when (request.action) {
      "ls" -> {
        val enabledOnly = request.options["enabled"] as? Boolean ?: false
        val disabledOnly = request.options["disabled"] as? Boolean ?: false

        // Asked of the configuration, not of the cache. The cache holds what could be *loaded* and
        // is rebuilt asynchronously, so the CLI used to report a module the user had just enabled
        // as disabled, and disagree with both the manager and `ManagerService.getEnabledModules()`.
        val enabledModuleKeys = ModuleDatabase.enabledModules().toSet()
        //  Get all installed modules from the system
        val installed = ConfigCache.getInstalledModules()

        // Map to the CLI view model
        installed
            .mapNotNull { info ->
              val pkg = info.packageName
              val isEnabled = enabledModuleKeys.contains(pkg)

              // Filter based on CLI flags
              if (enabledOnly && !isEnabled) return@mapNotNull null
              if (disabledOnly && isEnabled) return@mapNotNull null

              mapOf(
                  "PACKAGE" to pkg,
                  "UID" to info.uid,
                  "STATUS" to (if (isEnabled) "enabled" else "disabled"))
            }
            .sortedBy { it["PACKAGE"] as String }
      }
      "enable" -> {
        if (request.targets.isEmpty())
            throw IllegalArgumentException("No packages provided to enable.")
        val success = mutableListOf<String>()
        val failed = mutableListOf<String>()
        request.targets.forEach { pkg ->
          if (ModuleDatabase.enableModule(pkg)) success.add(pkg) else failed.add(pkg)
        }
        mapOf("Enabled" to success, "Failed" to failed)
      }
      "disable" -> {
        if (request.targets.isEmpty())
            throw IllegalArgumentException("No packages provided to disable.")
        val success = mutableListOf<String>()
        val failed = mutableListOf<String>()
        request.targets.forEach { pkg ->
          if (ModuleDatabase.disableModule(pkg)) success.add(pkg) else failed.add(pkg)
        }
        mapOf("Disabled" to success, "Failed" to failed)
      }
      else -> throw IllegalArgumentException("Unknown module action: ${request.action}")
    }
  }

  private fun handleScope(request: CliRequest): Any {
    if (request.targets.isEmpty()) throw IllegalArgumentException("Module package name required.")
    val modulePkg = request.targets[0]
    val apps = request.targets.drop(1)

    // staticScope fixes the scope, so the CLI may still read it and take apps out of it, but not
    // put new ones in. Checked here as well as in the database so the answer names the packages.
    fun rejectBeyondStaticScope(apps: List<String>) {
      val claimed = ConfigCache.staticScopeOf(modulePkg) ?: return
      val beyond = apps.map { it.substringBefore('/') }.filterNot { claimed.contains(it) }
      if (beyond.isNotEmpty()) {
        throw IllegalArgumentException(
            "$modulePkg fixes its scope in module.prop, so ${beyond.joinToString()} cannot be " +
                "added. It claims: ${claimed.sorted().joinToString().ifEmpty { "nothing" }}.")
      }
    }

    return when (request.action) {
      "ls" -> {
        val scope =
            ModuleDatabase.getModuleScope(modulePkg)
                ?: throw IllegalArgumentException("Module not found: $modulePkg")
        scope.map { mapOf("APP_PACKAGE" to it.packageName, "USER_ID" to it.userId) }
      }
      "add" -> {
        if (apps.isEmpty()) throw IllegalArgumentException("No target apps provided.")
        rejectBeyondStaticScope(apps)
        val scope = ModuleDatabase.getModuleScope(modulePkg) ?: mutableListOf()

        apps.forEach { appStr ->
          val parts = appStr.split("/")
          val pkg = parts[0]
          val user = parts.getOrNull(1)?.toIntOrNull() ?: 0
          if (scope.none { it.packageName == pkg && it.userId == user }) {
            scope.add(
                ScopeEntry().apply {
                  packageName = pkg
                  userId = user
                })
          }
        }
        ModuleDatabase.setModuleScope(modulePkg, scope)
        "Successfully appended ${apps.size} apps to $modulePkg scope."
      }
      "set" -> {
        if (apps.isEmpty())
            throw IllegalArgumentException("No target apps provided for scope overwrite.")
        rejectBeyondStaticScope(apps)
        val scope = mutableListOf<ScopeEntry>()
        apps.forEach { appStr ->
          val parts = appStr.split("/")
          val pkg = parts[0]
          val user = parts.getOrNull(1)?.toIntOrNull() ?: 0
          scope.add(
              ScopeEntry().apply {
                packageName = pkg
                userId = user
              })
        }
        ModuleDatabase.setModuleScope(modulePkg, scope)
        "Successfully overwrote scope for $modulePkg (${apps.size} apps)."
      }
      "rm" -> {
        if (apps.isEmpty()) throw IllegalArgumentException("No target apps provided to remove.")
        var removedCount = 0
        apps.forEach { appStr ->
          val parts = appStr.split("/")
          val pkg = parts[0]
          val user = parts.getOrNull(1)?.toIntOrNull() ?: 0
          if (ModuleDatabase.removeModuleScope(modulePkg, pkg, user)) removedCount++
        }
        "Successfully removed $removedCount apps from $modulePkg scope."
      }
      else -> throw IllegalArgumentException("Unknown scope action: ${request.action}")
    }
  }

  private fun handleConfig(request: CliRequest): Any {
    val keys = request.targets
    return when (request.action) {
      "get" -> {
        if (keys.isEmpty()) throw IllegalArgumentException("Config key required.")
        val key = keys[0]
        val value =
            when (key) {
              "status-notification" -> ManagerService.isStatusNotificationEnabled()
              "verbose-log" -> ManagerService.isVerboseLogEnabled()
              else -> throw IllegalArgumentException("Unknown config key: $key")
            }
        mapOf("KEY" to key, "VALUE" to value)
      }
      "set" -> {
        if (keys.size < 2) throw IllegalArgumentException("Key and value required.")
        val key = keys[0]
        val value =
            keys[1].toBooleanStrictOrNull()
                ?: throw IllegalArgumentException("Value must be 'true' or 'false'.")

        when (key) {
          "status-notification" -> ManagerService.setStatusNotificationEnabled(value)
          "verbose-log" -> ManagerService.setVerboseLogEnabled(value)
          else -> throw IllegalArgumentException("Unknown config key: $key")
        }
        "Successfully set $key to $value."
      }
      else -> throw IllegalArgumentException("Unknown config action: ${request.action}")
    }
  }

  private fun handleModuleConfig(request: CliRequest): Any {
    val targets = request.targets
    if (targets.isEmpty()) throw IllegalArgumentException("Module ID is required.")
    val moduleId = targets[0]
    val userId = (request.options["user"] as? Number)?.toInt() ?: 0
    val group = (request.options["group"] as? String)?.ifBlank { "default" } ?: "default"
    val host = (request.options["host"] as? String)?.trim()?.takeIf { it.isNotEmpty() }

    return when (request.action) {
      "ls" -> {
        val prefs = PreferenceStore.getEffectiveModulePrefs(moduleId, userId, group)
        val schemaGroup = PreferenceStore.getModuleConfigSchema(moduleId)?.group(group)
        prefs.entries
            .sortedBy { it.key }
            .map { (k, v) ->
              val field = schemaGroup?.fields?.firstOrNull { it.key == k }
              mapOf(
                  "KEY" to k,
                  "TYPE" to (field?.type ?: v.javaClass.simpleName.lowercase()),
                  "VALUE" to (if (v is Set<*>) v.joinToString(",") else v.toString()),
                  "TITLE" to (field?.title ?: ""))
            }
      }
      "set" -> {
        if (targets.size < 3) throw IllegalArgumentException("Module ID, key, and value required.")
        val key = targets[1]
        val rawValue = targets[2]
        val type = (request.options["type"] as? String)?.lowercase() ?: "auto"
        val schema = PreferenceStore.getModuleConfigSchema(moduleId)
        val field = schema?.group(group)?.fields?.firstOrNull { it.key == key }
        val typedValue: Any =
            when {
              field != null && type == "auto" ->
                  schema.coerceValue(field, rawValue)
                      ?: throw IllegalArgumentException("Null value for $key")
              type == "boolean" ->
                  rawValue.toBooleanStrictOrNull()
                      ?: throw IllegalArgumentException("Expected boolean true/false")
              type == "int" ->
                  rawValue.toIntOrNull() ?: throw IllegalArgumentException("Expected 32-bit int")
              type == "long" ->
                  rawValue.toLongOrNull() ?: throw IllegalArgumentException("Expected 64-bit long")
              type == "float" ->
                  rawValue.toFloatOrNull() ?: throw IllegalArgumentException("Expected float")
              type == "string_set" ->
                  java.util.HashSet(
                      if (rawValue.isBlank()) emptyList()
                      else rawValue.split(',').map { it.trim() })
              type == "string" -> rawValue
              else ->
                  rawValue.toBooleanStrictOrNull()
                      ?: rawValue.toIntOrNull()
                      ?: rawValue.toLongOrNull()
                      ?: rawValue
            }
        val diff =
            android.os.Bundle().apply {
              putSerializable("put", java.util.HashMap(mapOf(key to typedValue)))
            }
        if (!PreferenceStore.applyModulePreferenceDiff(moduleId, userId, group, diff)) {
          throw IllegalArgumentException("Failed to update preference $key in $moduleId/$group")
        }
        "Updated $moduleId [$group] $key = $typedValue (user $userId)."
      }
      "rm" -> {
        if (targets.size < 2) throw IllegalArgumentException("Module ID and key required.")
        val key = targets[1]
        val diff =
            android.os.Bundle().apply {
              putSerializable("delete", java.util.HashSet(setOf(key)))
            }
        if (!PreferenceStore.applyModulePreferenceDiff(moduleId, userId, group, diff)) {
          throw IllegalArgumentException("Failed to remove preference $key in $moduleId/$group")
        }
        "Removed $moduleId [$group] $key (user $userId)."
      }
      "files" -> {
        val record =
            ModuleDatabase.moduleRecord(moduleId)?.takeIf { it.source == 1 }
                ?: throw IllegalArgumentException("ZIP module not found: $moduleId")
        ModuleDatabase.userDataFiles(record.mid, userId, host).map { file ->
          mapOf(
              "AREA" to (if (file.namespace.area == 0) "shared" else "host:${file.namespace.host}"),
              "PATH" to file.path,
              "SIZE" to file.size,
              "VERSION" to file.version.take(8))
        }
      }
      "export" -> {
        if (targets.size < 2) throw IllegalArgumentException("Module ID and output path required.")
        val file = File(targets[1])
        file.parentFile?.mkdirs()
        if (file.exists()) file.delete()
        val pfd =
            android.os.ParcelFileDescriptor.open(
                file,
                android.os.ParcelFileDescriptor.MODE_CREATE or
                    android.os.ParcelFileDescriptor.MODE_TRUNCATE or
                    android.os.ParcelFileDescriptor.MODE_WRITE_ONLY)
        if (!org.commposed.daemon.data.ModuleDataStore.exportArchive(moduleId, userId, host, pfd)) {
          file.delete()
          throw IOException("Failed to export data for $moduleId")
        }
        "Exported $moduleId data (user $userId) to ${file.absolutePath}"
      }
      "import" -> {
        if (targets.size < 2) throw IllegalArgumentException("Module ID and input path required.")
        val file = File(targets[1])
        if (!file.isFile) throw FileNotFoundException("Archive not found: ${file.absolutePath}")
        val pfd =
            android.os.ParcelFileDescriptor.open(
                file, android.os.ParcelFileDescriptor.MODE_READ_ONLY)
        if (!org.commposed.daemon.data.ModuleDataStore.importArchive(moduleId, userId, host, pfd)) {
          throw IOException("Failed to import data for $moduleId")
        }
        "Imported $moduleId data (user $userId) from ${file.absolutePath}"
      }
      else -> throw IllegalArgumentException("Unknown module-config action: ${request.action}")
    }
  }

  private fun handleDatabase(request: CliRequest): Any {
    val action = request.action

    return when (action) {
      "backup" -> {
        val path =
            request.targets.firstOrNull()
                ?: throw IllegalArgumentException(
                    "Target path is required for database operations.")
        val dbFile = File(path)
        if (dbFile.exists()) dbFile.delete()

        // VACUUM INTO creates a consistent, defragmented copy without long-term locking.
        ModuleDatabase.dbHelper.writableDatabase.execSQL("VACUUM INTO '$path'")
        "Database backed up successfully to: $path"
      }
      "restore" -> {
        val path =
            request.targets.firstOrNull()
                ?: throw IllegalArgumentException(
                    "Target path is required for database operations.")
        val sourceFile = File(path)
        if (!sourceFile.exists()) throw FileNotFoundException("Source file does not exist: $path")

        val currentDbPath = ModuleDatabase.dbHelper.readableDatabase.path
        ModuleDatabase.dbHelper.close()
        sourceFile.copyTo(File(currentDbPath), overwrite = true)

        ConfigCache.requestCacheUpdate()
        val miscPath = ConfigCache.state.miscPath
        if (miscPath != null)
            PreferenceStore.updateModulePref("lspd", 0, "config", "misc_path", miscPath.toString())

        "Database restored from $path. Daemon state is being refreshed."
      }
      "reset" -> {
        val currentDbPath = ModuleDatabase.dbHelper.readableDatabase.path
        ModuleDatabase.dbHelper.close()

        val dbFile = File(currentDbPath)
        val walFile = File("$currentDbPath-wal")
        val shmFile = File("$currentDbPath-shm")

        val deleted = dbFile.delete()
        if (walFile.exists()) walFile.delete()
        if (shmFile.exists()) shmFile.delete()
        if (!deleted) throw IOException("Failed to delete database file.")

        ConfigCache.requestCacheUpdate()
        val miscPath = ConfigCache.state.miscPath
        if (miscPath != null)
            PreferenceStore.updateModulePref("lspd", 0, "config", "misc_path", miscPath.toString())

        "Database reset successfully. Schema recreated."
      }
      else -> throw IllegalArgumentException("Unknown database action: ${request.action}")
    }
  }

  private fun handleLog(request: CliRequest): Any {
    return when (request.action) {
      "clear" -> {
        val verbose = request.options["verbose"] as? Boolean ?: false
        ManagerService.startNewLogPart(verbose)
        "Logs cleared successfully."
      }
      // "stream" is handled in SystemServerService.kt to attach the FileDescriptor
      else -> throw IllegalArgumentException("Unknown log action: ${request.action}")
    }
  }
}
