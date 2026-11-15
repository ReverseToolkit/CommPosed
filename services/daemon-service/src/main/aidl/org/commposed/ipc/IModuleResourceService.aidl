package org.commposed.ipc;

import org.commposed.ipc.ResourceStat;
import org.commposed.ipc.ResourceChunk;
interface IModuleResourceService {
    ResourceStat stat(String path);
    ResourceChunk readChunk(String path, long offset, int length);
}
