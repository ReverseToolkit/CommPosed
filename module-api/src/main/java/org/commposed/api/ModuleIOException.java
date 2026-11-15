package org.commposed.api;

import java.io.IOException;

public final class ModuleIOException extends IOException {
    public static final int CONFLICT = 6;
    public static final int BUSY = 4;
    public static final int QUOTA_EXCEEDED = 7;
    public static final int SNAPSHOT_EXPIRED = 8;
    public static final int REVOKED = 9;
    public static final int AMBIGUOUS_HOST = 10;
    private final int status;
    public ModuleIOException(int status, String message) { super(message); this.status = status; }
    public int getStatus() { return status; }
}
