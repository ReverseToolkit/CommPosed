package org.commposed.api;

import java.io.InputStream;

/** Reads a fixed file version. A lease may expire without retaining any file descriptor. */
public abstract class ModuleDataInputStream extends InputStream {
    public abstract DataFileInfo getInfo();
}
