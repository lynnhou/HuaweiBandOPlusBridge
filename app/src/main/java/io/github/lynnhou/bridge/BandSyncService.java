package io.github.lynnhou.bridge;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Build;
import android.os.IBinder;
import android.util.Log;

import java.util.Set;

import io.github.bandbridge.core.BandSession;
import io.github.bandbridge.core.data.DeviceInit;
import io.github.lynnhou.bridge.oppo.data.BandCatalog;
import io.github.lynnhou.bridge.oppo.data.LocalPrefs;

/** Foreground owner of the BLE session, the weather hand-off and phone-to-band notifications. */
public final class BandSyncService extends Service {
    private static final String TAG = "HuaweiOplusBridge";
    public static final String ACTION_START = "io.github.lynnhou.bridge.START";
    public static final String ACTION_STOP = "io.github.lynnhou.bridge.STOP";
    private static final int NOTIFICATION_ID = 2026;
    private static final String CHANNEL = "band_bridge";
    private static final long SCAN_HINT_MS = 45_000L;
    private static final long WEATHER_PERIOD_MS = 30L * 60_000L;
    /** Keep the host's device card fresh so its silent-timeout grace never flips it to 已断开. */
    private static final long LINK_HEARTBEAT_MS = 20_000L;
    /** Low-frequency watchdog: if ColorOS reclaims the FGS process, bring the bridge back. */
    private static final long WATCHDOG_INTERVAL_MS = 15L * 60_000L;
    /** Refresh the device space card every 2 minutes so it stays visible. */
    private static final long DEVICE_SPACE_REFRESH_MS = 2L * 60_000L;
    private static volatile long lastDeviceSpaceRefresh;
    private static final Uri WEATHER_UPDATED = Uri.parse(
            "content://io.github.lynnhou.bridge.oppo.weather/snapshot");

    private static volatile boolean running;
    private static volatile BandSyncService instance;

    private BandSession session;
    private android.os.Handler hintHandler;
    private long scanStartAt;
    private ContentObserver weatherObserver;
    private PendingIntent watchdogIntent;

    public static boolean isRunning() { return running; }

    /** Live session accessor used by the alarm / tools UI. Never keep the returned object. */
    public static BandSession session() {
        BandSyncService current = instance;
        return current == null ? null : current.session;
    }

    public static boolean isConnected() {
        BandSession s = session();
        return s != null && s.isReady();
    }

    /** Called by the notification listener; safe when the service is not running. */
    public static boolean pushNotification(String app, String title, String text, byte type) {
        return pushNotification(app, title, text, type, 0, "", "", "");
    }

    public static boolean pushNotification(String app, String title, String text, byte type,
                                           int id, String key, String channel, String category) {
        BandSession s = session();
        return s != null && s.sendNotification(app, title, text, type, id, key, channel, category);
    }

    public static void removeNotification(byte type, String app, String key, int id,
                                          String channel, String category) {
        BandSession s = session();
        if (s != null) s.removeNotification(type, app, key, id, channel, category);
    }

    /** Stop the band's ringing alarm by clearing all slots, then re-send the current alarm list.
     *  Called when the phone dismisses an alarm notification. */
    public static void stopAlarmRinging() {
        BandSession s = session();
        if (s == null) return;
        s.clearAlarms();
        BandSyncService current = instance;
        if (current != null && current.hintHandler != null) {
            current.hintHandler.post(() -> {
                try { AlarmBridge.syncNow(current); } catch (Throwable ignored) { }
            });
        }
    }

    /** Re-apply the user's stress switch after every reconnect (Huawei Health does the same). */
    public static void reapplyStressSwitch() {
        BandSyncService current = instance;
        BandSession s = current == null ? null : current.session;
        if (s == null || !s.isReady()) return;
        try { s.setStressEnabled(BridgePrefs.stressSwitch(current.getApplicationContext())); }
        catch (Throwable ignored) { }
    }

