// SPDX-License-Identifier: AGPL-3.0-or-later
package io.github.huaweiband2oplus.bridge.oppo.hook;

import io.github.huaweiband2oplus.bridge.oppo.hook.xposed.HookRuntime;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Bundle;
import io.github.huaweiband2oplus.bridge.oppo.hook.xposed.XC_MethodHook;
import io.github.huaweiband2oplus.bridge.oppo.hook.xposed.XposedBridge;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Rings and dismissals between the OPPO clock and the band. Hook targets come from log strings, not renamed types. */
public final class ClockAlarmHook {
    public static final String CLOCK = "com.coloros.alarmclock";
    static final String AUTHORITY = "io.github.huaweiband2oplus.bridge.oppo.phone-alarm";
    private static final String RING_ANCHOR = "AlarmKlaxon.start() alarmSchedule:";
    private static final String STOP_ANCHOR = "AlarmService.onStartCommand() with";
    private static final Pattern SCHEDULE_ID = Pattern.compile("\\bmId=(\\d+)");
    private static final Pattern SCHEDULE_LABEL = Pattern.compile("mLabel='([^']*)'");
    private static final AtomicBoolean installed = new AtomicBoolean();
    private static volatile int ringingScheduleId = -1;
    private static volatile Object ringingSchedule;
    private static volatile boolean snoozed;
    private static volatile boolean snapshotReceiverRegistered;

    private ClockAlarmHook() {}

    public static void install(Context context, ClassLoader loader) {
        if (context == null || loader == null || !installed.compareAndSet(false, true)) return;
        List<String> apks = new ArrayList<>();
        if (context.getApplicationInfo() != null) {
            if (context.getApplicationInfo().sourceDir != null) apks.add(context.getApplicationInfo().sourceDir);
            String[] splits = context.getApplicationInfo().splitSourceDirs;
            if (splits != null) for (String split : splits) if (split != null) apks.add(split);
        }
        int ring = 0;
        int stop = 0;
        try {
            ring = hookRing(apks, loader);
        } catch (Throwable failure) {
            skip(failure);
        }
        try {
            stop = hookStop(apks, loader);
        } catch (Throwable failure) {
            skip(failure);
        }
        report(context, ring, stop);
        // 1.3.3: the clock process can read its own alarm table (same uid), so push a
        // snapshot of every alarm's repeat rule to the bridge whenever the phone's next
        // alarm changes; the bridge maps the rule onto the band's repeat bitmap instead
        // of writing 0 (which the band treats as "ring every day").
        registerAlarmSnapshot(context.getApplicationContext());
        pushAlarmSnapshot(context.getApplicationContext());
    }

