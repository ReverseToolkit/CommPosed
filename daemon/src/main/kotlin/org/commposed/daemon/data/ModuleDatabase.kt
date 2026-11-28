package org.commposed.daemon.data

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import com.google.gson.Gson
import org.commposed.daemon.system.NotificationManager
import org.commposed.daemon.system.getInstalledPackagesFromAllUsers
import org.commposed.ipc.ScopeEntry
import org.commposed.ipc.ZipModuleInfo
import org.commposed.util.Log

private const val TAG = "CommPosedModuleDatabase"

/**
 * The module configuration: what the user asked for.
 *
 * This is the source of truth, and the only thing here that talks to the database. It answers the
 * questions a manager asks — is this module enabled, what is its scope, does it auto-include — and
 * it performs every write.
 *
 * The distinction from [ConfigCache] is the whole point of splitting them, and getting it wrong has
 * already cost one bug. There are two different notions of "module" in this daemon:
 *
 * * **Configuration**, here: what was asked for. Cheap, transactional, and it must always answer a
 *   reader with the reader's own writes already applied.
 * * **Realisation**, in [ConfigCache]: what can actually be loaded into a process right now — the
 *   resolved APK path, the parsed DEX, the app id. Expensive to build (package manager calls, zip
 *   reads and DEX parsing; measured at 39 ms for five modules) and therefore rebuilt off the binder
 *   thread, coalesced, and *eventually* consistent.
 *
 * `enabledModules()` used to be answered from the realisation, which is a configuration question
 * asked of a store that is allowed to lag. The manager enabled a module, read back immediately, and
 * was told the state from before its own write. Every other configuration query already read the
 * database; that one line was the outlier, which is why the symptom was so hard to place.
 *
 * The database handle lives here rather than in the cache so the dependency points the right way:
 * the realisation is derived *from* the configuration, and a config query cannot be written inside
 * the cache without deliberately reaching over here for a database to use.
 */
object ModuleDatabase {

  /** The one database handle. [ConfigCache], [PreferenceStore] and the CLI all borrow it. */
  val dbHelper = Database()

  private val gson = Gson()

  data class ModuleRecord(
    val mid: Long,
    val source: Int,
    val revision: String?,
    val path: String,
    val enabled: Boolean,
  )

  data class ZipVersion(
    val manifest: ZipModuleArchive.Manifest,
    val path: String,
    val nativeRoot: String?,
    val createdAt: Long,
  )

  data class InstallTaskRow(
    val id: String,
    val requestId: String,
    val state: Int,
    val createdAt: Long,
    val payload: String,
  )

  fun moduleRecord(id: String, db: SQLiteDatabase = dbHelper.readableDatabase): ModuleRecord? =
    db
      .rawQuery(
        "SELECT mid,source_type,active_revision,apk_path,enabled FROM modules WHERE module_pkg_name=?",
        arrayOf(id),
      )
      .use {
        if (!it.moveToFirst()) null
        else
          ModuleRecord(
            it.getLong(0),
            it.getInt(1),
            it.getString(2),
            it.getString(3),
            it.getInt(4) != 0,
          )
      }

  fun zipVersion(id: String, revision: String): ZipVersion? =
    dbHelper.readableDatabase
      .rawQuery(
        "SELECT manifest,archive_path,native_root,created_at FROM zip_versions WHERE module_id=? AND revision=?",
        arrayOf(id, revision),
      )
      .use {
        if (!it.moveToFirst()) null
        else
          ZipVersion(
            gson.fromJson(it.getString(0), ZipModuleArchive.Manifest::class.java),
            it.getString(1),
            it.getString(2),
            it.getLong(3),
          )
      }

  fun zipModule(id: String): ZipVersion? =
    moduleRecord(id)?.takeIf { it.source == 1 }?.revision?.let { zipVersion(id, it) }

  fun zipModules(): List<ZipModuleInfo> =
    dbHelper.readableDatabase
      .rawQuery(
        "SELECT module_pkg_name FROM modules WHERE source_type=1 ORDER BY module_pkg_name",
        null,
      )
      .use { cursor ->
        buildList {
          while (cursor.moveToNext()) zipModule(cursor.getString(0))?.let { add(zipInfo(it)) }
        }
      }

