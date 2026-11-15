package org.commposed

import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Field
import org.commposed.impl.hooks.CommPosedHookBuilder

private fun Any.field(name: String): Field {
    var type: Class<*>? = javaClass
    while (type != null) {
        try {
            return type.getDeclaredField(name).apply { isAccessible = true }
        } catch (_: NoSuchFieldException) {
            type = type.superclass
        }
    }
    throw NoSuchFieldException(name)
}

internal fun Any.readField(name: String): Any? = field(name).get(this)

internal fun Any.writeField(name: String, value: Any?) = field(name).set(this, value)

/** The manager's reflective calls have reference parameters; reject ambiguous overloads. */
internal fun Any.invokeMethod(name: String, vararg args: Any?): Any? {
    var type: Class<*>? = javaClass
    while (type != null) {
        val matches =
            type.declaredMethods.filter { method ->
                method.name == name &&
                    method.parameterTypes.size == args.size &&
                    method.parameterTypes.indices.all {
                        args[it] == null || method.parameterTypes[it].isInstance(args[it])
                    }
            }
        if (matches.isNotEmpty()) {
            check(matches.size == 1) { "Ambiguous method: $name" }
            return matches.single().apply { isAccessible = true }.invoke(this, *args)
        }
        type = type.superclass
    }
    throw NoSuchMethodException(name)
}

internal fun hookMethods(type: Class<*>, name: String, hooker: XposedInterface.Hooker) {
    type.declaredMethods
        .filter { it.name == name }
        .forEach { CommPosedHookBuilder(it).intercept(hooker) }
}
