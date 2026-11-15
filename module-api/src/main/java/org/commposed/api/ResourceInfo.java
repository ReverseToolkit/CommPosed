package org.commposed.api;

/** Immutable metadata; contains no open file or private filesystem path. */
public class ResourceInfo {
    private final String path;
    private final long size;
    private final String sha256;
    public ResourceInfo(String path, long size, String sha256) {
        this.path = path; this.size = size; this.sha256 = sha256;
    }
    public final String getPath() { return path; }
    public final long getSize() { return size; }
    public final String getSha256() { return sha256; }
}