  fun zipInfo(version: ZipVersion): ZipModuleInfo =
    ZipModuleInfo().apply {
      val manifest = version.manifest
      moduleId = manifest.id
      name = manifest.name
      this.version = manifest.version
      versionCode = manifest.versionCode
      description = manifest.description
      author = manifest.author
      revision = manifest.revision
      icon = manifest.icon
      config = manifest.config
      publishedRevision = ConfigCache.state.modules[manifest.id]?.revision
      minApiVersion = manifest.minApiVersion
      targetApiVersion = manifest.targetApiVersion
      staticScope = manifest.staticScope
      nativeLibraries = manifest.hasNativeLibraries
      loadFailure = ConfigCache.state.unloadable[manifest.id] ?: 0
      declaredScope = manifest.scope.toTypedArray()
      enabled = moduleRecord(manifest.id)?.enabled == true
      installedAt = version.createdAt
    }

  fun installTasks(): List<InstallTaskRow> =
    dbHelper.readableDatabase
      .rawQuery("SELECT task_id,request_id,state,created_at,payload FROM zip_install_tasks", null)
      .use { cursor ->
        buildList {
          while (cursor.moveToNext()) add(
            InstallTaskRow(
              cursor.getString(0),
              cursor.getString(1),
              cursor.getInt(2),
              cursor.getLong(3),
              cursor.getString(4),
            )
          )
        }
      }

  fun saveInstallTask(row: InstallTaskRow, db: SQLiteDatabase = dbHelper.writableDatabase) {
    db
      .insertWithOnConflict(
        "zip_install_tasks",
        null,
        ContentValues().apply {
          put("task_id", row.id)
          put("request_id", row.requestId)
          put("state", row.state)
          put("created_at", row.createdAt)
          put("payload", row.payload)
        },
        SQLiteDatabase.CONFLICT_REPLACE,
      )
      .also { check(it != -1L) }
  }

  fun pruneInstallTasks(cutoff: Long) {
    dbHelper.writableDatabase.execSQL(
      "DELETE FROM zip_install_tasks WHERE state>=4 AND (created_at<? OR task_id NOT IN (SELECT task_id FROM zip_install_tasks ORDER BY created_at DESC LIMIT 1000))",
      arrayOf(cutoff),
    )
  }

  /** Files are durable before this transaction; configuration and task result move together. */
  fun commitZipVersion(version: ZipVersion, expected: ModuleRecord?, task: InstallTaskRow) {
    val manifest = version.manifest
    val db = dbHelper.writableDatabase
    db.beginTransaction()
    try {
      val current = moduleRecord(manifest.id, db)
      check(
        current?.mid == expected?.mid &&
          current?.source == expected?.source &&
          current?.revision == expected?.revision
      ) {
        "STALE_STATE"
      }
      check(current == null || current.source == 1) { "SOURCE_CONFLICT" }
      val now = System.currentTimeMillis()
      current
        ?.revision
        ?.takeIf { it != manifest.revision }
        ?.let { previous ->
          db.execSQL(
            "UPDATE zip_versions SET retired_boot_id=? WHERE module_id=? AND revision=?",
            arrayOf(FileSystem.bootId, manifest.id, previous),
          )
        }
      val values =
        ContentValues().apply {
          put("module_id", manifest.id)
          put("revision", manifest.revision)
          put("manifest", gson.toJson(manifest.copy(resources = emptyList())))
          put("archive_path", version.path)
          put("native_root", version.nativeRoot)
          put("created_at", version.createdAt)
          put("activated_at", now)
          putNull("retired_boot_id")
        }
      check(
        db.insertWithOnConflict("zip_versions", null, values, SQLiteDatabase.CONFLICT_REPLACE) !=
          -1L
      )
      val module =
        ContentValues().apply {
          put("module_pkg_name", manifest.id)
          put("apk_path", version.path)
          put("source_type", 1)
          put("active_revision", manifest.revision)
        }
      if (current == null) check(db.insertOrThrow("modules", null, module) != -1L)
      else check(db.update("modules", module, "mid=?", arrayOf(current.mid.toString())) == 1)
      if (manifest.staticScope) {
        val mid = moduleRecord(manifest.id, db)!!.mid
        val placeholders = manifest.scope.joinToString(",") { "?" }
        db.delete(
          "scope",
          "mid=? AND app_pkg_name NOT IN ($placeholders)",
          arrayOf(mid.toString(), *manifest.scope.toTypedArray()),
        )
      }
      saveInstallTask(task, db)
      db.setTransactionSuccessful()
    } finally {
      db.endTransaction()
    }
    ConfigCache.requestCacheUpdate()
  }

