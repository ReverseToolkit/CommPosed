package org.commposed.ipc;
import org.commposed.ipc.ZipModuleInfo;
parcelable ZipModuleInstallTask {
    String taskId;
    int state;
    long bytesCopied;
    @nullable ZipModuleInfo module;
    @nullable String errorCode;
    @nullable String message;
}
