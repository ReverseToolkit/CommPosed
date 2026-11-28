package org.commposed.daemon.data

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import android.os.Bundle
import java.io.Serializable
import org.apache.commons.lang3.SerializationUtilsX
import org.commposed.daemon.ipc.InjectedModuleService

private const val TAG = "CommPosedPreferenceStore"

object PreferenceStore {

  fun getModuleConfigSchema(packageName: String): ZipModuleArchive.ConfigSchema? {
    val version = ModuleDatabase.zipModule(packageName) ?: return null
    val configPath = version.manifest.config ?: return null
    return runCatching {
        val (_, resource) =
          ModuleResourceStore.resource(version.manifest.id, version.manifest.revision, configPath)
        if (resource.size !in 1..65536L) return null
        val bytes =
          ModuleResourceStore.read(
            version.manifest.id,
            version.manifest.revision,
            configPath,
            0,
            resource.size.toInt(),
          )
        ZipModuleArchive.parseConfigSchema(bytes.toString(Charsets.UTF_8))
      }
      .getOrNull()
  }

  fun getEffectiveModulePrefs(
      packageName: String,
      userId: Int,
      group: String,
      db: SQLiteDatabase = ModuleDatabase.dbHelper.readableDatabase,
  ): Map<String, Any> {
    val defaults = getModuleConfigSchema(packageName)?.defaultsFor(group).orEmpty()
    val stored = getModulePrefs(packageName, userId, group, db)
    if (defaults.isEmpty()) return stored
    return LinkedHashMap<String, Any>(defaults).apply { putAll(stored) }
  }

  fun getModulePrefGroups(
      packageName: String,
      userId: Int,
      db: SQLiteDatabase = ModuleDatabase.dbHelper.readableDatabase,
  ): Set<String> {
    val groups = LinkedHashSet<String>()
    getModuleConfigSchema(packageName)?.groups?.forEach { groups.add(it.name) }
    db.query(
            true,
            "configs",
            arrayOf("`group`"),
            "module_pkg_name = ? AND user_id = ?",
            arrayOf(packageName, userId.toString()),
            null,
            null,
            "`group`",
            null)
        .use { cursor ->
          while (cursor.moveToNext()) {
            groups.add(cursor.getString(0))
          }
        }
    return groups
  }

  @Suppress("DEPRECATION", "UNCHECKED_CAST")
  fun applyModulePreferenceDiff(
      packageName: String,
      userId: Int,
      group: String,
      diff: Bundle,
  ): Boolean {
    if (packageName == "lspd" || group.isBlank() || userId < 0) return false
    val schema = getModuleConfigSchema(packageName)
    val schemaGroup = schema?.group(group)
    val values = LinkedHashMap<String, Any?>()
    val clear = diff.getBoolean("clear", false)
    val deletedKeys = HashSet<String>()
    val putMap = HashMap<String, Any>()

    diff.getSerializable("delete")?.let { deletes ->
      (deletes as? Set<*>)?.forEach { k ->
        val key = k as? String ?: return false
        values[key] = null
        deletedKeys.add(key)
      }
    }
    diff.getSerializable("put")?.let { puts ->
      (puts as? Map<*, *>)?.forEach { (k, v) ->
        val key = k as? String ?: return false
        val field = schemaGroup?.fields?.firstOrNull { it.key == key }
        val coerced =
          if (field != null) {
            runCatching { schema.coerceValue(field, v) }.getOrElse { return false }
          } else {
            when (v) {
              is Boolean,
              is Int,
              is Long,
              is Float,
              is String -> v
              is Set<*> -> java.util.HashSet(v.map { it?.toString() ?: return false })
              else -> return false
            }
          }
        values[key] = coerced
        if (coerced != null) putMap[key] = coerced else deletedKeys.add(key)
      }
    }

    if (clear) {
      deleteModulePrefs(packageName, userId, group)
    }
    if (values.isNotEmpty()) {
      updateModulePrefs(packageName, userId, group, values)
    }

    // Recompute effective map for keys that were deleted or cleared when schema defaults exist,
    // so live hooked processes revert to schema defaults rather than null.
    val defaults = schema?.defaultsFor(group).orEmpty()
    if (defaults.isNotEmpty()) {
      if (clear) {
        for ((k, defVal) in defaults) {
          if (k !in putMap && k !in deletedKeys) putMap[k] = defVal
        }
      }
      for (delKey in deletedKeys.toList()) {
        val defVal = defaults[delKey]
        if (defVal != null) {
          deletedKeys.remove(delKey)
          putMap[delKey] = defVal
        }
      }
    }

    val notifyBundle =
      Bundle().apply {
        if (clear) putBoolean("clear", true)
        if (deletedKeys.isNotEmpty()) putSerializable("delete", deletedKeys)
        if (putMap.isNotEmpty()) putSerializable("put", putMap)
      }
    InjectedModuleService.notifyUpdated(packageName, group, userId, notifyBundle)
    return true
  }

