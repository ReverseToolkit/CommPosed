package org.commposed.ipc;

import org.commposed.ipc.ModuleDataFile;
parcelable ModuleDataResult {
    int status;
    @nullable String token;
    @nullable String nextPageToken;
    @nullable ModuleDataFile file;
    byte[] data;
    List<ModuleDataFile> files;
    @nullable String exportedPath;
    long expiresAtMillis;
}
