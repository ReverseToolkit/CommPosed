package org.commposed.api;

import java.io.IOException;
import java.io.OutputStream;

/** Sequential upload. Closing without commit abandons the write. */
public abstract class ModuleFileWriter extends OutputStream {
    public abstract DataFileInfo commit() throws IOException;
}
