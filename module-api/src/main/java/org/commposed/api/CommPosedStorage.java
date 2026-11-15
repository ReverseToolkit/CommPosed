package org.commposed.api;

import org.commposed.api.internal.ModuleBindings;

public final class CommPosedStorage {
    private CommPosedStorage() {}
    public static ModuleStorage forModule(Class<?> entryClass) {
        return ModuleBindings.storage(entryClass.getClassLoader());
    }
}