    /** Triggered from the tools dialog; starts a 60 s on-band stress calibration. */
    public static boolean calibrateStress() {
        BandSyncService current = instance;
        BandSession s = current == null ? null : current.session;
        return s != null && s.calibrateStress();
    }

    @Override public void onCreate() {
        super.onCreate();
        instance = this;
        createChannel();
        hintHandler = new android.os.Handler(android.os.Looper.getMainLooper());
        try {
            startForeground(NOTIFICATION_ID, notification("正在启动"));
        } catch (Throwable failure) {
            // A background FGS start after an update can be refused by Android 12+. BLE still
            // works without the notification; MainActivity will re-foreground on next open.
            Log.w(TAG, "foreground start unavailable: " + failure.getClass().getSimpleName());
        }
        takeNativeOwnership();
        // Clear any stale yield flags so the device space card is visible from the start.
        try {
            getContentResolver().call(
                    android.net.Uri.parse("content://io.github.lynnhou.bridge.oppo.devices/device_info_table_new"),
                    "forceCardRefresh", null, null);
        } catch (Throwable ignored) { }
        // An in-place update changes the picture URI. Bump the card revision once so every
        // Health / device-space process re-reads bandDisplay and drops its stale default icon.
        try {
            new io.github.lynnhou.bridge.oppo.data.BandStateRepository(
                    getApplicationContext()).noteDeviceImage();
        } catch (Throwable ignored) { }
        registerWeatherObserver();
        scheduleWeather(60_000L);
        // Warm the independent multi-day forecast early (city is picked up from the Health
        // snapshot on the first weather read; this call retries with the cached city).
        try { HuaweiWeatherSource.refreshForecast(getApplicationContext()); }
        catch (Throwable ignored) { }
        // A fresh 7-day forecast must reach the band immediately; waiting for the next
        // hourly weather send was why the band's "next days" page stayed blank.
        OpenMeteoWeather.setOnUpdated(() -> {
            BridgePrefs.setForecastInfo(this, HuaweiWeatherSource.describe(this));
            SyncLog.append(this, "weather", "多日预报已更新 · "
                    + HuaweiWeatherSource.describe(this) + " · 通知手环重收天气");
            BandSession s = session;
            if (s != null && s.isReady() && hintHandler != null) hintHandler.post(s::weatherChanged);
        });
        BridgePrefs.setForecastInfo(this, HuaweiWeatherSource.describe(this));
        scheduleHeartbeat(0L);
        // Phone media session -> band music page. The listener is a plain callback, so the
        // service can be destroyed without leaking it.
        PhoneMediaBridge.setListener(this::onMediaChanged);
        BatteryBridge.register(this);
        // Live mirror: any create/edit/cancel in the system clock reaches the band at once.
        AlarmBridge.register(this);
        scheduleWatchdog();
        SyncLog.append(this, "service", "前台服务已启动 · 开始搜索华为穿戴");
    }

