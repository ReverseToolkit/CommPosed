package org.commposed.ipc;
parcelable ZipModuleTarget {
    long targetId;
    String processName;
    int uid;
    int pid;
    @nullable String loadedRevision;
    int state;
    boolean hotReloadable;
}
