package com.example.zipmodule;

import android.content.SharedPreferences;
import android.util.Log;
import io.github.libxposed.api.XposedModule;
import java.io.IOException;
import java.io.InputStream;
import org.commposed.api.CommPosedResources;
import org.commposed.api.CommPosedStorage;
import org.commposed.api.ModuleData;
import org.commposed.api.ModuleIOException;
import org.commposed.api.ModulePreferences;
import org.commposed.api.ModuleResources;
import org.commposed.api.ModuleStorage;

public final class Entry extends XposedModule {
    // Both bindings are available before entry construction and static initialization.
    private final ModuleResources resources = CommPosedResources.forModule(Entry.class);
    private final ModuleStorage storage = CommPosedStorage.forModule(Entry.class);

    @Override
    public void onModuleLoaded(ModuleLoadedParam param) {
        // Declarative config schema in assets/config.json seeds RemotePreferences and can be
        // edited live from the CommPosed Manager or CLI.
        SharedPreferences remotePrefs = getRemotePreferences("default");
        boolean enabledHook = remotePrefs.getBoolean("enabled_hook", true);

        // Storage and resource APIs may perform IPC. Keep file work off the host's main thread.
        new Thread(() -> {
            try {
                byte[] defaults = resources.readBytes("assets/defaults.json");
                createOnce(storage.sharedData(), "settings/defaults.json", defaults);
                ModulePreferences sharedPrefs =
                        storage.sharedData().openPreferences("settings/runtime.json");
                sharedPrefs.update(editor -> editor.putBoolean("last_enabled", enabledHook));
                // Resolved by the framework. A shared-UID process may have no unique host.
                try {
                    createOnce(storage.hostData(), "settings/defaults.json", defaults);
                } catch (ModuleIOException e) {
                    if (e.getStatus() != ModuleIOException.AMBIGUOUS_HOST) throw e;
                }
                // ClassLoader resource URLs use the same service, without JarFile/FD ownership.
                try (InputStream input = Entry.class.getClassLoader()
                        .getResourceAsStream("assets/defaults.json")) {
                    if (input == null) throw new IOException("Missing defaults");
                }
                log(Log.INFO, "Example", "Initialized " + param.getProcessName());
            } catch (IOException e) {
                log(Log.ERROR, "Example", "Cannot initialize module files", e);
            }
        }, "zip-module-files").start();
    }

    private static void createOnce(ModuleData data, String path, byte[] bytes) throws IOException {
        try {
            data.writeBytes(path, bytes, ModuleData.ABSENT);
        } catch (ModuleIOException e) {
            // Another process may have created the shared file. Never overwrite it blindly.
            if (e.getStatus() != ModuleIOException.CONFLICT) throw e;
        }
    }
}
