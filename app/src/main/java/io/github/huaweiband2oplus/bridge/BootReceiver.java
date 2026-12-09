package io.github.huaweiband2oplus.bridge;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.util.Log;

/**
 * Restores the bridge after an in-place update or a reboot.
 *
 * <p>Installing a new APK kills the app process, which used to leave the band disconnected
 * until the user opened the app and tapped "connect" again. The pairing keys
 * ({@code bandbridge_pair / bandbridge_auth / bandbridge_link}) and the OPPO binding id all
 * live in SharedPreferences and survive an update, so simply restarting the foreground
 * service reconnects the band with no new pairing prompt. We only do this when the user had
 * explicitly enabled the bridge ({@link BridgePrefs#isEnabled}), so a deliberate stop stays
 * stopped.</p>
 */
public final class BootReceiver extends BroadcastReceiver {
    private static final String TAG = "HuaweiOplusBridge";
    private static final String ACTION_QUICKBOOT = "android.intent.action.QUICKBOOT_POWERON";

    @Override public void onReceive(Context context, Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        if (!Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)
                && !Intent.ACTION_BOOT_COMPLETED.equals(action)
                && !ACTION_QUICKBOOT.equals(action)) return;
        if (BandSyncService.isRunning()) return;
        try {
            if (!BridgePrefs.isEnabled(context)) return;
        } catch (Throwable unavailable) {
            return;   // credential-encrypted storage not ready yet
        }
        try {
            Intent start = new Intent(context, BandSyncService.class);
            start.setAction(BandSyncService.ACTION_START);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) context.startForegroundService(start);
            else context.startService(start);
            BridgePrefs.setStatus(context, "更新 / 重启后自动恢复连接");
            Log.i(TAG, "auto restore triggered by " + action);
        } catch (Throwable failure) {
            // Android 12+ may refuse a background FGS start from a broadcast. The Activity
            // recovers it on next open, so never crash the receiver.
            Log.w(TAG, "auto restore unavailable: " + failure.getClass().getSimpleName());
        }
    }
}