  fun retireZipModule(id: String): Boolean {
    val db = dbHelper.writableDatabase
    db.beginTransaction()
    try {
      if (moduleRecord(id, db)?.source != 1) return false
      db.execSQL(
        "UPDATE zip_versions SET retired_boot_id=COALESCE(retired_boot_id,?) WHERE module_id=?",
        arrayOf(FileSystem.bootId, id),
      )
      check(db.delete("modules", "module_pkg_name=? AND source_type=1", arrayOf(id)) == 1)
      db.setTransactionSuccessful()
    } finally {
      db.endTransaction()
    }
    ConfigCache.requestCacheUpdate()
    return true
  }

  fun reclaimableZipVersions(): List<ZipVersion> =
    dbHelper.readableDatabase
      .rawQuery(
        """
      SELECT v.manifest,v.archive_path,v.native_root,v.created_at FROM zip_versions v
      WHERE v.retired_boot_id IS NOT NULL AND v.retired_boot_id != ?
      AND NOT EXISTS(SELECT 1 FROM modules m WHERE m.module_pkg_name=v.module_id AND m.source_type=1 AND m.active_revision=v.revision)
      AND (NOT EXISTS(SELECT 1 FROM modules m WHERE m.module_pkg_name=v.module_id AND m.source_type=1)
           OR v.revision != (SELECT p.revision FROM zip_versions p WHERE p.module_id=v.module_id AND p.retired_boot_id IS NOT NULL ORDER BY p.activated_at DESC LIMIT 1))
      """,
        arrayOf(FileSystem.bootId),
      )
      .use { cursor ->
        buildList {
          while (cursor.moveToNext()) add(
            ZipVersion(
              gson.fromJson(cursor.getString(0), ZipModuleArchive.Manifest::class.java),
              cursor.getString(1),
              cursor.getString(2),
              cursor.getLong(3),
            )
          )
        }
      }

  fun forgetZipVersion(id: String, revision: String) {
    dbHelper.writableDatabase.delete(
      "zip_versions",
      "module_id=? AND revision=?",
      arrayOf(id, revision),
    )
  }

  data class DataNamespace(val mid: Long, val user: String, val area: Int, val host: String) {
    fun args() = arrayOf(mid.toString(), user, area.toString(), host)
  }

  data class DataFile(
    val namespace: DataNamespace,
    val path: String,
    val blob: String,
    val version: String,
    val size: Long,
    val sha256: String,
  )

  private const val DATA_NAMESPACE = "mid=? AND user_identity=? AND area=? AND host=?"

  fun dataEpoch(mid: Long, user: String): String {
    val db = dbHelper.writableDatabase
    db
      .rawQuery(
        "SELECT epoch FROM module_data_epochs WHERE mid=? AND user_identity=?",
        arrayOf(mid.toString(), user),
      )
      .use {
        if (it.moveToFirst()) return it.getString(0)
      }
    db.insertWithOnConflict(
      "module_data_epochs",
      null,
      ContentValues().apply {
        put("mid", mid)
        put("user_identity", user)
        put("epoch", java.util.UUID.randomUUID().toString())
      },
      SQLiteDatabase.CONFLICT_IGNORE,
    )
    return db
      .rawQuery(
        "SELECT epoch FROM module_data_epochs WHERE mid=? AND user_identity=?",
        arrayOf(mid.toString(), user),
      )
      .use {
        check(it.moveToFirst())
        it.getString(0)
      }
  }

  fun dataFile(namespace: DataNamespace, path: String): DataFile? =
    dbHelper.readableDatabase
      .rawQuery(
        "SELECT path,blob,version,size,sha256 FROM module_data_files WHERE $DATA_NAMESPACE AND path=?",
        arrayOf(*namespace.args(), path),
      )
      .use {
        if (!it.moveToFirst()) null
        else
          DataFile(
            namespace,
            it.getString(0),
            it.getString(1),
            it.getString(2),
            it.getLong(3),
            it.getString(4),
          )
      }

  fun listDataFiles(
    namespace: DataNamespace,
    prefix: String,
    after: String,
    limit: Int,
  ): List<DataFile> =
    dbHelper.readableDatabase
      .rawQuery(
        "SELECT path,blob,version,size,sha256 FROM module_data_files WHERE $DATA_NAMESPACE AND substr(CAST(path AS BLOB),1,?)=CAST(? AS BLOB) AND path>? ORDER BY path LIMIT ?",
        arrayOf(
          *namespace.args(),
          prefix.toByteArray(Charsets.UTF_8).size.toString(),
          prefix,
          after,
          limit.toString(),
        ),
      )
      .use { cursor ->
        buildList {
          while (cursor.moveToNext()) add(
            DataFile(
              namespace,
              cursor.getString(0),
              cursor.getString(1),
              cursor.getString(2),
              cursor.getLong(3),
              cursor.getString(4),
            )
          )
        }
      }

