package org.commposed.api;

import java.io.IOException;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Typed key-value configuration backed by a single CAS-managed JSON file in {@link ModuleData}.
 */
public interface ModulePreferences {
    interface Editor {
        Editor putBoolean(String key, boolean value);
        Editor putInt(String key, int value);
        Editor putLong(String key, long value);
        Editor putDouble(String key, double value);
        Editor putString(String key, String value);
        Editor putStringSet(String key, Set<String> values);
        Editor remove(String key);
        Editor clear();
    }

    Map<String, Object> getAll();
    boolean contains(String key);
    boolean getBoolean(String key, boolean defValue);
    int getInt(String key, int defValue);
    long getLong(String key, long defValue);
    double getDouble(String key, double defValue);
    String getString(String key, String defValue);
    Set<String> getStringSet(String key, Set<String> defValues);

    /** Reloads the snapshot from the daemon. */
    void reload() throws IOException;

    /**
     * Atomically applies {@code mutation} and commits the file with automatic CAS conflict retries.
     */
    DataFileInfo update(Consumer<Editor> mutation) throws IOException;

    /**
     * Watches the backing file for remote commits/deletions, automatically reloading the snapshot
     * before invoking {@code listener}. Close the returned handle to stop watching.
     */
    AutoCloseable watch(Runnable listener) throws IOException;
}
