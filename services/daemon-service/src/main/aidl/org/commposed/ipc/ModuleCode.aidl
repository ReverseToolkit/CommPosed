package org.commposed.ipc;

/**
 * One generation of a module's executable code, as the daemon read it out of the module APK.
 *
 * <p>Named for what it is rather than where it came from: it is no longer "an APK" in any useful
 * sense - the dex lives in shared memory, the entry lists come from {@code META-INF/xposed/}, and
 * two of the fields are policy read out of {@code module.prop}. A hot reload consists of handing an
 * injected process a second one of these for a module it has already loaded.</p>
 */
parcelable ModuleCode {
    @nullable String nativeLibraryRoot;
    /**
     * The module's dex files, mapped read-only. Consumed by the receiving process: it maps them
     * into a class loader and closes them, so a second generation needs a second set.
     */
    List<SharedMemory> preLoadedDexes;

    /**
     * Fully qualified names of the module's Java entry classes, from
     * {@code META-INF/xposed/java_init.list}.
     *
     * <p>The API requires at least one, and specifies hot reload only for modules that declare
     * <b>exactly</b> one - a module with several has no single entry to hand the reload to, and
     * must be answered {@code UNSUPPORTED}.</p>
     */
    List<String> moduleClassNames;

    /** Native libraries the module wants {@code native_init} called on, from native_init.list. */
    List<String> moduleLibraryNames;

    /** Modern libxposed target API, used for version-dependent semantics. */
    int targetApiVersion;

    /**
     * module.prop {@code autoHotReload}: whether reinstalling the module app should offer a hot
     * reload to the processes already running it, rather than leaving them on the old code until
     * they restart.
     *
     * <p>An offer, not a command - the running module still has the last word through
     * {@code onHotReloading}.</p>
     */
    boolean autoHotReload;

    /**
     * module.prop {@code exceptionMode}, normalised by the daemon. false, the value an absent key
     * parses to, is PROTECTIVE - what {@code ExceptionMode.DEFAULT} is specified to fall back to.
     */
    boolean exceptionPassthrough;

    /**
     * Where the daemon staged this module's native libraries, for the one process that cannot map
     * them out of the APK: /data/app is apk_data_file, which system_server may read and map but
     * never execute.
     *
     * <p>Null when the module ships none for this ABI, when staging failed, or when the module was
     * never destined for system_server in the first place.</p>
     */
    @nullable String nativeLibraryDir;
}
