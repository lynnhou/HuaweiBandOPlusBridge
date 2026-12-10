package io.github.huaweiband2oplus.bridge;

import android.app.Application;
import android.content.Context;

import io.github.huaweiband2oplus.bridge.oppo.data.HealthRecordStore;

/** Process-wide handle for the local measurement queue. */
public final class BridgeApplication extends Application {
    private static volatile HealthRecordStore store;

    @Override public void onCreate() {
        super.onCreate();
        store = new HealthRecordStore(this);
        // Feed the protocol stack's diagnostic lines into the on-device timeline log.
        // The sink lives in this app process only; the LSPosed host keeps its own logcat.
        final Context app = getApplicationContext();
        io.github.bandbridge.core.Probe.setSink((kind, text) -> SyncLog.append(app, kind, text));
        SyncLog.append(app, "app", "O2O 已启动");
    }

    public static HealthRecordStore store(Context context) {
        HealthRecordStore value = store;
        if (value == null) {
            synchronized (BridgeApplication.class) {
                value = store;
                if (value == null) {
                    value = new HealthRecordStore(context.getApplicationContext());
                    store = value;
                }
            }
        }
        return value;
    }
}
