// SPDX-License-Identifier: AGPL-3.0-or-later
package io.github.huaweiband2oplus.bridge.oppo.hook;

import android.content.Context;
import android.os.Bundle;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import io.github.huaweiband2oplus.bridge.BuildConfig;
import io.github.huaweiband2oplus.bridge.oppo.data.ModuleReceiptStore;
import io.github.huaweiband2oplus.bridge.oppo.integration.ModuleStatusProvider;

/**
 * Best-effort receipt reporting from inside a host process.
 *
 * <p>Everything runs on a daemon worker. A missing provider, a rejected caller, or I/O failure is
 * swallowed: environment diagnostics must never affect the hook that is being installed.</p>
 */
public final class ModuleStatusReporter {
    /**
     * 宿主进程内的常驻单线程。宿主进程退出时随之回收，不主动关闭；
     * 回执投递必须串行，避免多个 hook 同时写 provider。
     */
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "oplus-module-status");
        thread.setDaemon(true);
        return thread;
    });

    private ModuleStatusReporter() {}

    public static void loaded(Context context, String packageName, String processName) {
        report(context, packageName, processName, ModuleReceiptStore.LOADED, "");
    }

    public static void initialized(Context context, String packageName, String processName) {
        report(context, packageName, processName, ModuleReceiptStore.INITIALIZED, "");
    }

    public static void initFailed(Context context, String packageName, String processName,
                                  String error) {
        report(context, packageName, processName, ModuleReceiptStore.INIT_FAILED, error);
    }

    public static void report(Context context, String packageName, String processName,
                              String state, String error) {
        if (context == null || packageName == null || packageName.isBlank()) return;
        String process = processName == null || processName.isBlank()
                ? packageName : processName;
        try {
            WORKER.execute(() -> deliver(context, packageName, process, state, error));
        } catch (RejectedExecutionException ignored) {
            // Process teardown; dropping a diagnostic receipt is safe.
        }
    }

    private static void deliver(Context context, String packageName, String processName,
                                String state, String error) {
        try {
            Bundle extras = new Bundle();
            extras.putString("package", packageName);
            extras.putString("process", processName);
            extras.putString("state", state);
            extras.putString("version", BuildConfig.VERSION_NAME);
            extras.putString("error", error == null ? "" : error);
            context.getContentResolver().call(ModuleStatusProvider.URI,
                    ModuleStatusProvider.METHOD_REPORT, null, extras);
        } catch (Throwable ignored) {
            // Provider unavailable or caller rejected; the hook itself stays untouched.
        }
    }
}
