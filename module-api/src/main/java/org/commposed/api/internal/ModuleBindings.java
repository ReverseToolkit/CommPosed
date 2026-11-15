package org.commposed.api.internal;

import java.util.WeakHashMap;
import org.commposed.api.ModuleResources;
import org.commposed.api.ModuleStorage;

/** Framework registration. Values must never retain the key ClassLoader or module instances. */
public final class ModuleBindings {
    private static final WeakHashMap<ClassLoader, Binding> BINDINGS = new WeakHashMap<>();
    private record Binding(ModuleResources resources, ModuleStorage storage) {}
    private ModuleBindings() {}
    public static synchronized void register(ClassLoader loader, ModuleResources resources, ModuleStorage storage) {
        BINDINGS.put(loader, new Binding(resources, storage));
    }
    public static synchronized void unregister(ClassLoader loader) { BINDINGS.remove(loader); }
    public static synchronized ModuleResources resources(ClassLoader loader) {
        Binding binding = BINDINGS.get(loader);
        if (binding == null) throw new IllegalStateException("Class loader has no ZIP module resource binding");
        return binding.resources();
    }
    public static synchronized ModuleStorage storage(ClassLoader loader) {
        Binding binding = BINDINGS.get(loader);
        if (binding == null) throw new IllegalStateException("Class loader has no ZIP module data binding");
        return binding.storage();
    }
}
