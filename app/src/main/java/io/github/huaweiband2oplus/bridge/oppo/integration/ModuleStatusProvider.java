// SPDX-License-Identifier: AGPL-3.0-or-later
package io.github.huaweiband2oplus.bridge.oppo.integration;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import java.util.ArrayList;
import java.util.List;
import io.github.huaweiband2oplus.bridge.oppo.HostIdentity;
import io.github.huaweiband2oplus.bridge.oppo.data.ModuleReceiptStore;
import io.github.huaweiband2oplus.bridge.oppo.service.EnvironmentTargets;

/**
 * Receives load receipts from the module running inside a known host process.
 *
 * <p>The caller's package is derived from {@link Binder#getCallingUid()}; the package name in the
 * bundle is only accepted when that UID really owns it. The process name is accepted only when it
 * belongs to the same package. Arbitrary apps therefore cannot create a successful receipt.</p>
 */
public final class ModuleStatusProvider extends ContentProvider {
    public static final String AUTHORITY =
            "io.github.huaweiband2oplus.bridge.oppo.module-status";
    public static final Uri URI = Uri.parse("content://" + AUTHORITY);
    public static final String METHOD_REPORT = "report";

    @Override public boolean onCreate() { return true; }

    @Override public Bundle call(String method, String arg, Bundle extras) {
        if (!METHOD_REPORT.equals(method)) throw new SecurityException("STATUS_METHOD_UNSUPPORTED");
        Context context = getContext();
        if (context == null) throw new IllegalStateException("STATUS_CONTEXT_MISSING");

        int uid = Binder.getCallingUid();
        String claimed = extras == null ? "" : extras.getString("package", "");
        String packageName = authorizedPackage(context, uid, claimed);
        if (packageName == null) throw new SecurityException("STATUS_CALLER_NOT_TARGET");

        String process = extras == null ? packageName : extras.getString("process", packageName);
        if (process == null || process.isBlank()) process = packageName;
        if (!validProcess(packageName, process)) {
            throw new SecurityException("STATUS_PROCESS_NOT_TARGET");
        }

        String state = extras == null ? "" : extras.getString("state", "");
        if (!ModuleReceiptStore.LOADED.equals(state)
                && !ModuleReceiptStore.INITIALIZED.equals(state)
                && !ModuleReceiptStore.INIT_FAILED.equals(state)) {
            throw new SecurityException("STATUS_STATE_UNSUPPORTED");
        }

        String version = extras == null ? "" : extras.getString("version", "");
        String error = extras == null ? "" : extras.getString("error", "");
        ModuleReceiptStore.save(context, new ModuleReceiptStore.Receipt(
                packageName,
                process,
                state,
                version,
                ModuleReceiptStore.currentBootId(context),
                System.currentTimeMillis(),
                error));

        Bundle result = new Bundle();
        result.putString("status", "OK");
        result.putString("package", packageName);
        result.putString("process", process);
        return result;
    }

    private static String authorizedPackage(Context context, int uid, String claimed) {
        List<String> owned = new ArrayList<>();
        for (String packageName : EnvironmentTargets.PACKAGES) {
            try {
                if (HostIdentity.uidHas(context, uid, packageName)) {
                    owned.add(packageName);
                }
            } catch (RuntimeException ignored) {
                // Package-manager lookup failures simply mean this UID cannot be trusted.
            }
        }
        if (owned.isEmpty()) return null;
        if (claimed != null && !claimed.isBlank() && owned.contains(claimed)) return claimed;
        return owned.size() == 1 ? owned.get(0) : null;
    }

    private static boolean validProcess(String packageName, String process) {
        if (process.length() > 160 || process.indexOf('\n') >= 0 || process.indexOf('\r') >= 0) {
            return false;
        }
        return process.equals(packageName) || process.startsWith(packageName + ":");
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection,
                                  String[] selectionArgs, String sortOrder) {
        throw new SecurityException("STATUS_IPC_ONLY");
    }

    @Override public String getType(Uri uri) { return null; }

    @Override public Uri insert(Uri uri, ContentValues values) {
        throw new SecurityException("STATUS_IPC_ONLY");
    }

    @Override public int delete(Uri uri, String selection, String[] selectionArgs) {
        throw new SecurityException("STATUS_IPC_ONLY");
    }

    @Override public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        throw new SecurityException("STATUS_IPC_ONLY");
    }
}