  fun getModulePrefs(
      packageName: String,
      userId: Int,
      group: String,
      db: SQLiteDatabase = ModuleDatabase.dbHelper.readableDatabase
  ): Map<String, Any> {
    val result = mutableMapOf<String, Any>()

    db.query(
            "configs",
            arrayOf("`key`", "data"),
            "module_pkg_name = ? AND user_id = ? AND `group` = ?",
            arrayOf(packageName, userId.toString(), group),
            null,
            null,
            null)
        .use { cursor -> // We only close the cursor
          while (cursor.moveToNext()) {
            val key = cursor.getString(0)
            val blob = cursor.getBlob(1)
            val obj = SerializationUtilsX.deserialize<Any>(blob)
            if (obj != null) result[key] = obj
          }
        }
    return result
  }

  fun updateModulePref(moduleName: String, userId: Int, group: String, key: String, value: Any?) {
    updateModulePrefs(moduleName, userId, group, mapOf(key to value))
  }

  fun updateModulePrefs(moduleName: String, userId: Int, group: String, diff: Map<String, Any?>) {
    val db = ModuleDatabase.dbHelper.writableDatabase
    db.beginTransaction()
    try {
      for ((key, value) in diff) {
        if (value is java.io.Serializable) {
          val values =
              ContentValues().apply {
                put("`group`", group)
                put("`key`", key)
                put("data", SerializationUtilsX.serialize(value))
                put("module_pkg_name", moduleName)
                put("user_id", userId.toString())
              }
          db.insertWithOnConflict("configs", null, values, SQLiteDatabase.CONFLICT_REPLACE)
        } else {
          db.delete(
              "configs",
              "module_pkg_name=? AND user_id=? AND `group`=? AND `key`=?",
              arrayOf(moduleName, userId.toString(), group, key))
        }
      }
      db.setTransactionSuccessful()
    } finally {
      db.endTransaction()
    }
  }

  fun deleteModulePrefs(moduleName: String, userId: Int? = null, group: String? = null) {
    val db = ModuleDatabase.dbHelper.writableDatabase
    val whereClause = StringBuilder("module_pkg_name = ?")
    val whereArgs = mutableListOf(moduleName)

    if (userId != null) {
      whereClause.append(" AND user_id = ?")
      whereArgs.add(userId.toString())
    }

    if (group != null) {
      whereClause.append(" AND `group` = ?")
      whereArgs.add(group)
    }

    db.delete("configs", whereClause.toString(), whereArgs.toTypedArray())
  }

  fun isStatusNotificationEnabled(): Boolean =
      getModulePrefs("lspd", 0, "config")["enable_status_notification"] as? Boolean ?: true

  fun setStatusNotification(enabled: Boolean) =
      updateModulePref("lspd", 0, "config", "enable_status_notification", enabled)

  fun isVerboseLogEnabled(): Boolean =
      getModulePrefs("lspd", 0, "config")["enable_verbose_log"] as? Boolean ?: true

  fun setVerboseLog(enabled: Boolean) =
      updateModulePref("lspd", 0, "config", "enable_verbose_log", enabled)

  fun isScopeRequestBlocked(pkg: String): Boolean =
      (getModulePrefs("lspd", 0, "config")["scope_request_blocked"] as? Set<*>)?.contains(pkg) ==
          true
}
