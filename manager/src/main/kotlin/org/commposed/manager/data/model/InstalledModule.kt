package org.commposed.manager.data.model

import android.content.pm.ApplicationInfo

/** An installed Xposed module, as the Modules screen sees it. */
data class InstalledModule(
    val packageName: String,
    val userId: Int,
    val appName: String,
    val versionName: String,
    val versionCode: Long,
    val description: String,
    val minVersion: Int,
    val targetVersion: Int,
    val isLegacy: Boolean,
    /** False when the module declares no Xposed API version at all, on either scale. */
    val declaresApiVersion: Boolean,
    /** When the module was last installed or updated — how you find the one you just added. */
    val lastUpdateTime: Long,
    val isEnabled: Boolean,
    val applicationInfo: ApplicationInfo, // The row's icon is rasterised from this.
) {
    /** Build API for modern modules; legacy metadata is retained for diagnostics only. */
    val apiVersion: Int =
        when {
            isLegacy -> minVersion
            targetVersion > 0 -> targetVersion
            else -> minVersion
        }
}
