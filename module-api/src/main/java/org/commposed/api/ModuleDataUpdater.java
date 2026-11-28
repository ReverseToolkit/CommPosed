package org.commposed.api;

import java.io.IOException;

@FunctionalInterface
public interface ModuleDataUpdater {
    /**
     * Transform the current file content into the next version's bytes.
     *
     * @param current      metadata of the existing file, or {@code null} if the file does not exist
     * @param currentBytes content of the existing file, or {@code null} if the file does not exist
     * @return the new bytes to commit, or {@code null} to delete the file if it exists
     */
    byte[] update(DataFileInfo current, byte[] currentBytes) throws IOException;
}
