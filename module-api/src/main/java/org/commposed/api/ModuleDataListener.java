package org.commposed.api;

public interface ModuleDataListener {
    /**
     * Called when a watched file is committed ({@code file != null}) or deleted ({@code file == null}).
     */
    void onFileChanged(String path, DataFileInfo file);
}
