package org.commposed.ipc;

import org.commposed.ipc.IModuleDataListener;
import org.commposed.ipc.ModuleDataResult;
interface IModuleDataService {
    ModuleDataResult stat(int area, String path);
    ModuleDataResult list(int area, String prefix, @nullable String pageToken, int limit);
    ModuleDataResult openRead(int area, String path);
    ModuleDataResult read(String token, long offset, int length);
    ModuleDataResult beginWrite(int area, String path, String expectedVersion);
    ModuleDataResult write(String token, long offset, in byte[] data);
    ModuleDataResult commit(String token);
    ModuleDataResult delete(int area, String path, String expectedVersion);
    void release(String token);
    ModuleDataResult leaseFile(int area, String path, long durationMillis);
    ModuleDataResult watch(int area, String prefix, IModuleDataListener listener);
}
