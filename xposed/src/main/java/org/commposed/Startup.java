package org.commposed;

import org.commposed.impl.core.CommPosedStartup;
import org.commposed.ipc.IFrameworkService;

/** Stable entry points for Zygisk and embedded framework loaders. */
public final class Startup {
    private static boolean startsSystemServer;

    private Startup() {}

    public static void initXposed(boolean isSystem, String processName, String appDir,
            IFrameworkService service) {
        startsSystemServer = isSystem;
        CommPosedStartup.init(isSystem, processName, appDir, service);
    }

    public static void bootstrapXposed(boolean systemServerStarted) {
        CommPosedStartup.bootstrap(startsSystemServer, systemServerStarted);
    }

    public static void trackLoadedApk(Object loadedApk) {
        CommPosedStartup.trackLoadedApk(loadedApk);
    }
}
