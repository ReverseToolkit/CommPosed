package org.commposed.impl.core

import android.os.Binder
import android.os.Bundle
import android.os.Process
import io.github.libxposed.service.IXposedService
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import org.commposed.ipc.HotReloadOutcome
import org.commposed.ipc.IHotReloadOutcomeReceiver
import org.commposed.ipc.IProcessChannel
import org.commposed.ipc.LoadedModule
import org.commposed.util.Log

private const val TAG = "CommPosedProcessChannel"

/**
 * This process's end of the only channel the daemon has for calling in.
 *
 * Handed over once while the framework bootstraps, before any module is loaded and carrying no
 * module identity - which is what lets system_server have one too, since its modules load before
 * the daemon's module cache exists.
 */
object CommPosedProcessChannel : IProcessChannel.Stub() {

    /**
     * One thread, so reloads in this process are serialised even across modules, and so the
     * incoming oneway transaction returns at once. Running the cycle on the binder thread that
     * delivered it would hold one of this app's binder threads for as long as the module's
     * onHotReloading cares to take.
     */
    private val worker =
        ThreadPoolExecutor(
            1,
            1,
            0L,
            TimeUnit.MILLISECONDS,
            ArrayBlockingQueue(4),
            { Thread(it, "commposed-hot-reload") },
            ThreadPoolExecutor.AbortPolicy(),
        )

    override fun hotReload(
        modulePackageName: String?,
        extras: Bundle?,
        module: LoadedModule?,
        receiver: IHotReloadOutcomeReceiver?,
    ) {
        // The daemon is the only caller this binder was ever handed to, but it runs as the system
        // uid rather than as root, and this object lives in an app process - so the check is worth
        // stating rather than assuming. Nothing else may drive a module's lifecycle.
        val caller = Binder.getCallingUid()
        if (caller != Process.SYSTEM_UID && caller != 0) {
            module?.code?.preLoadedDexes?.forEach { runCatching { it.close() } }
            Log.w(TAG, "Refusing a hot reload request from uid $caller")
            return
        }

        try {
            worker.execute {
                val outcome = CommPosedModuleManager.hotReload(modulePackageName, extras, module)
                runCatching { receiver?.onOutcome(outcome) }
                    .onFailure { Log.w(TAG, "Cannot report the hot reload outcome", it) }
            }
        } catch (_: RejectedExecutionException) {
            module?.code?.preLoadedDexes?.forEach { runCatching { it.close() } }
            runCatching {
                receiver?.onOutcome(
                    HotReloadOutcome().apply {
                        status = IXposedService.HOT_RELOAD_IN_PROGRESS
                        message = "Process hot reload queue is full"
                    }
                )
            }
        }
    }
}
