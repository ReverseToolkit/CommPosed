package org.commposed.ipc;

import org.commposed.ipc.ModuleDataFile;

oneway interface IModuleDataListener {
    void onFileChanged(int area, String path, in @nullable ModuleDataFile file);
}
