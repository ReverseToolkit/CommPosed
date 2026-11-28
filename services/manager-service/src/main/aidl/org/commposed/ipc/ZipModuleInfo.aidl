package org.commposed.ipc;
parcelable ZipModuleInfo {
    String moduleId;
    String name;
    String version;
    long versionCode;
    String description;
    String author;
    String revision;
    @nullable String publishedRevision;
    @nullable String icon;
    @nullable String config;
    int minApiVersion;
    int targetApiVersion;
    boolean staticScope;
    boolean nativeLibraries;
    int loadFailure;
    boolean enabled;
    String[] declaredScope;
    long installedAt;
}
