package io.github.huaweiband2oplus.bridge.integration;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;

/**
 * ContentProvider for device card data shared with OPPO device center.
 */
public class DeviceCardProvider extends ContentProvider {
    public static final Uri URI = Uri.parse("content://io.github.huaweiband2oplus.bridge.devicecard");

    @Override
    public boolean onCreate() { return true; }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        return null;
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        if ("getBandSnapshot".equals(method)) {
            Bundle result = new Bundle();
            // Return band connection status
            return result;
        }
        return null;
    }

    @Override
    public String getType(Uri uri) { return "vnd.android.cursor.dir/vnd.huaweiband.devicecard"; }
    @Override
    public Uri insert(Uri uri, ContentValues values) { return null; }
    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) { return 0; }
    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) { return 0; }
}
