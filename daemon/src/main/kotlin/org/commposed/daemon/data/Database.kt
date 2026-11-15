package org.commposed.daemon.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.commposed.daemon.utils.FakeContext
import org.commposed.util.Log

private const val TAG = "CommPosedDatabase"
private const val DB_VERSION = 6

class Database(context: Context? = FakeContext()) :
  SQLiteOpenHelper(context, FileSystem.dbPath.absolutePath, null, DB_VERSION) {

  override fun onConfigure(db: SQLiteDatabase) {
    super.onConfigure(db)
    db.setForeignKeyConstraintsEnabled(true)
    db.enableWriteAheadLogging()
    // Improve write performance
    db.execSQL("PRAGMA synchronous=FULL;")
  }

  override fun onCreate(db: SQLiteDatabase) {
    Log.i(TAG, "Creating new CommPosed database")
    db.execSQL(
      """
      CREATE TABLE IF NOT EXISTS modules (
          mid integer PRIMARY KEY AUTOINCREMENT,
          module_pkg_name text NOT NULL UNIQUE,
          apk_path text NOT NULL,
          source_type integer NOT NULL DEFAULT 0 CHECK (source_type IN (0, 1)),
          active_revision text,
          unsupported_legacy integer NOT NULL DEFAULT 0,
          enabled BOOLEAN DEFAULT 0 CHECK (enabled IN (0, 1)),
          -- Dead since v5, read by nothing: `include new apps` is per user now and lives in
          -- the table below, which this column cannot be -- one row per package is one answer
          -- for every user at once. Kept because SQLite gained DROP COLUMN in 3.35 and this
          -- supports API 27, so removing it means rebuilding the table.
          auto_include BOOLEAN DEFAULT 0 CHECK (auto_include IN (0, 1))
      );
      """
        .trimIndent()
    )

    db.execSQL(
      """
      CREATE TABLE IF NOT EXISTS scope (
          mid integer,
          -- A target is named, never numbered: a package and a user, and no uid. What the
          -- injection path matches on is a uid, but that is derived in `ConfigCache` and rebuilt
          -- from these rows, so a target that comes back under a new uid is found again by name.
          --
          -- Which is what gives a row its lifetime: it outlives the application it names.
          -- Uninstalling a target deletes nothing here, and installing it again puts the module
          -- back as soon as the cache is rebuilt. Deliberately so — an update shipped as an
          -- uninstall and a reinstall, a ROM migration, or a restore from a backup would
          -- otherwise drop the configuration without saying anything. The cost of it is that the
          -- name is the whole identity, so a different build that later claims the name inherits
          -- the scope: a row is a statement about a name, not about a signed application.
          --
          -- Four things delete one, and nothing else does: a module's scope being replaced
          -- wholesale (a manager apply, the CLI, a restore), an explicit removal (`scope remove`,
          -- or a module withdrawing its own request), pruning a module to the scope its
          -- module.prop fixes, and the cascade below when the module itself is uninstalled.
          app_pkg_name text NOT NULL,
          user_id integer NOT NULL,
          PRIMARY KEY (mid, app_pkg_name, user_id),
          CONSTRAINT scope_module_constraint FOREIGN KEY (mid) REFERENCES modules (mid) ON DELETE CASCADE
      );
      """
        .trimIndent()
    )

    db.execSQL(
      """
      CREATE TABLE IF NOT EXISTS auto_include (
          -- One row per (module, user) that is auto-including; its existence is the whole
          -- value, with no `enabled` column to disagree with it. Per user because a module two
          -- profiles hold is two scopes, so it is two answers here too. Keyed by mid, so
          -- uninstalling takes these rows with it exactly as it takes the module's scope.
          mid integer NOT NULL,
          user_id integer NOT NULL,
          PRIMARY KEY (mid, user_id),
          CONSTRAINT auto_include_module_constraint FOREIGN KEY (mid) REFERENCES modules (mid) ON DELETE CASCADE
      );
      """
        .trimIndent()
    )

    db.execSQL(
      """
      CREATE TABLE IF NOT EXISTS configs (
          module_pkg_name text NOT NULL,
          user_id integer NOT NULL,
          `group` text NOT NULL,
          `key` text NOT NULL,
          data blob NOT NULL,
          PRIMARY KEY (module_pkg_name, user_id, `group`, `key`),
          CONSTRAINT config_module_constraint FOREIGN KEY (module_pkg_name) REFERENCES modules (module_pkg_name) ON DELETE CASCADE
      );
      """
        .trimIndent()
    )

    db.execSQL("CREATE INDEX IF NOT EXISTS configs_idx ON configs (module_pkg_name, user_id);")

    db.execSQL(
      """CREATE TABLE zip_versions (
        module_id TEXT NOT NULL, revision TEXT NOT NULL, manifest TEXT NOT NULL,
        archive_path TEXT NOT NULL, native_root TEXT, created_at INTEGER NOT NULL,
        activated_at INTEGER NOT NULL, retired_boot_id TEXT,
        PRIMARY KEY(module_id, revision))"""
    )
    db.execSQL(
      """CREATE TABLE zip_install_tasks (
        task_id TEXT PRIMARY KEY, request_id TEXT NOT NULL UNIQUE,
        state INTEGER NOT NULL, created_at INTEGER NOT NULL, payload TEXT NOT NULL)"""
    )
    db.execSQL(
      """CREATE TABLE module_data_epochs (
        mid INTEGER NOT NULL REFERENCES modules(mid) ON DELETE CASCADE,
        user_identity TEXT NOT NULL, epoch TEXT NOT NULL,
        PRIMARY KEY(mid,user_identity))"""
    )
    db.execSQL(
      """CREATE TABLE module_data_files (
        mid INTEGER NOT NULL REFERENCES modules(mid) ON DELETE CASCADE,
        user_identity TEXT NOT NULL, area INTEGER NOT NULL, host TEXT NOT NULL,
        path TEXT NOT NULL, blob TEXT NOT NULL, version TEXT NOT NULL,
        size INTEGER NOT NULL, sha256 TEXT NOT NULL,
        PRIMARY KEY(mid,user_identity,area,host,path))"""
    )
    db.execSQL("CREATE TABLE framework_migration (complete INTEGER NOT NULL)")
    importPreviousDatabase(db)
    db.execSQL("INSERT INTO framework_migration VALUES (1)")

    // Insert self
    db.execSQL(
      "INSERT OR IGNORE INTO modules (module_pkg_name, apk_path) VALUES ('lspd', ?)",
      arrayOf(FileSystem.managerApkPath.toString()),
    )
  }

  private fun importPreviousDatabase(db: SQLiteDatabase) {
    val oldPath = FileSystem.configDirPath.resolve("modules_config.db").toFile()
    if (!oldPath.exists()) return
    SQLiteDatabase.openDatabase(oldPath.path, null, SQLiteDatabase.OPEN_READONLY).use { old ->
      check(old.version in 1..5) { "Unsupported previous configuration schema: ${old.version}" }
      old.execSQL("BEGIN DEFERRED TRANSACTION")
      try {
        for (table in listOf("modules", "scope", "auto_include", "configs")) {
          val exists =
            old
              .rawQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?", arrayOf(table))
              .use { it.moveToFirst() }
          if (!exists) continue
          old.query(table, null, null, null, null, null, null).use { cursor ->
            while (cursor.moveToNext()) {
              val values = android.content.ContentValues()
              for (index in 0 until cursor.columnCount) {
                val name = cursor.getColumnName(index)
                when (cursor.getType(index)) {
                  android.database.Cursor.FIELD_TYPE_NULL -> values.putNull(name)
                  android.database.Cursor.FIELD_TYPE_INTEGER ->
                    values.put(name, cursor.getLong(index))
                  android.database.Cursor.FIELD_TYPE_FLOAT ->
                    values.put(name, cursor.getDouble(index))
                  android.database.Cursor.FIELD_TYPE_BLOB -> values.put(name, cursor.getBlob(index))
                  else -> values.put(name, cursor.getString(index))
                }
              }
              if (table == "modules") {
                values.put("source_type", 0)
                val path = values.getAsString("apk_path")
                if (path != null && FileSystem.isLegacyOnly(path)) {
                  values.put("enabled", 0)
                  values.put("unsupported_legacy", 1)
                }
              }
              if (
                table == "scope" && values.getAsString("app_pkg_name") in setOf("system", "android")
              ) {
                values.put("app_pkg_name", "system")
                values.put("user_id", 0)
              }
              // ContentValues inserts do not quote column names, including our `group` key.
              val entries = values.keySet().map { it to values[it] }
              val columns = entries.joinToString(",") { "`${it.first.replace("`", "``")}`" }
              val placeholders = entries.joinToString(",") { "?" }
              db.compileStatement(
                      "INSERT OR IGNORE INTO `$table` ($columns) VALUES ($placeholders)"
                  )
                  .use { statement ->
                    entries.forEachIndexed { index, entry ->
                      android.database.DatabaseUtils.bindObjectToProgram(
                          statement,
                          index + 1,
                          entry.second,
                      )
                    }
                    check(statement.executeInsert() != -1L || table == "scope") {
                      "Cannot migrate $table"
                    }
                  }
            }
          }
        }
        if (old.version < 5) {
          db.execSQL(
            """INSERT OR IGNORE INTO auto_include (mid,user_id)
              SELECT m.mid,u.user_id FROM modules m
              JOIN (SELECT DISTINCT user_id FROM scope UNION SELECT 0 AS user_id) u
              WHERE m.auto_include=1"""
          )
        }
      } finally {
        old.execSQL("ROLLBACK")
      }
    }
  }

  override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
    error("Unsupported configuration upgrade: $oldVersion -> $newVersion")
  }

  override fun onDowngrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
    error("Refusing to downgrade configuration: $oldVersion -> $newVersion")
  }
}
