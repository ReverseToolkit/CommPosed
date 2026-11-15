# Android database migration probe

`MigrationProbe.java` executes the production `Database.onCreate` against a temporary database on
an Android device. It imports the existing `/data/adb/lspd/config/modules_config.db` read-only,
prints table counts and checks SQLite integrity and foreign keys. The framework's live v2 database
is not opened. Run as root on a test device with an existing schema 1–5 configuration; configurations
with entries in `configs` exercise reserved column names and Android's `ContentValues` implementation.

Use the unminified daemon APK so the reflective class name is available. From the repository root:

```sh
./gradlew :daemon:assembleDebug --offline

task_device_work=$(mktemp -d)
javac -cp "$ANDROID_HOME/platforms/android-36/android.jar" \
  -d "$task_device_work/classes" tools/device-tests/MigrationProbe.java
jar cf "$task_device_work/probe.jar" -C "$task_device_work/classes" .
"$ANDROID_HOME/build-tools/37.0.0/d8" --min-api 27 \
  --output "$task_device_work/probe-dex.jar" "$task_device_work/probe.jar"
adb push daemon/build/outputs/apk/debug/daemon-debug.apk /data/local/tmp/commposed-migration-daemon.apk
adb push "$task_device_work/probe-dex.jar" /data/local/tmp/commposed-migration-test.jar
adb shell su -c 'CLASSPATH=/data/local/tmp/commposed-migration-daemon.apk:/data/local/tmp/commposed-migration-test.jar app_process /system/bin org.commposed.test.MigrationProbe'
```

A successful run ends with `MIGRATION PASS`. The temporary database is left at
`/data/local/tmp/commposed-migration-probe.db` for comparison. It does not carry SQLiteOpenHelper's
schema version because the probe invokes `onCreate` directly inside its own transaction. Remove the
probe database and its journal/WAL/SHM sidecars, the two pushed artifacts and the local temporary
directory after inspection. These database copies contain real module preferences; keep them private.
