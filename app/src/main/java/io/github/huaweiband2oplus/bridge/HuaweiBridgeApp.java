package io.github.huaweiband2oplus.bridge;

import android.app.Application;
import android.util.Log;

/**
 * Application class for Huawei Band OPlus Bridge.
 */
public class HuaweiBridgeApp extends Application {
    private static final String TAG = "HuaweiBridgeApp";

    @Override
    public void onCreate() {
        super.onCreate();
        Log.i(TAG, "Application created");
    }
}
