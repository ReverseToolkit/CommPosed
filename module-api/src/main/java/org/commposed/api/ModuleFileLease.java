package org.commposed.api;

import java.io.Closeable;

/** A read-only temporary copy for host APIs that require a filesystem path. No FD is retained.
 * Close after the host finishes reading. Expiry, process death and data clearing remove the copy;
 * already opened host descriptors cannot be revoked. The path is not a persistent storage path.
 */
public abstract class ModuleFileLease implements Closeable {
    public abstract String getPath();
    public abstract long getExpiresAtMillis();
}
