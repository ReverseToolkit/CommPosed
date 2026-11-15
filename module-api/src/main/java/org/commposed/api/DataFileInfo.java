package org.commposed.api;

/** A version token identifies one committed value, even after deletion and recreation. */
public final class DataFileInfo extends ResourceInfo {
    private final String version;
    public DataFileInfo(String path, long size, String sha256, String version) {
        super(path, size, sha256); this.version = version;
    }
    public String getVersion() { return version; }
}
