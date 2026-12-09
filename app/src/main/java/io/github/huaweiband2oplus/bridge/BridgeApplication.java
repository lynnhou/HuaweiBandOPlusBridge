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