    private static void registerAlarmSnapshot(Context app) {
        if (snapshotReceiverRegistered || app == null) return;
        try {
            BroadcastReceiver receiver = new BroadcastReceiver() {
                @Override public void onReceive(Context context, Intent intent) {
                    pushAlarmSnapshot(context.getApplicationContext());
                }
            };
            IntentFilter filter = new IntentFilter(android.app.AlarmManager.ACTION_NEXT_ALARM_CLOCK_CHANGED);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);
            } else {
                app.registerReceiver(receiver, filter);
            }
            snapshotReceiverRegistered = true;
        } catch (Throwable failure) {
            skip(failure);
        }
    }

    /**
     * Reads the clock's own schedules provider (in-process, same uid — no exported
     * provider needed) and pushes a compact snapshot: every alarm's hour, minute, repeat
     * rule and enabled flag. The schema is discovered defensively and dumped to the log
     * once, so a mismatch on a real device is diagnosable from LSPosed logs.
     */
    private static void pushAlarmSnapshot(Context app) {
        if (app == null) return;
        try {
            android.database.Cursor cursor = app.getContentResolver().query(
                    android.net.Uri.parse("content://com.coloros.alarmclock.alarmclock/schedules"),
                    null, null, null, null);
            if (cursor == null) {
                HookRuntime.log("CLOCK_ALARMS_QUERY_NULL");
                return;
            }
            org.json.JSONArray out = new org.json.JSONArray();
            StringBuilder schema = new StringBuilder();
            try {
                String[] names = cursor.getColumnNames();
                while (cursor.moveToNext()) {
                    org.json.JSONObject alarm = new org.json.JSONObject();
                    for (int i = 0; i < names.length; i++) {
                        String column = names[i] == null ? "" : names[i];
                        String lower = column.toLowerCase(java.util.Locale.ROOT);
                        String text;
                        try { text = cursor.getString(i); } catch (Throwable unreadable) { text = null; }
                        if (text == null) continue;
                        if (schema.length() < 800) {
                            if (schema.length() > 0) schema.append('|');
                            schema.append(column).append('=').append(text, 0, Math.min(text.length(), 24));
                        }
                        if (lower.contains("hour")) putInt(alarm, "hour", text);
                        else if (lower.contains("minut")) putInt(alarm, "minute", text);
                        else if (lower.contains("day")) {
                            int raw = parseInt(text, -1);
                            if (raw >= 0) {
                                alarm.put("daysRaw", raw);
                                alarm.put("days", rawIntToDays(raw));
                            } else {
                                alarm.put("days", normalizeDaysCsv(text));
                            }
                        }
                        else if (lower.contains("enable")) alarm.put("enabled", !"0".equals(text.trim()) && !"false".equalsIgnoreCase(text.trim()));
                        else if (lower.contains("label") || lower.contains("message") || lower.contains("title"))
                            alarm.put("label", text);
                        else if (lower.equals("_id") || lower.equals("mid") || lower.endsWith("_id") || lower.endsWith("id")) putInt(alarm, "id", text);
                    }
                    if (alarm.has("hour") && alarm.has("minute")) out.put(alarm);
                }
            } finally {
                cursor.close();
            }
            HookRuntime.log("CLOCK_ALARMS_SCHEMA " + schema);
            org.json.JSONObject payload = new org.json.JSONObject();
            payload.put("at", System.currentTimeMillis());
            payload.put("alarms", out);
            Bundle extras = new Bundle();
            extras.putString("alarms", payload.toString());
            extras.putString("hook", "snapshot alarms=" + out.length());
            app.getContentResolver().call(AUTHORITY, "alarms", null, extras);
            HookRuntime.log("CLOCK_ALARMS_PUSHED n=" + out.length());
        } catch (Throwable failure) {
            HookRuntime.log("CLOCK_ALARMS_SNAPSHOT_FAILED " + failure.getClass().getSimpleName());
        }
    }

    /** Bit0=Mon … bit6=Sun (modern AOSP deskclock order) → "2,3,…" Calendar dows. */
    private static String rawIntToDays(int raw) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 7; i++) {
            if ((raw & (1 << i)) == 0) continue;
            int dow = i == 6 ? java.util.Calendar.SUNDAY : java.util.Calendar.MONDAY + i;
            if (sb.length() > 0) sb.append(',');
            sb.append(dow);
        }
        return sb.toString();
    }

    /** Accepts CSV of Calendar dows (1=Sun…7=Sat); returns "" when not parseable. */
    private static String normalizeDaysCsv(String text) {
        StringBuilder sb = new StringBuilder();
        for (String part : text.split("[, ]+")) {
            int v = parseInt(part, -1);
            if (v >= java.util.Calendar.SUNDAY && v <= java.util.Calendar.SATURDAY) {
                if (sb.length() > 0) sb.append(',');
                sb.append(v);
            }
        }
        return sb.toString();
    }

    private static void putInt(org.json.JSONObject target, String key, String text) {
        int value = parseInt(text, -1);
        if (value < 0) return;
        try { target.put(key, value); } catch (org.json.JSONException ignored) { }
    }

    private static int parseInt(String text, int fallback) {
        try { return (int) Long.parseLong(text.trim()); } catch (Throwable bad) { return fallback; }
    }

    private static int hookRing(List<String> apks, ClassLoader loader) throws Exception {
        List<Method> methods = anchored(apks, loader, RING_ANCHOR);
        if (methods.isEmpty()) methods = named(loader, "com.oplus.alarmclock.alert.AlarmKlaxon", "start");
        if (methods.isEmpty()) throw new NoSuchMethodException(RING_ANCHOR);
        for (Method method : methods) {
            XposedBridge.hookMethod(method, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        forwardRing(contextOf(param), param.args);
                    } catch (Throwable failure) {
                        skip(failure);
                    }
                }
            });
        }
        return methods.size();
    }

    private static int hookStop(List<String> apks, ClassLoader loader) throws Exception {
        List<Method> methods = anchored(apks, loader, STOP_ANCHOR);
        if (methods.isEmpty()) methods = named(loader, "com.oplus.alarmclock.alert.AlarmService", "onStartCommand");
        if (methods.isEmpty()) throw new NoSuchMethodException(STOP_ANCHOR);
        for (Method method : methods) {
            XposedBridge.hookMethod(method, new XC_MethodHook() {
                @Override protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        forwardStop(contextOf(param), param.args);
                    } catch (Throwable failure) {
                        skip(failure);
                    }
                }
            });
        }
        return methods.size();
    }


    private static void forwardRing(Context context, Object[] args) {
        Object schedule = null;
        String text = null;
        if (args != null) for (Object arg : args) {
            if (!(arg instanceof Context) && arg != null) {
                String rendered = String.valueOf(arg);
                if (rendered.contains("mId=")) {
                    schedule = arg;
                    text = rendered;
                    break;
                }
            }
        }
        if (schedule == null) return;
        Integer id = alarmId(schedule, text);
        if (id == null) {
            HookRuntime.log("CLOCK_ALARM_ID_MISSING");
            return;
        }
        ringingSchedule = schedule;
        ringingScheduleId = id;
        Context app = context.getApplicationContext() == null ? context : context.getApplicationContext();
        call(app, 0, id, labelOf(schedule, text));
    }

    private static void forwardStop(Context context, Object[] args) {
        Intent intent = null;
        if (args != null) for (Object arg : args) {
            if (arg instanceof Intent found) {
                intent = found;
                break;
            }
        }
        if (intent == null || !stopAction(intent.getAction()) || intent.getData() == null) return;
        long raw;
        try {
            raw = android.content.ContentUris.parseId(intent.getData());
        } catch (RuntimeException bad) {
            return;
        }
        if (raw < 0 || raw > Integer.MAX_VALUE) return;
        int op = intent.getBooleanExtra("IS_ALARM_DISMISSED", false) ? 1 : 2;
        snoozed = op == 2;
        if (op == 1) {
            ringingSchedule = null;
            ringingScheduleId = -1;
        }
        call(context, op, (int) raw, "");
    }

    static boolean stopAction(String action) {
        return "STOP_ALARM".equals(action) || "com.oplus.alarmclock.STOP_ALARM".equals(action)
                || (action != null && action.endsWith(".STOP_ALARM"));
    }

    /**
     * Uses {@code getAlarmId} while the clock class still has it. An obfuscated build prints the id
     * in {@code toString} as {@code mId=}. The short name {@code p()} and the field {@code mId}
     * change with the host build, so reading them returns a different alarm.
     */
    private static Integer alarmId(Object schedule, String text) {
        try {
            Method named = schedule.getClass().getMethod("getAlarmId");
            Object value = named.invoke(schedule);
            if (value instanceof Number number && number.intValue() >= 0 && number.longValue() <= Integer.MAX_VALUE) {
                return number.intValue();
            }
        } catch (NoSuchMethodException missing) {
            // Renamed builds print the id in toString instead.
        } catch (ReflectiveOperationException failure) {
            return null;
        }
        Matcher matcher = SCHEDULE_ID.matcher(text == null ? "" : text);
        if (!matcher.find()) return null;
        try {
            long raw = Long.parseLong(matcher.group(1));
            if (raw < 0 || raw > Integer.MAX_VALUE) return null;
            return (int) raw;
        } catch (NumberFormatException bad) {
            return null;
        }
    }

    private static String labelOf(Object schedule, String text) {
        try {
            Method named = schedule.getClass().getMethod("getLabel");
            Object value = named.invoke(schedule);
            return value == null ? "" : value.toString();
        } catch (ReflectiveOperationException missing) {
            Matcher matcher = SCHEDULE_LABEL.matcher(text == null ? "" : text);
            return matcher.find() ? matcher.group(1) : "";
        }
    }

    private static void call(Context context, int op, int id, String label) {
        if (context == null) return;
        Bundle extras = new Bundle();
        extras.putInt("op", op);
        extras.putInt("id", id);
        extras.putInt("alertTimeSec", (int) (System.currentTimeMillis() / 1000L));
        extras.putString("label", label == null ? "" : label);
        if (op == 0) extras.putParcelable("reply", new android.os.Messenger(
                new android.os.Handler(android.os.Looper.getMainLooper()) {
                    @Override public void handleMessage(android.os.Message message) {
                        int bandOp = message.arg1;
                        int bandId = message.arg2;
                        if (bandOp != 1 && bandOp != 2) return;
                        if (ringingScheduleId < 0 && bandId > 0) ringingScheduleId = bandId;
                        HookRuntime.log("CLOCK_ALARM_REPLY op=" + bandOp
                                + " id=" + ringingScheduleId);
                        stopRinging(context, bandOp);
                        if (bandOp == 1) {
                            snoozed = false;
                            ringingSchedule = null;
                            ringingScheduleId = -1;
                        }
                    }
                }));
        try {
            context.getContentResolver().call(AUTHORITY, "operation", null, extras);
        } catch (RuntimeException denied) {
            HookRuntime.log("CLOCK_ALARM_CALL_FAILED "
                    + denied.getClass().getSimpleName());
        }
    }

    private static Context contextOf(XC_MethodHook.MethodHookParam param) {
        if (param.args != null) for (Object arg : param.args) {
            if (arg instanceof Context context) return context;
        }
        if (param.thisObject instanceof Context context) return context;
        return null;
    }


    private static void stopRinging(Context context, int op) {
        int id = ringingScheduleId;
        if (context == null || id < 0) {
            HookRuntime.log("CLOCK_ALARM_STOP_NO_ID");
            return;
        }
        if (op == 1 && snoozed) cancelSnooze(context);
        Intent stop = new Intent();
        stop.setClassName(CLOCK, "com.oplus.alarmclock.alert.AlarmService");
        stop.setAction("STOP_ALARM");
        stop.setData(android.content.ContentUris.withAppendedId(
                android.net.Uri.parse("content://com.coloros.alarmclock.alarmclock/schedules"), id));
        stop.putExtra("IS_ALARM_DISMISSED", op == 1);
        try {
            context.getApplicationContext().startForegroundService(stop);
            HookRuntime.log("CLOCK_ALARM_STOP op=" + op + " id=" + id);
        } catch (RuntimeException failure) {
            HookRuntime.log("CLOCK_ALARM_STOP_FAILED "
                    + failure.getClass().getSimpleName());
        }
    }
    /** AlarmReceiver cancels the snooze timer when the schedule extra is present and both flags are false. */
    private static void cancelSnooze(Context context) {
        if (!(ringingSchedule instanceof android.os.Parcelable schedule)) return;
        Intent cancel = new Intent("com.oplus.alarmclock.alarmclock.cancel_snooze");
        cancel.setPackage(CLOCK);
        cancel.putExtra("intent.extra.alarm", schedule);
        try {
            context.sendBroadcast(cancel);
        } catch (RuntimeException failure) {
            HookRuntime.log("CLOCK_SNOOZE_CANCEL_FAILED "
                    + failure.getClass().getSimpleName());
        }
    }


    private static List<Method> anchored(List<String> apks, ClassLoader loader, String anchor) {
        try {
            return resolve(apks, loader, anchor);
        } catch (Throwable failure) {
            skip(failure);
            return List.of();
        }
    }

    private static void report(Context context, int ring, int stop) {
        String version = "unknown";
        try {
            version = context.getPackageManager().getPackageInfo(context.getPackageName(), 0).versionName;
        } catch (Exception ignored) { }
        Bundle extras = new Bundle();
        extras.putString("hook", "version=" + version + " ring=" + ring + " stop=" + stop);
        try {
            context.getContentResolver().call(AUTHORITY, "status", null, extras);
        } catch (RuntimeException failure) {
            HookRuntime.log("CLOCK_HOOK_REPORT_FAILED "
                    + failure.getClass().getSimpleName());
        }
    }

    private static List<Method> resolve(List<String> apks, ClassLoader loader, String anchor) throws Exception {
        List<Method> methods = new ArrayList<>();
        for (String apk : apks) {
            for (DexAnchors.MethodRef ref : DexAnchors.methodsReferencing(apk, anchor)) {
                Class<?> type = loadType(ref.classDescriptor(), loader);
                Class<?>[] params = new Class<?>[ref.parameters().length];
                for (int i = 0; i < params.length; i++) params[i] = loadType(ref.parameters()[i], loader);
                Method method = type.getDeclaredMethod(ref.name(), params);
                method.setAccessible(true);
                methods.add(method);
            }
        }
        return methods;
    }

    private static List<Method> named(ClassLoader loader, String className, String name) throws ClassNotFoundException {
        List<Method> methods = new ArrayList<>();
        Class<?> type = Class.forName(className, false, loader);
        Method widest = null;
        for (Method method : type.getDeclaredMethods()) {
            if (!method.getName().equals(name)) continue;
            if (widest == null || method.getParameterCount() > widest.getParameterCount()) widest = method;
        }
        if (widest != null) {
            widest.setAccessible(true);
            methods.add(widest);
        }
        return methods;
    }

    private static Class<?> loadType(String descriptor, ClassLoader loader) throws ClassNotFoundException {
        return switch (descriptor) {
            case "I" -> int.class;
            case "J" -> long.class;
            case "Z" -> boolean.class;
            case "B" -> byte.class;
            case "S" -> short.class;
            case "C" -> char.class;
            case "F" -> float.class;
            case "D" -> double.class;
            case "V" -> void.class;
            default -> {
                String name = descriptor.replace('/', '.');
                if (name.startsWith("L") && name.endsWith(";")) name = name.substring(1, name.length() - 1);
                yield Class.forName(name, false, loader);
            }
        };
    }

    private static void skip(Throwable failure) {
        HookRuntime.log("CLOCK_ALARM_HOOK_SKIPPED " + failure.getClass().getSimpleName());
    }
}
