package io.github.huaweiband2oplus.bridge.data;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * Local SQLite store for health records from Huawei Band.
 * Records are queued here and drained to OPPO Health by the import hook.
 */
public class HealthRecordStore {
    private static final String DB_NAME = "huawei_band_health.db";
    private static final int DB_VERSION = 1;
    private static final String TABLE = "health_records";
    private static HealthRecordStore instance;

    private final SQLiteOpenHelper db;

    private HealthRecordStore(Context context) {
        db = new StoreOpenHelper(context.getApplicationContext());
    }

    public static synchronized HealthRecordStore get(Context context) {
        if (instance == null) instance = new HealthRecordStore(context);
        return instance;
    }

    public long insert(HealthRecord record) {
        SQLiteDatabase sqLite = db.getWritableDatabase();
        ContentValues values = new ContentValues();
        values.put("record_id", record.recordId);
        values.put("device_id", record.deviceId);
        values.put("kind", record.kind);
        values.put("start_ms", record.startMs);
        values.put("end_ms", record.endMs);
        values.put("value", record.value);
        values.put("calories", record.calories);
        values.put("distance", record.distance);
        values.put("timezone", record.timezone);
        values.put("revision", record.revision);
        values.put("measurement_mode", record.measurementMode);
        values.put("imported", 0);
        return sqLite.insert(TABLE, null, values);
    }

    public List<HealthRecord> pending(String deviceId) {
        List<HealthRecord> records = new ArrayList<>();
        SQLiteDatabase sqLite = db.getReadableDatabase();
        Cursor cursor = sqLite.query(TABLE, null,
                "device_id = ? AND imported = 0", new String[]{deviceId},
                null, null, "start_ms ASC");
        if (cursor != null) {
            while (cursor.moveToNext()) {
                records.add(readCursor(cursor));
            }
            cursor.close();
        }
        return records;
    }

    public List<HealthRecord> all(String deviceId) {
        List<HealthRecord> records = new ArrayList<>();
        SQLiteDatabase sqLite = db.getReadableDatabase();
        Cursor cursor = sqLite.query(TABLE, null,
                "device_id = ?", new String[]{deviceId},
                null, null, "start_ms ASC");
        if (cursor != null) {
            while (cursor.moveToNext()) {
                records.add(readCursor(cursor));
            }
            cursor.close();
        }
        return records;
    }

    public void markImported(List<String> recordIds) {
        if (recordIds.isEmpty()) return;
        SQLiteDatabase sqLite = db.getWritableDatabase();
        sqLite.beginTransaction();
        try {
            for (String id : recordIds) {
                ContentValues values = new ContentValues();
                values.put("imported", 1);
                sqLite.update(TABLE, values, "record_id = ?", new String[]{id});
            }
            sqLite.setTransactionSuccessful();
        } finally {
            sqLite.endTransaction();
        }
    }

    public int pendingCount(String deviceId) {
        SQLiteDatabase sqLite = db.getReadableDatabase();
        Cursor cursor = sqLite.rawQuery(
                "SELECT COUNT(*) FROM " + TABLE + " WHERE device_id = ? AND imported = 0",
                new String[]{deviceId});
        if (cursor != null) {
            int count = cursor.moveToFirst() ? cursor.getInt(0) : 0;
            cursor.close();
            return count;
        }
        return 0;
    }

    private HealthRecord readCursor(Cursor cursor) {
        HealthRecord r = new HealthRecord();
        r.recordId = cursor.getString(cursor.getColumnIndexOrThrow("record_id"));
        r.deviceId = cursor.getString(cursor.getColumnIndexOrThrow("device_id"));
        r.kind = cursor.getString(cursor.getColumnIndexOrThrow("kind"));
        r.startMs = cursor.getLong(cursor.getColumnIndexOrThrow("start_ms"));
        r.endMs = cursor.getLong(cursor.getColumnIndexOrThrow("end_ms"));
        int valueCol = cursor.getColumnIndex("value");
        r.value = !cursor.isNull(valueCol) ? cursor.getLong(valueCol) : null;
        int calCol = cursor.getColumnIndex("calories");
        r.calories = !cursor.isNull(calCol) ? cursor.getLong(calCol) : null;
        int distCol = cursor.getColumnIndex("distance");
        r.distance = !cursor.isNull(distCol) ? cursor.getDouble(distCol) : null;
        r.timezone = cursor.getString(cursor.getColumnIndexOrThrow("timezone"));
        r.revision = cursor.getInt(cursor.getColumnIndexOrThrow("revision"));
        r.measurementMode = cursor.getString(cursor.getColumnIndexOrThrow("measurement_mode"));
        return r;
    }

    private static class StoreOpenHelper extends SQLiteOpenHelper {
        StoreOpenHelper(Context context) {
            super(context, DB_NAME, null, DB_VERSION);
        }

        @Override
        public void onCreate(SQLiteDatabase db) {
            db.execSQL("CREATE TABLE " + TABLE + " (" +
                    "record_id TEXT PRIMARY KEY," +
                    "device_id TEXT NOT NULL," +
                    "kind TEXT NOT NULL," +
                    "start_ms INTEGER NOT NULL," +
                    "end_ms INTEGER NOT NULL," +
                    "value INTEGER," +
                    "calories INTEGER," +
                    "distance REAL," +
                    "timezone TEXT," +
                    "revision INTEGER DEFAULT 0," +
                    "measurement_mode TEXT," +
                    "imported INTEGER DEFAULT 0)");
            db.execSQL("CREATE INDEX idx_pending ON " + TABLE + " (device_id, imported)");
        }

        @Override
        public void onUpgrade(SQLiteDatabase db, int oldV, int newV) {
            db.execSQL("DROP TABLE IF EXISTS " + TABLE);
            onCreate(db);
        }
    }
}