    /**
     * Send one software-side health switch to a connected band. The caller persists the
     * preference itself (synchronously on the UI thread), so a toggle made while the band
     * is disconnected is still remembered and re-sent on the next connect, exactly as
     * Huawei Health does. which: 0 = automatic stress, 1 = sensors, 2 = capability list,
     * 3 = pulse-wave arrhythmia analysis (activate + auto detect + alert),
     * 5 = SpO2 mode (0 off / 1 sleep / 2 all-day).
     */
    public static boolean sendHealthSwitch(Context context, int which, boolean enabled) {
        Context app = context.getApplicationContext();
        BandSyncService current = instance;
        BandSession s = current == null ? null : current.session;
        boolean sent = false;
        // 能力清单 / 睡眠呼吸暂停筛查是「连接时上传一次」型设置：关闭没有对应的手环命令。
        // 把这种情况当失败会弹误导性的「下发失败」提示（12-22 早晨实测）。
        boolean offWithoutCommand = (which == 2 || which == 4) && !enabled;
        if (s != null && s.isReady()) {
            sent = switch (which) {
                case 0 -> s.setStressEnabled(enabled);
                case 1 -> s.enableHealthSensors(enabled);
                case 3 -> s.setArrhythmiaEnabled(enabled);
                case 5 -> {
                    int mode = enabled ? 2 : 0;
                    s.setSpo2Mode(mode);
                    yield s.sendSpo2Switch(mode == 2);
                }
                default -> enabled && s.uploadHealthFeatures();
            };
        }
        if (offWithoutCommand) sent = true;
        SyncLog.append(app, "health", "用户" + (enabled ? "开启" : "关闭") + "了"
                + (which == 0 ? "自动压力检测" : which == 1 ? "连续心率/TruSleep"
                : which == 3 ? "脉搏波心律失常分析"
                : which == 4 ? "睡眠呼吸暂停筛查"
                : which == 5 ? "血氧监测" : "脉搏波与心律失常能力清单")
                + (offWithoutCommand ? " · 已记录，下次连接不再上传"
                : (sent ? " ﾷ 已下发手环" : " · 手环未连接，将在下次连接时重发")));
        return sent;
    }

    /** Tonight's SpO2 window: the learned sleep window, or a fixed 21:00→08:00 nightly window
     *  until the first TruSleep night has been learned (first-night coverage — otherwise the
     *  scheduler never enables 0x24 and the first night produces nothing). */
    private static long[] spo2Window(Context context) {
        long start = BridgePrefs.spo2WinStart(context);
        long end = BridgePrefs.spo2WinEnd(context);
        if (start > 0 && end > start) return new long[] {start, end};
        java.time.ZonedDateTime now = java.time.ZonedDateTime.now(java.time.ZoneId.systemDefault());
        start = java.time.ZonedDateTime.of(now.toLocalDate(), java.time.LocalTime.of(21, 0),
                java.time.ZoneId.systemDefault()).toInstant().toEpochMilli();
        end = java.time.ZonedDateTime.of(now.toLocalDate().plusDays(1), java.time.LocalTime.of(8, 0),
                java.time.ZoneId.systemDefault()).toInstant().toEpochMilli();
        return new long[] {start, end};
    }

    private void onMediaChanged() {
        BandSession s = session;
        if (s != null && s.isReady() && hintHandler != null) {
            hintHandler.post(s::nowPlayingChanged);
        }
    }

    /**
     * ColorOS / other ROMs can freeze or reclaim a foreground-service process. When that
     * happens the BLE link dies and HuaweiLink's reconnect timer dies with it. A low-frequency
     * alarm re-issues ACTION_START: while the service is alive onStartCommand sees a live
     * session and returns immediately (no duplicate link); after a kill it rebuilds the
     * session and reconnects from the saved band address.
     */
    private void scheduleWatchdog() {
        try {
            android.app.AlarmManager am =
                    (android.app.AlarmManager) getSystemService(Context.ALARM_SERVICE);
            if (am == null) return;
            Intent start = new Intent(this, BandSyncService.class).setAction(ACTION_START);
            int flags = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                    ? PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
                    : PendingIntent.FLAG_UPDATE_CURRENT;
            watchdogIntent = PendingIntent.getService(this, 77, start, flags);
            am.setInexactRepeating(android.app.AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    android.os.SystemClock.elapsedRealtime() + WATCHDOG_INTERVAL_MS,
                    WATCHDOG_INTERVAL_MS, watchdogIntent);
        } catch (Throwable ignored) { }
    }

    private void cancelWatchdog() {
        try {
            if (watchdogIntent == null) return;
            android.app.AlarmManager am =
                    (android.app.AlarmManager) getSystemService(Context.ALARM_SERVICE);
            if (am != null) am.cancel(watchdogIntent);
            watchdogIntent.cancel();
            watchdogIntent = null;
        } catch (Throwable ignored) { }
    }

