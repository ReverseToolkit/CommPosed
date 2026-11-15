package org.commposed.api;

import java.util.Collections;
import java.util.ArrayList;
import java.util.List;

public final class DataFilePage {
    private final List<DataFileInfo> files;
    private final String nextPageToken;
    public DataFilePage(List<DataFileInfo> files, String nextPageToken) {
        this.files = Collections.unmodifiableList(new ArrayList<>(files));
        this.nextPageToken = nextPageToken;
    }
    public List<DataFileInfo> getFiles() { return files; }
    public String getNextPageToken() { return nextPageToken; }
}
