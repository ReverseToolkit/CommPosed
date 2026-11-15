package org.commposed.api;

import java.io.IOException;
import java.io.InputStream;

public interface ModuleResources {
    String getModuleId();
    String getRevision();
    ResourceInfo stat(String path) throws IOException;
    byte[] readBytes(String path) throws IOException;
    InputStream openStream(String path) throws IOException;
}