    /**
     * The host device-tab controller treats a snapshot older than ~25 s as "offline". The bridge
     * provider answers on demand, but preference pages and third-party bindings often read a
     * cached copy. Refreshing the connected flag + timestamp on a short interval keeps those
     * pages from showing 已与设备断开连接 while the band is actually streaming data.
     */
    private void scheduleHeartbeat(long delayMs) {
        if (hintHandler == null) return;
        hintHandler.removeCallbacks(linkHeartbeat);
        hintHandler.postDelayed(linkHeartbeat, delayMs);
    }

    private final Runnable linkHeartbeat = new Runnable() {
        @Override public void run() {
            if (!running) return;
            BandSession s = session;
            boolean ready = s != null && s.isReady();
            BridgePrefs.noteKeepalive(getApplicationContext());
            try {
                LocalPrefs state = LocalPrefs.open(getApplicationContext(), "band-state");
                if (state.getBoolean("registered", false)) {
                    state.edit()
                            .putBoolean("connected", ready)
                            .putLong("lastUpdateMs", System.currentTimeMillis())
                            .commit();
                    getContentResolver().notifyChange(android.net.Uri.parse(
                            "content://io.github.lynnhou.bridge.oppo.devices/bandDisplay"), null);
                }
            } catch (Throwable ignored) { }
            if (ready && s != null) {
                int level = s.battery();
                if (level >= 0 && level != BridgePrefs.bandBattery(BandSyncService.this))
                    BatteryBridge.onBand(BandSyncService.this, level);
                AlarmBridge.syncAsync(BandSyncService.this);
            }
            // Periodically force-refresh the device space card so the band stays visible.
            long now = System.currentTimeMillis();
            if (now - lastDeviceSpaceRefresh >= DEVICE_SPACE_REFRESH_MS) {
                lastDeviceSpaceRefresh = now;
                try {
                    getContentResolver().call(
                            android.net.Uri.parse("content://io.github.lynnhou.bridge.oppo.devices/device_info_table_new"),
                            "forceCardRefresh", null, null);
                } catch (Throwable ignored) { }
            }
            hintHandler.postDelayed(this, LINK_HEARTBEAT_MS);
        }
    };

    /** Single periodic weather refresh; replaces any pending tick. */
    private void scheduleWeather(long delayMs) {
        if (hintHandler == null) return;
        hintHandler.removeCallbacks(weatherTick);
        hintHandler.postDelayed(weatherTick, delayMs);
    }

    /**
     * The OPPO Health hook only publishes weather / forwards notifications while the bridge owns
     * the band. Do NOT call OwnershipController.takeOver(): that path disables com.mi.health,
     * which has nothing to do with a Huawei band. Just flip the mode flag.
     */
    private void takeNativeOwnership() {
        try {
            LocalPrefs.open(getApplicationContext(), "ownership").edit()
                    .putString("mode", "NATIVE").commit();
        } catch (Throwable failure) {
            Log.w(TAG, "ownership flag failed", failure);
        }
    }

    private void registerWeatherObserver() {
        try {
            weatherObserver = new ContentObserver(hintHandler) {
                @Override public void onChange(boolean selfChange) {
                    BandSession s = session;
                    if (s != null && s.isReady()) s.weatherChanged();
                }
            };
            getContentResolver().registerContentObserver(WEATHER_UPDATED, false, weatherObserver);
        } catch (Throwable ignored) { }
    }

