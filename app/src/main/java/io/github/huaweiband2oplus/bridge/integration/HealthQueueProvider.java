package io.github.huaweiband2oplus.bridge.integration;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.UriMatcher;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Bundle;

import io.github.huaweiband2oplus.bridge.data.HealthRecord;
import io.github.huaweiband2oplus.bridge.data.HealthRecordStore;

/**
 * ContentProvider bridging health records between Huawei Band service and OPPO Health hook.
 * Provides query interface for pending records and ack notification.
 */
public class HealthQueueProvider extends ContentProvider {
    public static final Uri URI = Uri.parse("content://io.github.huaweiband2oplus.bridge.healthqueue");
    public static final Uri RECORDS_URI = Uri.parse("content://io.github.huaweiband2oplus.bridge.healthqueue/records");
    public static final Uri STEP_REPAIRED_URI = Uri.parse("content://io.github.huaweiband2oplus.bridge.healthqueue/steprepaired");

    private static final int CODE_RECORDS = 1;
    private static final int CODE_STEP_REPAIRED = 2;

    private HealthRecordStore store;

    @Override
    public boolean onCreate() {
        store = HealthRecordStore.get(getContext());
        return true;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        MatrixCursor cursor = new MatrixCursor(new String[]{"recordId", "revision", "record"});
        if (RECORDS_URI.equals(uri)) {
            String deviceId = selectionArgs != null && selectionArgs.length > 0 ? selectionArgs[0] : null;
            if (deviceId == null) return cursor;
            for (HealthRecord record : store.all(deviceId)) {
                cursor.addRow(new Object[]{
                        record.recordId, record.revision, record.toJson().toString()
                });
            }
        }
        return cursor;
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        if ("ackBatch".equals(method)) {
            String account = extras.getString("account");
            String[] recordIds = extras.getStringArray("recordIds");
            if (recordIds != null) {
                store.markImported(java.util.Arrays.asList(recordIds));
                Bundle result = new Bundle();
                result.putInt("acknowledged", recordIds.length);
                return result;
            }
        }
        if ("ackSingle".equals(method)) {
            String recordId = extras.getString("recordId");
            if (recordId != null) {
                store.markImported(java.util.Collections.singletonList(recordId));
                Bundle result = new Bundle();
                result.putInt("acknowledged", 1);
                return result;
            }
        }
        if ("scheduleStepAudits".equals(method)) {
            Bundle result = new Bundle();
            result.putBoolean("scheduled", true);
            return result;
        }
        return null;
    }

    @Override
    public String getType(Uri uri) { return "vnd.android.cursor.dir/vnd.huaweiband.healthrecord"; }
    @Override
    public Uri insert(Uri uri, ContentValues values) { return null; }
    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) { return 0; }
    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) { return 0; }
}
