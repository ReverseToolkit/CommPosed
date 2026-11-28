package org.commposed.api;

import java.io.IOException;

/** Persistent daemon-owned files. Reads and writes may perform blocking IPC. */
public interface ModuleData {
    /** Expected version for create-only writes. No unconditional overwrite is provided. */
    String ABSENT = "";
    DataFileInfo stat(String path) throws IOException;
    DataFilePage list(String prefix, String pageToken, int limit) throws IOException;
    byte[] readBytes(String path) throws IOException;
    ModuleDataInputStream openRead(String path) throws IOException;
    DataFileInfo writeBytes(String path, byte[] bytes, String expectedVersion) throws IOException;
    ModuleFileWriter beginWrite(String path, String expectedVersion) throws IOException;
    void delete(String path, String expectedVersion) throws IOException;
    /** Export a fixed version for asynchronous host readers, for 1 second through 30 minutes.
     * The framework owns the copy and charges it to storage quotas. Close when reading completes.
     */
    ModuleFileLease leaseFile(String path, long durationMillis) throws IOException;

    /**
     * Atomically reads, transforms, and commits (or deletes) {@code path}, retrying on
     * {@link ModuleIOException#CONFLICT} up to {@code maxAttempts} times.
     */
    DataFileInfo updateBytes(String path, int maxAttempts, ModuleDataUpdater updater) throws IOException;

    /**
     * Subscribes to file commits and deletions under {@code prefix} (empty string watches the
     * entire namespace; an exact file path or directory prefix watches matching paths).
     */
    AutoCloseable watch(String prefix, ModuleDataListener listener) throws IOException;

    /**
     * Opens a typed key-value configuration view backed by {@code path} in this data namespace.
     */
    ModulePreferences openPreferences(String path) throws IOException;
}
