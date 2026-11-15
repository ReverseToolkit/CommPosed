package org.commposed.api;

import java.io.IOException;

public interface ModuleStorage {
    ModuleData sharedData() throws IOException;
    ModuleData hostData() throws IOException;
}