  fun putDataFile(file: DataFile, expected: String): Boolean {
    val db = dbHelper.writableDatabase
    db.beginTransaction()
    try {
      if ((dataFile(file.namespace, file.path)?.version ?: "") != expected) return false
      val values =
        ContentValues().apply {
          put("mid", file.namespace.mid)
          put("user_identity", file.namespace.user)
          put("area", file.namespace.area)
          put("host", file.namespace.host)
          put("path", file.path)
          put("blob", file.blob)
          put("version", file.version)
          put("size", file.size)
          put("sha256", file.sha256)
        }
      check(
        db.insertWithOnConflict(
          "module_data_files",
          null,
          values,
          SQLiteDatabase.CONFLICT_REPLACE,
        ) != -1L
      )
      db.setTransactionSuccessful()
      return true
    } finally {
      db.endTransaction()
    }
  }

  fun forcePutDataFile(file: DataFile): DataFile? {
    val db = dbHelper.writableDatabase
    db.beginTransaction()
    try {
      val previous = dataFile(file.namespace, file.path)
      val values =
        ContentValues().apply {
          put("mid", file.namespace.mid)
          put("user_identity", file.namespace.user)
          put("area", file.namespace.area)
          put("host", file.namespace.host)
          put("path", file.path)
          put("blob", file.blob)
          put("version", file.version)
          put("size", file.size)
          put("sha256", file.sha256)
        }
      check(
        db.insertWithOnConflict(
          "module_data_files",
          null,
          values,
          SQLiteDatabase.CONFLICT_REPLACE,
        ) != -1L
      )
      db.setTransactionSuccessful()
      return previous
    } finally {
      db.endTransaction()
    }
  }

  fun deleteDataFile(file: DataFile, expected: String): Boolean =
    dbHelper.writableDatabase.delete(
      "module_data_files",
      "$DATA_NAMESPACE AND path=? AND version=?",
      arrayOf(*file.namespace.args(), file.path, expected),
    ) == 1

