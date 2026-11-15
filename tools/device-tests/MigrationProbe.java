package org.commposed.test;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import java.io.File;
import java.lang.reflect.InvocationTargetException;

/** Runs the real migration against a temporary database, using the device's previous config. */
public final class MigrationProbe {
    public static void main(String[] args) throws Exception {
        if (!new File("/data/adb/lspd/config/modules_config.db").isFile()) {
            throw new IllegalStateException("Previous configuration is required for this probe");
        }
        File path = new File("/data/local/tmp/commposed-migration-probe.db");
        SQLiteDatabase.deleteDatabase(path);
        try (SQLiteDatabase db = SQLiteDatabase.openOrCreateDatabase(path, null)) {
            db.setForeignKeyConstraintsEnabled(true);
            Object helper = Class.forName("org.commposed.daemon.data.Database")
                    .getConstructor(Context.class).newInstance(new Object[] {null});
            db.beginTransaction();
            try {
                helper.getClass().getMethod("onCreate", SQLiteDatabase.class).invoke(helper, db);
                db.setTransactionSuccessful();
            } catch (InvocationTargetException e) {
                throw new RuntimeException(e.getCause());
            } finally {
                db.endTransaction();
            }
            for (String table : new String[] {"modules", "scope", "configs", "auto_include"}) {
                try (Cursor cursor = db.rawQuery("SELECT count(*) FROM " + table, null)) {
                    cursor.moveToFirst();
                    System.out.println(table + "=" + cursor.getLong(0));
                }
            }
            try (Cursor cursor = db.rawQuery("PRAGMA integrity_check", null)) {
                cursor.moveToFirst();
                if (!"ok".equals(cursor.getString(0))) {
                    throw new AssertionError(cursor.getString(0));
                }
            }
            try (Cursor cursor = db.rawQuery("PRAGMA foreign_key_check", null)) {
                if (cursor.moveToFirst()) throw new AssertionError("Foreign key violation");
            }
            System.out.println("MIGRATION PASS");
        }
    }
}
