# ZIP module example

Build from the repository root with JDK 21, Python 3 and the Android SDK configured:

```sh
./gradlew :examples:zip-module:zipModule
```

The result is `examples/zip-module/build/outputs/zip/example-module.zip`. The task compiles the
module's own classes with D8 and adds `src/main/module/`. No installable APK or AAR is produced.
Use **Modules → ZIP modules → Import ZIP** in the matching manager, review the installation,
then choose **Scope → Save scope and enable**. `com.example.target` is only a placeholder;
select an application you control to try the example.

Both `io.github.libxposed.api` and `org.commposed.api` must be `compileOnly`. The packaging helper
rejects either API being bundled. For another build system:

```sh
python3 tools/build-zip-module.py \
  --classes-jar your-module.jar \
  --module-dir your-module-files \
  --sdk /path/to/android-sdk \
  --build-tools 37.0.0 \
  --output your-module.zip
```

Pass additional runtime JARs with `--program-jar`. Use `--classpath` for compile-only dependencies
needed by D8; those are not packaged. Supply module classes and dependencies before obfuscation,
or keep the declared entry class name. The helper produces deterministic ZIP entry order and
metadata; installation performs the full archive validation.

`Entry.java` demonstrates managed ordinary resources and create-only shared/host data. The
framework binds the entry class loader before entry construction, so constructors and static
initializers can resolve the SDK bindings. File operations may block on IPC; the example performs
them on a worker thread.

To update a file, obtain its `DataFileInfo`, then pass its `version` to `writeBytes` or
`beginWrite`. Handle `ModuleIOException.CONFLICT` by rereading and deciding how to merge. An empty
version (`ModuleData.ABSENT`) means create-only. Do not turn a conflict into unconditional
replacement. Explicit `commit()` publishes a writer; closing without commit aborts it.

`openRead()` retains one logical snapshot; update/delete does not change its bytes. Close streams
and writers to release memory and leases promptly. Abandoned leases expire; they do not own
persistent file descriptors. Resources and data APIs return no filesystem path or FD. Room,
SQLite and MMKV therefore cannot use this API as a directory.

Data survives module updates, code rollback and host reinstall. Each Android user has separate
shared data, and host data is additionally separated by the framework-resolved host identity.
A shared-UID process without a unique host returns `AMBIGUOUS_HOST`; shared data remains usable.
Clearing data invalidates existing data clients, and uninstall/reinstall creates a new install
identity. Restart target processes to obtain fresh clients. Ordinary resources remain bound to
the code revision that requested them.

This framework supports modern libxposed API 101/102. Legacy Xposed and libxposed API 100 modules
cannot be loaded. ZIP modules have no Activity, Android resource table, or author signature scheme.
