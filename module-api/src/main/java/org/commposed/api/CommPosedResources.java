package org.commposed.api;

import org.commposed.api.internal.ModuleBindings;

public final class CommPosedResources {
    private CommPosedResources() {}
    public static ModuleResources forModule(Class<?> entryClass) {
        return ModuleBindings.resources(entryClass.getClassLoader());
    }
}