  fun referencedDataBlobs(): Set<String> =
    dbHelper.readableDatabase.rawQuery("SELECT blob FROM module_data_files", null).use { cursor ->
      buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) }
    }

  fun userDataFiles(mid: Long, userId: Int, host: String?): List<DataFile> =
    dbHelper.readableDatabase
      .rawQuery(
        if (host == null)
          "SELECT user_identity,area,host,path,blob,version,size,sha256 FROM module_data_files WHERE mid=? AND user_identity LIKE ? ORDER BY area,host,path"
        else
          "SELECT user_identity,area,host,path,blob,version,size,sha256 FROM module_data_files WHERE mid=? AND user_identity LIKE ? AND area=1 AND host=? ORDER BY path",
        if (host == null) arrayOf(mid.toString(), "$userId-%")
        else arrayOf(mid.toString(), "$userId-%", host),
      )
      .use { cursor ->
        buildList {
          while (cursor.moveToNext()) {
            val ns =
              DataNamespace(
                mid,
                cursor.getString(0),
                cursor.getInt(1),
                cursor.getString(2),
              )
            add(
              DataFile(
                ns,
                cursor.getString(3),
                cursor.getString(4),
                cursor.getString(5),
                cursor.getLong(6),
                cursor.getString(7),
              )
            )
          }
        }
      }

  fun clearData(mid: Long, userId: Int, host: String?) {
    val db = dbHelper.writableDatabase
    db.beginTransaction()
    try {
      val args = arrayOf(mid.toString(), "$userId-%")
      val where = "mid=? AND user_identity LIKE ?"
      db.delete(
        "module_data_files",
        if (host == null) where else "$where AND area=1 AND host=?",
        if (host == null) args else arrayOf(*args, host),
      )
      val epochPattern = if (host == null) "$userId-%" else "$userId-%/$host"
      db.execSQL(
        "UPDATE module_data_epochs SET epoch=? WHERE mid=? AND user_identity LIKE ?",
        arrayOf(java.util.UUID.randomUUID().toString(), mid.toString(), epochPattern),
      )
      db.setTransactionSuccessful()
    } finally {
      db.endTransaction()
    }
  }

  fun getModuleScope(packageName: String): MutableList<ScopeEntry>? {
    if (packageName == "lspd") return null
    val result = mutableListOf<ScopeEntry>()
    dbHelper.readableDatabase
      .query(
        "scope INNER JOIN modules ON scope.mid = modules.mid",
        arrayOf("app_pkg_name", "user_id"),
        "modules.module_pkg_name = ?",
        arrayOf(packageName),
        null,
        null,
        null,
      )
      .use { cursor ->
        while (cursor.moveToNext()) {
          result.add(
            ScopeEntry().apply {
              this.packageName = cursor.getString(0)
              this.userId = cursor.getInt(1)
            }
          )
        }
      }
    return result
  }

  /**
   * Whether this copy of the module takes every newly installed app.
   *
   * Per user: a module two profiles hold is two copies with two scopes, and the column this
   * replaces held one answer for the whole device.
   */
  fun getIncludeNewApps(packageName: String, userId: Int): Boolean {
    if (packageName == "lspd") return false

    return dbHelper.readableDatabase
      .rawQuery(
        """
        SELECT 1 FROM auto_include a
        JOIN modules m ON m.mid = a.mid
        WHERE m.module_pkg_name = ? AND a.user_id = ?
        """
          .trimIndent(),
        arrayOf(packageName, userId.toString()),
      )
      .use { it.moveToFirst() }
  }

  /**
   * The modules auto-including in [userId], the user an app has just been installed into. A module
   * wanting new apps in a work profile is not asking for the owner's.
   */
  fun modulesIncludingNewApps(userId: Int): List<String> {
    val result = mutableListOf<String>()
    dbHelper.readableDatabase
      .rawQuery(
        """
        SELECT m.module_pkg_name FROM auto_include a
        JOIN modules m ON m.mid = a.mid
        WHERE a.user_id = ?
        """
          .trimIndent(),
        arrayOf(userId.toString()),
      )
      .use { cursor ->
        while (cursor.moveToNext()) {
          val pkgName = cursor.getString(0)
          if (pkgName != "lspd") result.add(pkgName)
        }
      }
    return result
  }

  /** One enabled module, as configured. The path is what was last resolved, and may be stale. */
  data class EnabledModuleRow(val packageName: String, val apkPath: String?)

  /** One line of a module's scope: which app, for which user. */
  data class ScopeRow(val appPackage: String, val modulePackage: String, val userId: Int)

  /**
   * The rows [ConfigCache] rebuilds itself from.
   *
   * Returned as data rather than as a cursor so that the SQL stays on this side of the line. The
   * cache turns these into loadable modules — resolving paths, parsing DEX — which is its job; it
   * has no business also knowing the shape of the tables.
   */
  fun enabledModuleRows(): List<EnabledModuleRow> {
    val rows = mutableListOf<EnabledModuleRow>()
    dbHelper.readableDatabase
      .query(
        "modules",
        arrayOf("module_pkg_name", "apk_path"),
        "enabled = 1",
        null,
        null,
        null,
        null,
      )
      .use { cursor ->
        while (cursor.moveToNext()) {
          rows += EnabledModuleRow(cursor.getString(0), cursor.getString(1))
        }
      }
    return rows
  }

  /** Every scope line belonging to an enabled module. */
  fun enabledScopeRows(): List<ScopeRow> {
    val rows = mutableListOf<ScopeRow>()
    dbHelper.readableDatabase
      .query(
        "scope INNER JOIN modules ON scope.mid = modules.mid",
        arrayOf("app_pkg_name", "module_pkg_name", "user_id"),
        "enabled = 1",
        null,
        null,
        null,
        null,
      )
      .use { cursor ->
        while (cursor.moveToNext()) {
          rows += ScopeRow(cursor.getString(0), cursor.getString(1), cursor.getInt(2))
        }
      }
    return rows
  }

  /**
   * Whether any enabled module names [appPackage] as a target, in any user.
   *
   * Asked of the configuration rather than of [ConfigCache], because the cache cannot answer it.
   * Its scope map is keyed by uid, and a package that was uninstalled and installed again comes
   * back under a *new* one — while the row here, keyed by name, has been waiting for it the whole
   * time. Matching the cache by uid therefore said "not a target" about the one case that most
   * needs a rebuild, and the app stayed unhooked until something unrelated rebuilt the cache.
   */
  fun isEnabledScopeTarget(appPackage: String): Boolean =
    dbHelper.readableDatabase
      .query(
        "scope INNER JOIN modules ON scope.mid = modules.mid",
        arrayOf("1"),
        "app_pkg_name = ? AND enabled = 1",
        arrayOf(appPackage),
        null,
        null,
        null,
        "1",
      )
      .use { it.moveToFirst() }

  /** Enabled modules scoped to the system framework, with the path last resolved for each. */
  fun systemServerModuleRows(): List<EnabledModuleRow> {
    val rows = mutableListOf<EnabledModuleRow>()
    dbHelper.readableDatabase
      .query(
        "scope INNER JOIN modules ON scope.mid = modules.mid",
        arrayOf("module_pkg_name", "apk_path"),
        "app_pkg_name=? AND enabled=1",
        arrayOf("system"),
        null,
        null,
        null,
      )
      .use { cursor ->
        while (cursor.moveToNext()) {
          rows += EnabledModuleRow(cursor.getString(0), cursor.getString(1))
        }
      }
    return rows
  }

  /**
   * Which modules are enabled, straight from the database.
   *
   * Deliberately not from [ConfigCache]: that cache is rebuilt asynchronously — a write only
   * *requests* an update through a conflated channel — so anyone asking immediately after enabling
   * a module was told the state from before their own write. The manager does exactly that: it
   * writes, then re-reads to confirm, and the stale answer overwrote what it had correctly recorded
   * itself. The row stayed in the wrong section until the app was restarted, at which point the
   * cache had long since caught up and everything looked fine.
   *
   * The cache is still what the injection path reads, which is what it is for — it carries the
   * resolved apk paths and scopes that this query deliberately does not.
   */
  fun removeUserData(userId: Int) {
    val db = dbHelper.writableDatabase
    db.beginTransaction()
    try {
      for (table in listOf("module_data_files", "module_data_epochs")) {
        db.delete(table, "user_identity LIKE ?", arrayOf("$userId-%"))
      }
      for (table in listOf("scope", "auto_include", "configs")) {
        db.delete(table, "user_id=?", arrayOf(userId.toString()))
      }
      db.setTransactionSuccessful()
    } finally {
      db.endTransaction()
    }
  }

  fun enabledModules(): Array<String> {
    val names = mutableListOf<String>()
    dbHelper.readableDatabase
      .query("modules", arrayOf("module_pkg_name"), "enabled = 1", null, null, null, null)
      .use { cursor ->
        while (cursor.moveToNext()) names += cursor.getString(0)
      }
    return names.toTypedArray()
  }

  fun enableModule(packageName: String): Boolean {
    if (packageName == "lspd") return false
    val record = moduleRecord(packageName)
    if (record?.source != 1) {
      val paths =
        org.commposed.daemon.system.packageManager
          ?.getInstalledPackagesFromAllUsers(0, false)
          .orEmpty()
          .filter { it.packageName == packageName }
          .mapNotNull { it.applicationInfo?.sourceDir }
      if (paths.none(FileSystem::supportsModernModule)) return false
    }
    val db = dbHelper.writableDatabase
    var changed = false

    // First, check if it exists. If not, we need to "discover" it.
    val exists =
      db
        .compileStatement("SELECT COUNT(*) FROM modules WHERE module_pkg_name = ?")
        .apply { bindString(1, packageName) }
        .simpleQueryForLong() > 0
    if (!exists) {
      val values =
        ContentValues().apply {
          put("module_pkg_name", packageName)
          put("apk_path", "") // defer to cache updating
          put("enabled", 1)
        }
      // `insert` answers -1 rather than throwing: it catches the SQLException itself and logs one
      // line. Taking that for granted reported a write that never landed as a success, and the
      // caller acted on it — the manager left its switch on, and the shade's "not activated yet"
      // notice was cancelled for a module the database had no row for.
      changed = db.insert("modules", null, values) != -1L
    } else {
      val values =
        ContentValues().apply {
          put("enabled", 1)
          put("unsupported_legacy", 0)
        }
      changed = db.update("modules", values, "module_pkg_name = ?", arrayOf(packageName)) > 0
    }

    if (changed) {
      ConfigCache.requestCacheUpdate()
      // The shade may be telling the user this module "is not activated yet". It has just been
      // activated, and nothing else was ever going to take that notice down: it is only marked
      // auto-cancel, which fires when it is tapped, and the sole cancel path belonged to the scope
      // prompt. The manager cannot do it either — the AIDL exposes no cancel, and a parasitic
      // manager could not cancel a notification posted as "android" in any case.
      //
      // It lives here, at the data layer, rather than in ManagerService because this function is
      // where the activations that go through the module table converge: the manager's toggle
      // (ManagerService.enableModule), the socket CLI's `modules enable`, a manager backup restore
      // — which replays what it read one setModuleEnabled at a time — and setModuleScope's
      // implicit enable below. Putting it one level up would cover the manager alone and leave the
      // other three lying to the user. Reaching out of the database for it is the same reach
      // requestCacheUpdate() above already makes, and for the same reason — a row changed, and
      // something outside has to be told.
      //
      // Not *every* activation, though, and the exception is worth knowing: the socket CLI's
      // `db restore` copies a whole database file over the live one and calls nothing here, so a
      // module the restored file has enabled keeps a stale "not activated yet" notice in the shade
      // until something touches it again. That is a root-shell command that replaces the
      // configuration wholesale, and the notice is one of several things it does not reconcile.
      NotificationManager.cancelModuleUpdated(packageName)
    }
    return changed
  }

  fun disableModule(packageName: String): Boolean {
    if (packageName == "lspd") return false
    val values = ContentValues().apply { put("enabled", 0) }
    val changed =
      dbHelper.writableDatabase.update(
        "modules",
        values,
        "module_pkg_name = ?",
        arrayOf(packageName),
      ) > 0
    if (changed) ConfigCache.requestCacheUpdate()
    return changed
  }

  fun setModuleScope(packageName: String, scope: MutableList<ScopeEntry>): Boolean {
    // Last line of defence for staticScope. The manager, the socket CLI, a backup restore and a
    // module's own requestScope all end up here, so refusing here covers every one of them.
    ConfigCache.staticScopeOf(packageName)?.let { claimed ->
      val beyond = scope.map { it.packageName }.distinct().filterNot { claimed.contains(it) }
      if (beyond.isNotEmpty()) {
        Log.w(TAG, "$packageName fixes its scope; refusing to add ${beyond.joinToString()}")
        return false
      }
    }
    if (!enableModule(packageName)) return false
    val db = dbHelper.writableDatabase
    db.beginTransaction()
    try {
      val mid =
        db
          .compileStatement("SELECT mid FROM modules WHERE module_pkg_name = ?")
          .apply { bindString(1, packageName) }
          .simpleQueryForLong()
      db.delete("scope", "mid = ?", arrayOf(mid.toString()))

      val values = ContentValues().apply { put("mid", mid) }
      for (app in scope) {
        // A module is one package, one APK and one scope set for the whole device — Android cannot
        // hold two different builds under one package name, so there is nothing here to key by
        // user. What [ScopeEntry.userId] names is the *target*: which installed instance of
        // [ScopeEntry.packageName] this row points at. `ConfigCache` refuses to expand a row whose
        // user does not hold the module, which is what keeps a module installed for one user out of
        // another user's processes.
        //
        // The system server is the exception and is stored against user 0 whoever asked for it: it
        // is one process for the whole device belonging to no user, so a module in a work profile
        // hooking the framework is hooking the same system_server as everyone else.
        //
        // Normalised rather than dropped, which is what this used to do. Dropping meant restoring
        // a backup written by an older manager, which recorded the framework under the module's
        // own user, silently lost the one target the module may have cared about — and said
        // nothing about it.
        val userId = if (app.packageName == "system") 0 else app.userId
        values.put("app_pkg_name", app.packageName)
        values.put("user_id", userId)
        db.insertWithOnConflict("scope", null, values, SQLiteDatabase.CONFLICT_IGNORE)
      }
      db.setTransactionSuccessful()
    } catch (e: Exception) {
      Log.e(TAG, "Failed to set scope", e)
      return false
    } finally {
      db.endTransaction()
    }
    ConfigCache.requestCacheUpdate()
    return true
  }

  /**
   * Drops every scope row of [packageName] outside [claimed]. Called from within a cache update, so
   * it deliberately does not ask for another one.
   *
   * @return how many rows went.
   */
  fun pruneScopeToClaimed(packageName: String, claimed: Set<String>): Int {
    val db = dbHelper.writableDatabase
    return runCatching {
        val mid =
          db
            .compileStatement("SELECT mid FROM modules WHERE module_pkg_name = ?")
            .apply { bindString(1, packageName) }
            .simpleQueryForLong()
        val placeholders = claimed.joinToString(",") { "?" }
        if (claimed.isEmpty()) {
          db.delete("scope", "mid = ?", arrayOf(mid.toString()))
        } else {
          db.delete(
            "scope",
            "mid = ? AND app_pkg_name NOT IN ($placeholders)",
            arrayOf(mid.toString()) + claimed.toTypedArray(),
          )
        }
      }
      .onFailure { Log.e(TAG, "Failed to prune the scope of $packageName", it) }
      .getOrDefault(0)
  }

  fun removeModuleScope(packageName: String, scopePackageName: String, userId: Int): Boolean {
    if (packageName == "lspd") return false
    // Normalised the same way [setModuleScope] normalises it, rather than refused. The framework is
    // stored against user 0 whoever asked for it, so a removal keyed on the caller's own user
    // matches no row at all - which meant a module outside user 0 could take system scope and then
    // never give it back. It reached that state through the very same call: removeScope returns
    // nothing, so the module was told its request had been honoured.
    val storedUserId = if (scopePackageName == "system") 0 else userId
    val db = dbHelper.writableDatabase
    val mid =
      db
        .compileStatement("SELECT mid FROM modules WHERE module_pkg_name = ?")
        .apply { bindString(1, packageName) }
        .simpleQueryForLong()
    db.delete(
      "scope",
      "mid = ? AND app_pkg_name = ? AND user_id = ?",
      arrayOf(mid.toString(), scopePackageName, storedUserId.toString()),
    )
    ConfigCache.requestCacheUpdate()
    return true
  }

  fun updateModuleApkPath(packageName: String, apkPath: String?, force: Boolean): Boolean {
    if (apkPath == null || packageName == "lspd" || moduleRecord(packageName)?.source == 1)
      return false
    val values =
      ContentValues().apply {
        put("module_pkg_name", packageName)
        put("apk_path", apkPath)
      }
    val db = dbHelper.writableDatabase
    var count =
      db.insertWithOnConflict("modules", null, values, SQLiteDatabase.CONFLICT_IGNORE).toInt()

    if (count < 0) {
      val cached = ConfigCache.state.modules[packageName]
      if (force || cached == null || cached.apkPath != apkPath) {
        count =
          db.updateWithOnConflict(
            "modules",
            values,
            "module_pkg_name=? AND source_type=0",
            arrayOf(packageName),
            SQLiteDatabase.CONFLICT_IGNORE,
          )
      } else count = 0
    }
    if (!force && count > 0) ConfigCache.requestCacheUpdate()
    return count > 0
  }

  fun removeModule(packageName: String): Boolean {
    if (packageName == "lspd") return false
    val res =
      dbHelper.writableDatabase.delete(
        "modules",
        "module_pkg_name = ? AND source_type=0",
        arrayOf(packageName),
      ) > 0
    if (res) ConfigCache.requestCacheUpdate()
    return res
  }

  /**
   * Sets it for one user.
   *
   * Refuses a package no module row exists for, as the `UPDATE` this replaces did by matching
   * nothing. `INSERT OR REPLACE` rather than `OR IGNORE`, so writing a value the table already
   * holds still answers true, which the AIDL promises.
   */
  fun setIncludeNewApps(packageName: String, userId: Int, enabled: Boolean): Boolean {
    if (packageName == "lspd") return false

    val db = dbHelper.writableDatabase
    val mid = moduleIdOf(db, packageName) ?: return false

    if (enabled) {
      val values =
        ContentValues().apply {
          put("mid", mid)
          put("user_id", userId)
        }
      if (
        db.insertWithOnConflict(
          "auto_include",
          null,
          values,
          SQLiteDatabase.CONFLICT_REPLACE,
        ) == -1L
      ) {
        Log.e(TAG, "Failed to store include-new-apps for $packageName in user $userId")
        return false
      }
    } else {
      db.delete(
        "auto_include",
        "mid = ? AND user_id = ?",
        arrayOf(mid.toString(), userId.toString()),
      )
    }

    // As the column this replaces did. The switch changes no scope by itself, so dropping this
    // is a separate question from whether the flag is per user.
    ConfigCache.requestCacheUpdate()
    return true
  }

  /**
   * The `mid` of a module row, or null. `simpleQueryForLong` throws on no row, so a caller that
   * must tell an unknown package from a known one cannot use it bare.
   */
  private fun moduleIdOf(db: SQLiteDatabase, packageName: String): Long? = runCatching {
    db.compileStatement("SELECT mid FROM modules WHERE module_pkg_name = ?").use {
      it.bindString(1, packageName)
      it.simpleQueryForLong()
    }
  }
    .getOrNull()
}
