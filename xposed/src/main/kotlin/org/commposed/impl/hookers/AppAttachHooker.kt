package org.commposed.impl.hookers

import android.app.ActivityThread
import io.github.libxposed.api.XposedInterface
import org.commposed.impl.core.CommPosedModuleManager
import org.commposed.impl.core.CommPosedStartup

/** Loads modern modules after ActivityThread attaches, before applications are bound. */
object AppAttachHooker : XposedInterface.Hooker {
    override fun intercept(chain: XposedInterface.Chain): Any? {
        val result = chain.proceed()
        (chain.thisObject as? ActivityThread)?.let {
            CommPosedModuleManager.loadModules(it, CommPosedStartup.isSystemServer)
        }
        return result
    }
}