    /**
     * If app data was wiped (the one-time uninstall needed to adopt the fixed signing key),
     * {@code bandbridge_link/addr} is gone. Recover it from the system Bluetooth bond list so
     * the band still reconnects without a full scan; HiChain may ask for one confirmation on
     * the band itself, but the OPPO binding id and all health history stay intact.
     */
    private void seedBondedAddress() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return;
        try {
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                    != PackageManager.PERMISSION_GRANTED) return;
            SharedPreferences link = getSharedPreferences("bandbridge_link", MODE_PRIVATE);
            if (!link.getString("addr", "").isEmpty()) return;
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            if (adapter == null) return;
            Set<BluetoothDevice> bonded = adapter.getBondedDevices();
            if (bonded == null) return;
            for (BluetoothDevice d : bonded) {
                String name;
                try { name = d.getName(); } catch (Throwable ignored) { continue; }
                if (name != null && BandCatalog.looksLikeBand(name)) {
                    link.edit().putString("addr", d.getAddress()).apply();
                    Log.i(TAG, "recovered bonded band address from system bond list");
                    break;
                }
            }
        } catch (Throwable ignored) { }
    }

    private final Runnable weatherTick = () -> {
        if (!running) return;
        HuaweiWeatherSource.requestRefresh(BandSyncService.this);
        HuaweiWeatherSource.refreshForecast(BandSyncService.this);
        BridgePrefs.setForecastInfo(this, HuaweiWeatherSource.describe(this));
        BandSession s = session;
        if (s != null && s.isReady()) s.weatherChanged();
        scheduleWeather(WEATHER_PERIOD_MS);
    };

    private final Runnable scanHintTick = () -> {
        if (running && session != null && !session.isReady()
                && System.currentTimeMillis() - scanStartAt >= SCAN_HINT_MS) {
            String hint = "一直搜不到手环：请确认已卸载华为运动健康、蓝牙已开启，然后回来重试";
            BridgePrefs.setStatus(this, hint);
            notifyStatus(hint);
        }
    };

    private void scheduleScanHint() {
        if (hintHandler == null) return;
        // Remove only this callback. A blanket removeCallbacksAndMessages(null) also killed
        // the link heartbeat and the weather tick on every reconnect.
        hintHandler.removeCallbacks(scanHintTick);
        hintHandler.postDelayed(scanHintTick, SCAN_HINT_MS);
        scheduleWeather(WEATHER_PERIOD_MS);
    }

    private void cancelScanHint() {
        if (hintHandler != null) hintHandler.removeCallbacks(scanHintTick);
        scheduleHeartbeat(0L);
        scheduleWeather(WEATHER_PERIOD_MS);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        // The watchdog alarm must not resurrect a bridge the user deliberately stopped.
        if (intent != null && ACTION_START.equals(intent.getAction())
                && !BridgePrefs.isEnabled(this)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (session != null) return START_STICKY;
        // 1.4.3 night-guard era: every real (re)build of the session — the morning ColorOS
        // restart, a root-guard resurrection after a night kill, a manual start — logs a
        // switch snapshot so an overnight prefs flip is visible on the timeline, and heals
        // the four health switches from the witness file first. The band then gets the
        // user's real settings on this connect instead of silently running with half of
        // them switched off.
        String healed = BridgePrefs.healHealthSwitches(this);
        String err = BridgePrefs.error(this);
        StringBuilder snap = new StringBuilder("服务启动 · 开关快照 压力=" + BridgePrefs.stressSwitch(this)
                + " 传感器=" + BridgePrefs.healthSensors(this)
                + " 清单=" + BridgePrefs.healthFeatures(this)
                + " 心律失常=" + BridgePrefs.arrhythmiaSwitch(this)
                + " 血氧模式=" + BridgePrefs.spo2Mode(this)
                + " 夜间保活=" + BridgePrefs.nightGuard(this));
        try {
            long ws = BridgePrefs.spo2WinStart(this), we = BridgePrefs.spo2WinEnd(this);
            if (ws > 0 && we > ws) {
                snap.append(" 血氧窗口=")
                        .append(java.time.ZonedDateTime.ofInstant(
                                java.time.Instant.ofEpochMilli(ws), java.time.ZoneId.systemDefault())
                                .toLocalTime().withNano(0).toString())
                        .append("→")
                        .append(java.time.ZonedDateTime.ofInstant(
                                java.time.Instant.ofEpochMilli(we), java.time.ZoneId.systemDefault())
                                .toLocalTime().withNano(0).toString());
            }
        } catch (Throwable ignored) { }
        if (!err.isEmpty()) snap.append(" 状态错误=").append(err);
        if (!healed.isEmpty()) snap.append(" ﾷ 自愈：").append(healed);
        SyncLog.append(this, "diag", snap.toString());
        running = true;
        seedBondedAddress();
        try {
            session = new BandSession(getApplicationContext(), new BandSession.Hooks() {
                @Override public void onState(String state) {
                    String label = switch (state) {
                        case "scanning" -> {
                            scanStartAt = System.currentTimeMillis();
                            scheduleScanHint();
                            yield "正在搜索手环…（请确保华为运动健康已断开手环）";
                        }
                        case "auth" -> {
                            cancelScanHint();
                            yield "正在认证（首次请在手环上确认配对）";
                        }
                        case "ready" -> {
                            cancelScanHint();
                            BridgePrefs.noteConnected(BandSyncService.this);
                            // Clear stale error from previous session so status shows "正常"
                            BridgePrefs.setError(BandSyncService.this, "");
                            BridgePrefs.setStage(BandSyncService.this, "");
                            // Immediately publish the device card so device space shows the band
                            // without waiting for the first sync round (which can take seconds).
                            // HealthBridge.publishDeviceCard writes registered=true to "band-state"
                            // and triggers DeviceCardProvider.URI notification.
                            try {
                                BandSession s = session;
                                if (s != null) {
                                    HealthBridge.publishDeviceCard(BandSyncService.this,
                                            BridgePrefs.deviceId(BandSyncService.this),
                                            BridgePrefs.mac(BandSyncService.this), s);
                                }
                            } catch (Throwable ignored) { }
                            // Force-refresh device space immediately so the card appears without
                            // waiting for the 2-minute heartbeat. forceCardRefresh clears stale
                            // yield flags, notifies DeviceCardProvider.URI, and sends refresh
                            // broadcasts to com.heytap.mydevices.
                            try {
                                getContentResolver().call(
                                        android.net.Uri.parse("content://io.github.lynnhou.bridge.oppo.devices/device_info_table_new"),
                                        "forceCardRefresh", null, null);
                            } catch (Throwable ignored) { }
                            lastDeviceSpaceRefresh = 0;
                            hintHandler.post(() -> {
                                BandSession s = session;
                                if (s == null) return;
                                s.syncNow();
                                s.weatherChanged();
                                s.nowPlayingChanged();
                                // 血氧模式（0 关闭 / 1 睡眠 / 2 全天连续）：每次连接按设置下发
                                s.setSpo2Mode(BridgePrefs.spo2Mode(BandSyncService.this));
                                long[] spo2Win = spo2Window(BandSyncService.this);
                                s.setSpo2Window(spo2Win[0], spo2Win[1]);
                                s.sendSpo2Switch(BridgePrefs.spo2Mode(BandSyncService.this) == 2);
                                // Huawei Health re-enables the health sensors and re-uploads the
                                // feature list on every connect; a reset band otherwise keeps
                                // pressure / pulse-wave arrhythmia research switched off.
                                // Each half is its own persisted switch so the UI can turn it off.
                                if (BridgePrefs.healthSensors(BandSyncService.this)) {
                                    s.enableHealthSensors(true);
                                }
                                if (BridgePrefs.healthFeatures(BandSyncService.this)) {
                                    s.uploadHealthFeatures();
                                    // 脉搏波心律失常分析：能力清单上传后，由同步线程下发
                                    // 激活/自动检测/提醒三条开关（GB HuaweiDataSyncArrhythmia）。
                                    if (BridgePrefs.arrhythmiaSwitch(BandSyncService.this)) {
                                        s.setArrhythmiaEnabled(true);
                                    }
                                }
                                SyncLog.append(BandSyncService.this, "health",
                                        "连接就绪 · 已按设置下发健康传感器与脉搏波/心律失常能力清单"
                                        + (BridgePrefs.arrhythmiaSwitch(BandSyncService.this)
                                                ? "与心律失常分析开关" : ""));
                                HuaweiWeatherSource.requestRefresh(BandSyncService.this);
                                HuaweiWeatherSource.refreshForecast(BandSyncService.this);
                                // Re-send the user's stress switch every session, like Huawei Health does.
                                reapplyStressSwitch();
                                // Force-write on every (re)connect so the band always holds the
                                // current phone alarm, regardless of the heartbeat dedupe.
                                AlarmBridge.syncNow(BandSyncService.this);
                                BridgeNotificationListener.flushBuffer();
                                // Publish "connected" immediately, not up to 20 s later.
                                scheduleHeartbeat(0L);
                                // Force-refresh the device space card so the band appears immediately.
                                lastDeviceSpaceRefresh = 0;
                            });
                            yield "手环已连接，数据同步中";
                        }
                        case "lost" -> {
                            BridgePrefs.noteReconnect(BandSyncService.this);
                            yield "连接断开，正在重连";
                        }
                        case "authfail" -> "认证失败，请在手环上确认配对或重新绑定";
                        case "scanfail" -> "蓝牙扫描失败，请检查蓝牙与定位权限";
                        case "off" -> "已停止";
                        default -> state;
                    };
                    BridgePrefs.setStatus(BandSyncService.this, label);
                    notifyStatus(label);
                    SyncLog.append(BandSyncService.this, "state", label);
                }

                @Override public void onData(int newSamples) {
                    HealthBridge.sync(BandSyncService.this, session);
                }

                @Override public org.json.JSONObject weather() {
                    return HuaweiWeatherSource.read(BandSyncService.this);
                }

                @Override public void weatherNeeded() {
                    HuaweiWeatherSource.requestRefresh(BandSyncService.this);
                }

                @Override public DeviceInit.Profile profile() {
                    // Neutral defaults keep the band's calorie/HR features active after pairing.
                    return new DeviceInit.Profile(170, 60f, 1990, 1, 1, 1);
                }

                @Override public org.json.JSONObject nowPlaying() {
                    return PhoneMediaBridge.snapshot();
                }

                @Override public void musicButton(int button) {
                    PhoneMediaBridge.dispatchKey(BandSyncService.this, button);
                }

                @Override public void onFindPhone(boolean start) {
                    if (start) FindPhoneBridge.start(BandSyncService.this);
                    else FindPhoneBridge.stop(BandSyncService.this);
                }

                @Override public void onBandBattery(int level) {
                    BatteryBridge.onBand(BandSyncService.this, level);
                }

                @Override public void onNotificationDismissed(String app, String key, int id, String channel, String category) {
                    // 手环端划掉通知 → 手机也停掉对应的系统通知
                    boolean isAlarm = "闹钟".equals(app) || (category != null && category.toLowerCase().contains("alarm"));
                    try {
                        Intent cancel = new Intent("io.github.lynnhou.bridge.CANCEL_NOTIFICATION")
                                .setPackage(getPackageName())
                                .putExtra("key", key == null ? "" : key)
                                .putExtra("id", id)
                                .putExtra("app", app == null ? "" : app)
                                .putExtra("channel", channel == null ? "" : channel)
                                .putExtra("category", category == null ? "" : category)
                                .addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY);
                        sendBroadcast(cancel);
                        SyncLog.append(BandSyncService.this, "notify",
                                "手环端划掉通知 · 手机同步取消 ﾷ " + app + (category != null && !category.isEmpty() ? " ﾷ " + category : ""));
                    } catch (Throwable ignored) { }
                    // If the band dismissed an alarm, also try to silence the phone alarm
                    if (isAlarm) {
                        try {
                            android.media.AudioManager am = (android.media.AudioManager)
                                    getSystemService(android.content.Context.AUDIO_SERVICE);
                            if (am != null) {
                                int oldVolume = am.getStreamVolume(android.media.AudioManager.STREAM_ALARM);
                                if (oldVolume > 0) {
                                    am.setStreamVolume(android.media.AudioManager.STREAM_ALARM, 0, 0);
                                    // Restore after 2 seconds
                                    hintHandler.postDelayed(() -> {
                                        try { am.setStreamVolume(android.media.AudioManager.STREAM_ALARM, oldVolume, 0); }
                                        catch (Throwable ignored) { }
                                    }, 2000L);
                                }
                            }
                        } catch (Throwable ignored) { }
                    }
                }

                @Override public void onCalibration(String state, int a, int b) {
                    String text = switch (state) {
                        case "measuring" -> "压力校准中：请静坐 " + a + " 秒（已采 " + b + " 拍）";
                        case "done" -> "压力校准完成：基准分 " + a + "，手环已开启自动压力测量";
                        case "fail" -> "压力校准失败：请佩戴好手环、静坐后重试";
                        default -> state;
                    };
                    if (hintHandler != null) hintHandler.post(() -> {
                        BridgePrefs.setStatus(BandSyncService.this, text);
                        notifyStatus(text);
                    });
                }
            });
            // SpO2 mode + learned sleep window must be known before the worker's DeviceInit runs
            // (mode 2 sends 0x24 there; mode 1 is scheduled around the sleep window).
            session.setSpo2Mode(BridgePrefs.spo2Mode(this));
            long[] spo2Win = spo2Window(this);
            session.setSpo2Window(spo2Win[0], spo2Win[1]);
            session.start();
            notifyStatus("正在搜索手环");
        } catch (Throwable failure) {
            Log.e(TAG, "session start failed", failure);
            BridgePrefs.setStatus(this, "启动失败：" + failure.getClass().getSimpleName());
            stopSelf();
        }
        return START_STICKY;
    }

    @Override public void onDestroy() {
        SyncLog.append(this, "service", "前台服务已停止");
        running = false;
        PhoneMediaBridge.setListener(null);
        BatteryBridge.unregister(this);
        AlarmBridge.unregister(this);
        FindPhoneBridge.stop(this);
        cancelWatchdog();
        if (hintHandler != null) hintHandler.removeCallbacksAndMessages(null);
        if (weatherObserver != null) {
            try { getContentResolver().unregisterContentObserver(weatherObserver); }
            catch (Throwable ignored) { }
            weatherObserver = null;
        }
        if (session != null) {
            try { session.stop(); } catch (Throwable ignored) { }
            session = null;
        }
        instance = null;
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager manager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager == null) return;
        NotificationChannel channel = new NotificationChannel(CHANNEL, "O2O 桥接状态", NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("华为穿戴与 OPPO 健康的数据同步状态");
        channel.enableVibration(false);
        channel.setSound(null, null);
        manager.createNotificationChannel(channel);
    }

    private void notifyStatus(String text) {
        try { startForeground(NOTIFICATION_ID, notification(text)); } catch (Throwable ignored) { }
    }

    private Notification notification(String text) {
        Intent open = new Intent(this, MainActivity.class);
        int flags = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                ? PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
                : PendingIntent.FLAG_UPDATE_CURRENT;
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, flags);
        Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL)
                : new Notification.Builder(this);
        builder.setSmallIcon(R.drawable.ic_stat_bridge)
                .setContentTitle("O2O · 华为穿戴 → OPPO 健康")
                .setContentText(text)
                .setContentIntent(pi)
                .setOngoing(true)
                .setOnlyAlertOnce(true);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            builder.setColor(getColor(R.color.accent));
            builder.setSmallIcon(R.drawable.ic_stat_bridge);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            builder.setColorized(false);
        }
        return builder.build();
    }
}
