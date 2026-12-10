package io.github.huaweiband2oplus.bridge;

import android.Manifest;
import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;

import java.util.ArrayList;
import java.util.List;

import io.github.bandbridge.core.BandSession;
import io.github.huaweiband2oplus.bridge.oppo.data.BandCatalog;
import io.github.huaweiband2oplus.bridge.oppo.data.ModuleReceiptStore;

/** Permission gate, service control, visual status dashboard and environment diagnostics. */
public class MainActivity extends AppCompatActivity {
    private static final int PERMISSION_REQUEST = 1001;
    private static final String HUAWEI_HEALTH = "com.huawei.health";
    private static final String OPPO_HEALTH = "com.heytap.health";

    private static final int STATE_OK = 0;
    private static final int STATE_WARN = 1;
    private static final int STATE_OFF = 2;

    private static final int TAB_HOME = 0;
    private static final int TAB_CONNECT = 1;
    private static final int TAB_DATA = 2;
    private static final int TAB_ABOUT = 3;

    private View headerView;
    private View contentRoot;
    private ScrollView rootScroll;
    private TextView headerTitle;
    private TextView headerSubtitle;
    private View sectionStatus;
    private View sectionControls;
    private View sectionAlarm;
    private View sectionLinked;
    private View sectionDiag;
    private View sectionGuide;
    private View sectionAbout;
    private View tabHome;
    private View tabConnect;
    private View tabData;
    private View tabAbout;
    private int currentTab = TAB_HOME;

    private TextView statusChip;
    private TextView statusHeadline;
    private TextView deviceName;
    private TextView deviceBadge;
    private TextView bridgeId;
    private TextView metricSamples;
    private TextView metricNights;
    private TextView metricPending;
    private TextView metricLast;
    private TextView alarmStatus;
    private TextView switchSleep;
    private TextView switchNotifyBuffer;
    private TextView btnDnd;
    private TextView startButton;
    private LinearLayout diagContainer;
    /** Null until the (off-main-thread) su probe finishes. Never block the UI on Root. */
    private Boolean rootAvailable;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        bindViews();
        setupImmersive();
        setupButtons();
        refresh();
        RootEnhancer.probeAsync((root, lines) -> runOnUiThread(() -> {
            rootAvailable = root;
            refresh();
        }));
    }

    @Override protected void onResume() {
        super.onResume();
        refresh();
        // An in-place update kills the process; restore the bridge without making the user
        // tap "connect" again. Only when the user had explicitly enabled it before.
        if (BridgePrefs.isEnabled(this) && !BandSyncService.isRunning()
                && missingRequiredPermissions().isEmpty()) {
            startBandService();
        }
    }

    private void bindViews() {
        headerView = findViewById(R.id.header_view);
        contentRoot = findViewById(R.id.content_root);
        rootScroll = findViewById(R.id.root_scroll);
        headerTitle = findViewById(R.id.header_title);
        headerSubtitle = findViewById(R.id.header_subtitle);
        sectionStatus = findViewById(R.id.section_status);
        sectionControls = findViewById(R.id.section_controls);
        sectionAlarm = findViewById(R.id.section_alarm);
        sectionLinked = findViewById(R.id.section_linked);
        sectionDiag = findViewById(R.id.section_diag);
        sectionGuide = findViewById(R.id.section_guide);
        sectionAbout = findViewById(R.id.section_about);
        tabHome = findViewById(R.id.tab_home);
        tabConnect = findViewById(R.id.tab_connect);
        tabData = findViewById(R.id.tab_data);
        tabAbout = findViewById(R.id.tab_about);
        alarmStatus = findViewById(R.id.alarm_status);
        switchSleep = findViewById(R.id.switch_sleep);
        switchNotifyBuffer = findViewById(R.id.switch_notify_buffer);
        btnDnd = findViewById(R.id.btn_dnd);
        statusChip = findViewById(R.id.status_chip);
        statusHeadline = findViewById(R.id.status_headline);
        deviceName = findViewById(R.id.device_name);
        deviceBadge = findViewById(R.id.device_badge);
        bridgeId = findViewById(R.id.bridge_id);
        metricSamples = findViewById(R.id.metric_samples);
        metricNights = findViewById(R.id.metric_nights);
        metricPending = findViewById(R.id.metric_pending);
        metricLast = findViewById(R.id.metric_last);
        startButton = findViewById(R.id.btn_start);
        diagContainer = findViewById(R.id.diag_container);
    }

    /**
     * Edge-to-edge with a transparent status bar. The top inset (status bar + display
     * cutout) is added to the blue header so the centred camera never covers the
     * title; the bottom inset is added to the scrolling content.
     */
    private void setupImmersive() {
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        WindowInsetsControllerCompat controller =
                WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        if (controller != null) {
            controller.setAppearanceLightStatusBars(false);   // white icons on blue header
            controller.setAppearanceLightNavigationBars(true); // dark icons on light content
        }
        final int headerPadTop = dp(20);
        final int headerPadBottom = dp(24);
        final int contentPadBottom = dp(32);
        ViewCompat.setOnApplyWindowInsetsListener(headerView, (v, insets) -> {
            Insets bars = insets.getInsets(
                    WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            v.setPadding(v.getPaddingLeft(), bars.top + headerPadTop,
                    v.getPaddingRight(), headerPadBottom);
            return insets;
        });
        ViewCompat.setOnApplyWindowInsetsListener(contentRoot, (v, insets) -> {
            Insets bars = insets.getInsets(
                    WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            v.setPadding(v.getPaddingLeft(), v.getPaddingTop(), v.getPaddingRight(),
                    bars.bottom + contentPadBottom);
            return insets;
        });
        ViewCompat.requestApplyInsets(contentRoot);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private void setupButtons() {
        startButton.setOnClickListener(v -> {
            if (BandSyncService.isRunning()) {
                stopService(new Intent(this, BandSyncService.class));
                BridgePrefs.setEnabled(this, false);   // a deliberate stop must survive reboot
                BridgePrefs.setStatus(this, "已停止");
                refresh();
            } else if (checkPermissions()) {
                startBandService();
            }
        });
        findViewById(R.id.btn_battery).setOnClickListener(v -> openBatteryWhitelist());
        findViewById(R.id.btn_root).setOnClickListener(v -> showRootDialog());
        findViewById(R.id.btn_notify).setOnClickListener(v -> openNotificationAccess());
        findViewById(R.id.btn_find_test).setOnClickListener(v -> {
            FindPhoneBridge.start(this);
            Toast.makeText(this, "已触发手机响铃，点通知里的「停止」可关闭", Toast.LENGTH_LONG).show();
        });
        findViewById(R.id.btn_linked).setOnClickListener(v -> showLinkedDialog());
        findViewById(R.id.btn_alarm_read).setOnClickListener(v -> readAlarms(true));
        findViewById(R.id.btn_alarm_write).setOnClickListener(v -> editAlarms());
        switchSleep.setOnClickListener(v -> {
            BridgePrefs.setSleepAutomation(this, !BridgePrefs.sleepAutomation(this));
            refresh();
        });
        switchNotifyBuffer.setOnClickListener(v -> {
            BridgePrefs.setNotifyBuffer(this, !BridgePrefs.notifyBuffer(this));
            refresh();
        });
        btnDnd.setOnClickListener(v -> openDndAccess());
        findViewById(R.id.about_repo).setOnClickListener(v -> openRepository());

        tabHome.setOnClickListener(v -> selectTab(TAB_HOME));
        tabConnect.setOnClickListener(v -> selectTab(TAB_CONNECT));
        tabData.setOnClickListener(v -> selectTab(TAB_DATA));
        tabAbout.setOnClickListener(v -> selectTab(TAB_ABOUT));
        selectTab(TAB_HOME);
    }

    private void openBatteryWhitelist() {
        Intent intent = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
        intent.setData(Uri.parse("package:" + getPackageName()));
        try { startActivity(intent); }
        catch (Throwable ignored) {
            Toast.makeText(this, "请手动将 O2O 加入电池优化白名单", Toast.LENGTH_LONG).show();
        }
    }

    private void openNotificationAccess() {
        try { startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)); }
        catch (Throwable ignored) {
            Toast.makeText(this, "请在系统设置中开启 O2O 的「通知使用权」", Toast.LENGTH_LONG).show();
        }
    }

    private void openDndAccess() {
        try { startActivity(new Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)); }
        catch (Throwable ignored) {
            Toast.makeText(this, "请在系统设置中允许 O2O 修改免打扰", Toast.LENGTH_LONG).show();
        }
    }

    private void openRepository() {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW,
                    Uri.parse("https://github.com/lynnhou/HuaweiBandOPlusBridge")));
        } catch (Throwable ignored) {
            Toast.makeText(this, R.string.about_repo, Toast.LENGTH_LONG).show();
        }
    }

    /** Liquid-glass section switch: each tab owns one functional group and a dynamic header. */
    private void selectTab(int tab) {
        currentTab = tab;
        sectionStatus.setVisibility(tab == TAB_HOME ? View.VISIBLE : View.GONE);
        sectionGuide.setVisibility(tab == TAB_HOME ? View.VISIBLE : View.GONE);
        sectionControls.setVisibility(tab == TAB_CONNECT ? View.VISIBLE : View.GONE);
        sectionAlarm.setVisibility(tab == TAB_CONNECT ? View.VISIBLE : View.GONE);
        sectionLinked.setVisibility(tab == TAB_CONNECT ? View.VISIBLE : View.GONE);
        sectionDiag.setVisibility(tab == TAB_DATA ? View.VISIBLE : View.GONE);
        sectionAbout.setVisibility(tab == TAB_ABOUT ? View.VISIBLE : View.GONE);

        headerTitle.setText(switch (tab) {
            case TAB_CONNECT -> R.string.header_connect;
            case TAB_DATA -> R.string.header_data;
            case TAB_ABOUT -> R.string.header_about;
            default -> R.string.header_home;
        });
        headerSubtitle.setText(switch (tab) {
            case TAB_CONNECT -> R.string.header_connect_sub;
            case TAB_DATA -> R.string.header_data_sub;
            case TAB_ABOUT -> R.string.header_about_sub;
            default -> R.string.header_home_sub;
        });
        applyTab(tabHome, tab == TAB_HOME);
        applyTab(tabConnect, tab == TAB_CONNECT);
        applyTab(tabData, tab == TAB_DATA);
        applyTab(tabAbout, tab == TAB_ABOUT);
        if (rootScroll != null) rootScroll.scrollTo(0, 0);
    }

    private void applyTab(View tab, boolean selected) {
        tab.setBackgroundResource(selected ? R.drawable.nav_pill : 0);
        if (tab instanceof ViewGroup && ((ViewGroup) tab).getChildCount() > 0) {
            View child = ((ViewGroup) tab).getChildAt(0);
            if (child instanceof TextView) {
                ((TextView) child).setTextColor(getResources().getColor(selected
                        ? R.color.text_primary : R.color.text_secondary));
            }
        }
    }

    // ---------------------------------------------------------------------
    // Optional Root enhancements. Every action is best-effort and runs off the
    // main thread; a missing / denied su never affects normal non-root bridging.
    // ---------------------------------------------------------------------

    private interface RootAction {
        void run(RootEnhancer.Callback callback);
    }

    /** Root entry is now a two-level menu: each group explains what it actually does. */
    private void showRootDialog() {
        CharSequence[] groups = {
                getString(R.string.root_group_permissions),
                getString(R.string.root_group_huawei),
                getString(R.string.root_group_oppo),
                getString(R.string.root_group_stress),
                getString(R.string.root_group_alarm)
        };
        new AlertDialog.Builder(this)
                .setTitle(R.string.root_dialog_title)
                .setMessage(R.string.root_dialog_msg)
                .setItems(groups, (dialog, which) -> showRootSubmenu(which))
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void showRootSubmenu(int group) {
        CharSequence[] items = new CharSequence[0];
        switch (group) {
            case 0 -> items = new CharSequence[]{
                    getString(R.string.root_action_setup),
                    getString(R.string.root_group_battery),
                    getString(R.string.btn_notify)};
            case 1 -> items = new CharSequence[]{
                    getString(R.string.root_action_freeze),
                    getString(R.string.root_action_uninstall),
                    getString(R.string.root_action_restore)};
            case 2 -> items = new CharSequence[]{
                    getString(R.string.root_action_restart)};
            case 3 -> items = new CharSequence[]{
                    getString(R.string.root_action_calibrate),
                    getString(R.string.root_action_stress_on),
                    getString(R.string.root_action_stress_off)};
            case 4 -> items = new CharSequence[]{
                    getString(R.string.root_action_sync_alarm),
                    getString(R.string.root_action_read_alarm),
                    getString(R.string.root_action_write_alarm)};
            default -> { return; }
        }
        final int selected = group;
        new AlertDialog.Builder(this)
                .setTitle(switch (group) {
                    case 0 -> R.string.root_group_permissions;
                    case 1 -> R.string.root_group_huawei;
                    case 2 -> R.string.root_group_oppo;
                    case 3 -> R.string.root_group_stress;
                    default -> R.string.root_group_alarm;
                })
                .setItems(items, (dialog, which) -> {
                    switch (selected) {
                        case 0 -> {
                            if (which == 0) runRootAction(cb -> RootEnhancer.setupAsync(this, cb));
                            else if (which == 1) openBatteryWhitelist();
                            else openNotificationAccess();
                        }
                        case 1 -> {
                            if (which == 0) runRootAction(cb -> RootEnhancer.freezeHuaweiAsync(cb));
                            else if (which == 1) confirmUninstallHuawei();
                            else runRootAction(cb -> RootEnhancer.restoreHuaweiAsync(cb));
                        }
                        case 2 -> runRootAction(cb -> RootEnhancer.restartHealthAsync(this, cb));
                        case 3 -> {
                            if (which == 0) runCalibration();
                            else setStressEnabled(which == 1);
                        }
                        case 4 -> {
                            if (which == 0) {
                                AlarmBridge.syncNow(this);
                                Toast.makeText(this, R.string.root_action_sync_alarm, Toast.LENGTH_SHORT).show();
                            } else if (which == 1) readAlarms(true);
                            else editAlarms();
                        }
                        default -> { }
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    /** Send the real Huawei 0x20/0x09 switch, not just a preference flag. */
    private void setStressEnabled(boolean enabled) {
        new Thread(() -> {
            BandSession s = BandSyncService.session();
            boolean ok = s != null && s.setStressEnabled(enabled);
            if (ok) BridgePrefs.setStressSwitch(this, enabled);
            int message = ok ? (enabled ? R.string.root_stress_on_done : R.string.root_stress_off_done)
                    : (enabled ? R.string.root_stress_no_calib : R.string.calibration_unavailable);
            runOnUiThread(() -> Toast.makeText(this, message, Toast.LENGTH_LONG).show());
        }, "o2o-stress-switch").start();
    }

    private void readAlarms(boolean showToast) {
        new Thread(() -> {
            AlarmBridge.Result result = AlarmBridge.read(this);
            runOnUiThread(() -> {
                if (showToast) Toast.makeText(this, result.message, Toast.LENGTH_LONG).show();
                refresh();
            });
        }, "o2o-alarm-read").start();
    }

    private void writeAlarms(String json) {
        new Thread(() -> {
            AlarmBridge.Result result = AlarmBridge.write(this, json);
            runOnUiThread(() -> {
                Toast.makeText(this, result.message, Toast.LENGTH_LONG).show();
                refresh();
            });
        }, "o2o-alarm-write").start();
    }

    private void editAlarms() {
        String json = BridgePrefs.alarms(this);
        if (json.isEmpty() || !json.trim().startsWith("{")) json = AlarmBridge.defaults();
        EditText input = new EditText(this);
        input.setText(json);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        input.setMinLines(12);
        new AlertDialog.Builder(this)
                .setTitle(R.string.alarm_editor_title)
                .setMessage(R.string.alarm_editor_hint)
                .setView(input)
                .setPositiveButton(R.string.alarm_write,
                        (d, w) -> writeAlarms(input.getText().toString()))
                .setNeutralButton(R.string.alarm_read, (d, w) -> readAlarms(true))
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void showLinkedDialog() {
        CharSequence[] items = {
                getString(BridgePrefs.sleepAutomation(this)
                        ? R.string.sleep_automation_on : R.string.sleep_automation_off),
                getString(BridgePrefs.notifyBuffer(this)
                        ? R.string.notify_buffer_on : R.string.notify_buffer_off),
                getString(dndAccessGranted() ? R.string.dnd_access_on : R.string.dnd_access_off)
        };
        new AlertDialog.Builder(this)
                .setTitle(R.string.btn_linked)
                .setItems(items, (dialog, which) -> {
                    if (which == 0) BridgePrefs.setSleepAutomation(this, !BridgePrefs.sleepAutomation(this));
                    else if (which == 1) BridgePrefs.setNotifyBuffer(this, !BridgePrefs.notifyBuffer(this));
                    else openDndAccess();
                    refresh();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private boolean dndAccessGranted() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        return nm != null && nm.isNotificationPolicyAccessGranted();
    }

    /** 60 s on-band stress calibration. Progress is published to the status bar by the service. */
    private void runCalibration() {
        boolean started = BandSyncService.calibrateStress();
        Toast.makeText(this, started
                ? R.string.calibration_started : R.string.calibration_unavailable,
                Toast.LENGTH_LONG).show();
    }

    private void confirmUninstallHuawei() {
        new AlertDialog.Builder(this)
                .setTitle(R.string.root_confirm_uninstall)
                .setMessage(R.string.root_confirm_uninstall_msg)
                .setPositiveButton(android.R.string.ok,
                        (d, w) -> runRootAction(cb -> RootEnhancer.uninstallHuaweiAsync(cb)))
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    /** Progress dialog, then the command output, always delivered on the UI thread. */
    private void runRootAction(RootAction action) {
        AlertDialog progress = new AlertDialog.Builder(this)
                .setTitle(R.string.root_result_title)
                .setMessage(R.string.root_working)
                .setCancelable(false)
                .show();
        action.run((root, lines) -> runOnUiThread(() -> {
            if (isFinishing() || isDestroyed()) return;
            try { progress.dismiss(); } catch (Throwable ignored) { }
            rootAvailable = root;
            new AlertDialog.Builder(this)
                    .setTitle(R.string.root_result_title)
                    .setMessage(String.join("\n", lines))
                    .setPositiveButton(android.R.string.ok, null)
                    .show();
            refresh();
        }));
    }

    /**
     * Only the Bluetooth runtime permissions are a hard gate. Location is NOT required on
     * Android 12+ ({@code BLUETOOTH_SCAN} declares neverForLocation), and POST_NOTIFICATIONS
     * only affects the status notification's visibility - neither should block connecting.
     * ColourOS keeps "Nearby devices" and "Location" as separate toggles; the old gate asked
     * for all four at once and printed a misleading "needs Bluetooth and location" toast even
     * when the user had already granted everything relevant.
     */
    private static String[] requiredPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return new String[]{Manifest.permission.BLUETOOTH_CONNECT,
                    Manifest.permission.BLUETOOTH_SCAN};
        }
        return new String[]{Manifest.permission.ACCESS_FINE_LOCATION};
    }

    private List<String> missingRequiredPermissions() {
        List<String> missing = new ArrayList<>();
        for (String permission : requiredPermissions()) {
            if (ActivityCompat.checkSelfPermission(this, permission)
                    != PackageManager.PERMISSION_GRANTED) missing.add(permission);
        }
        return missing;
    }

    private boolean checkPermissions() {
        List<String> missing = missingRequiredPermissions();
        if (missing.isEmpty()) return true;
        ActivityCompat.requestPermissions(this, missing.toArray(new String[0]), PERMISSION_REQUEST);
        return false;
    }

    @Override public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions,
            @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != PERMISSION_REQUEST) return;
        // Trust the live permission state, not grantResults: ColorOS may return an empty array
        // or a stale denial even when the toggle in Settings is already on.
        List<String> missing = missingRequiredPermissions();
        if (missing.isEmpty()) { startBandService(); return; }
        new AlertDialog.Builder(this)
                .setTitle(R.string.perm_title)
                .setMessage(getString(R.string.perm_message, permissionLabel(missing)))
                .setPositiveButton(R.string.perm_retry, (d, w) -> startBandService())
                .setNeutralButton(R.string.perm_settings, (d, w) -> openAppSettings())
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private String permissionLabel(List<String> missing) {
        List<String> labels = new ArrayList<>();
        for (String p : missing) {
            if (Manifest.permission.BLUETOOTH_CONNECT.equals(p)
                    || Manifest.permission.BLUETOOTH_SCAN.equals(p)) {
                if (!labels.contains("附近的设备")) labels.add("附近的设备");
            } else if (Manifest.permission.ACCESS_FINE_LOCATION.equals(p)) {
                labels.add("位置信息");
            } else {
                labels.add(p);
            }
        }
        return String.join("、", labels);
    }

    private void openAppSettings() {
        try {
            Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            intent.setData(Uri.parse("package:" + getPackageName()));
            startActivity(intent);
        } catch (Throwable ignored) {
            Toast.makeText(this, "请在系统设置中开启 O2O 的「附近的设备」权限", Toast.LENGTH_LONG).show();
        }
    }

    private void startBandService() {
        BridgePrefs.setEnabled(this, true);   // persisted so update / reboot can restore it
        try {
            Intent intent = new Intent(this, BandSyncService.class);
            intent.setAction(BandSyncService.ACTION_START);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent);
            else startService(intent);
            BridgePrefs.setStatus(this, "正在启动");
        } catch (Throwable failure) {
            BridgePrefs.setStatus(this, "启动失败：" + failure.getClass().getSimpleName());
            Toast.makeText(this, "服务启动被系统拒绝，请重新打开 O2O 后重试", Toast.LENGTH_LONG).show();
        }
        refresh();
    }

    // ---------------------------------------------------------------------
    // Visual dashboard
    // ---------------------------------------------------------------------

    private void refresh() {
        boolean running = BandSyncService.isRunning();
        String error = BridgePrefs.error(this);

        // Exactly ONE status pill. "已停止" + "正常" side by side was contradictory.
        if (!running) {
            statusChip.setText(R.string.status_stopped);
            applyChip(statusChip, STATE_OFF);
        } else if (!error.isEmpty()) {
            statusChip.setText(R.string.status_attention);
            applyChip(statusChip, STATE_WARN);
        } else {
            statusChip.setText(R.string.status_running);
            applyChip(statusChip, STATE_OK);
        }

        String headline = BridgePrefs.headline(this);
        statusHeadline.setText(headline.isEmpty() ? BridgePrefs.status(this) : headline);

        String device = BridgePrefs.device(this);
        deviceName.setText(device.isEmpty() ? getString(R.string.device_none) : device);
        deviceBadge.setText(getString(BandCatalog.watchForm(device)
                ? R.string.device_badge_watch : R.string.device_badge_band));
        applyChip(deviceBadge, STATE_OK);

        // Never show the raw OPPO binding id (an upstream Xiaomi-flavoured string).
        bridgeId.setText(BridgePrefs.publicBridgeId(this));

        metricSamples.setText(String.valueOf(BridgePrefs.samples(this)));
        metricNights.setText(String.valueOf(BridgePrefs.nights(this)));
        int pending = BridgePrefs.pending(this);
        metricPending.setText(pending < 0 ? "—" : String.valueOf(pending));
        long last = BridgePrefs.lastDataAt(this);
        metricLast.setText(last > 0
                ? String.valueOf((System.currentTimeMillis() - last) / 60_000L) : "—");

        startButton.setText(running ? R.string.btn_start_stop : R.string.btn_start);
        startButton.setBackgroundResource(running ? R.drawable.btn_danger : R.drawable.btn_primary);

        String nextAlarm = BridgePrefs.nextAlarm(this);
        String storedAlarms = BridgePrefs.alarms(this);
        if (!nextAlarm.isEmpty() && !"系统暂无闹钟".equals(nextAlarm)) {
            alarmStatus.setText(getString(R.string.diag_alarm_next, nextAlarm));
        } else if (storedAlarms.isEmpty()) {
            alarmStatus.setText(R.string.diag_alarm_none);
        } else {
            alarmStatus.setText(getString(R.string.section_alarm) + " · "
                    + getString(R.string.alarm_read_done));
        }
        switchSleep.setText(BridgePrefs.sleepAutomation(this)
                ? R.string.sleep_automation_on : R.string.sleep_automation_off);
        switchNotifyBuffer.setText(BridgePrefs.notifyBuffer(this)
                ? R.string.notify_buffer_on : R.string.notify_buffer_off);
        btnDnd.setText(dndAccessGranted() ? R.string.dnd_access_on : R.string.dnd_access_off);

        renderDiagnostics();
    }

    private void applyChip(TextView chip, int state) {
        int bg, fg;
        switch (state) {
            case STATE_OK -> { bg = R.drawable.chip_ok; fg = R.color.ok; }
            case STATE_WARN -> { bg = R.drawable.chip_warn; fg = R.color.warn; }
            default -> { bg = R.drawable.chip_off; fg = R.color.text_secondary; }
        }
        chip.setBackgroundResource(bg);
        chip.setTextColor(getResources().getColor(fg));
    }

    /** One settings-style diagnostic row. */
    private static final class DiagRow {
        final int state;
        final int icon;
        final String title;
        final String desc;
        final String chip;
        DiagRow(int state, int icon, String title, String desc, String chip) {
            this.state = state; this.icon = icon;
            this.title = title; this.desc = desc; this.chip = chip;
        }
    }

    private void renderDiagnostics() {
        diagContainer.removeAllViews();
        List<DiagRow> rows = buildDiagnosticRows();
        LayoutInflater inflater = LayoutInflater.from(this);
        for (int i = 0; i < rows.size(); i++) {
            DiagRow row = rows.get(i);
            View item = inflater.inflate(R.layout.diag_row, diagContainer, false);
            FrameLayout iconBg = item.findViewById(R.id.diag_icon_bg);
            ImageView icon = item.findViewById(R.id.diag_icon);
            TextView title = item.findViewById(R.id.diag_title);
            TextView desc = item.findViewById(R.id.diag_desc);
            TextView chip = item.findViewById(R.id.diag_chip);

            int bg, chipBg, chipFg;
            switch (row.state) {
                case STATE_OK -> {
                    bg = R.drawable.icon_bg_ok; chipBg = R.drawable.chip_ok; chipFg = R.color.ok;
                }
                case STATE_WARN -> {
                    bg = R.drawable.icon_bg_warn; chipBg = R.drawable.chip_warn; chipFg = R.color.warn;
                }
                default -> {
                    bg = R.drawable.icon_bg_off; chipBg = R.drawable.chip_off;
                    chipFg = R.color.text_secondary;
                }
            }
            iconBg.setBackgroundResource(bg);
            icon.setImageResource(row.icon);
            title.setText(row.title);
            desc.setText(row.desc);
            chip.setText(row.chip);
            chip.setBackgroundResource(chipBg);
            chip.setTextColor(getResources().getColor(chipFg));
            diagContainer.addView(item);

            if (i < rows.size() - 1) {
                View divider = new View(this);
                divider.setBackgroundColor(getResources().getColor(R.color.divider));
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1)));
                diagContainer.addView(divider, lp);
            }
        }
    }

    private List<DiagRow> buildDiagnosticRows() {
        List<DiagRow> rows = new ArrayList<>();

        // LSPosed module receipt
        int moduleState = STATE_OFF;
        String moduleDesc = getString(R.string.diag_lsposed_unknown);
        try {
            String boot = ModuleReceiptStore.currentBootId(this);
            long now = System.currentTimeMillis();
            boolean seen = false, ok = false;
            for (ModuleReceiptStore.Receipt r : ModuleReceiptStore.read(this)) {
                if (!OPPO_HEALTH.equals(r.packageName())) continue;
                seen = true;
                String state = ModuleReceiptStore.effectiveState(r, boot, null, now);
                if (ModuleReceiptStore.INITIALIZED.equals(state)
                        || ModuleReceiptStore.LOADED.equals(state)) ok = true;
            }
            if (ok) {
                moduleState = STATE_OK;
                moduleDesc = getString(R.string.diag_lsposed_ok);
            } else if (seen) {
                moduleState = STATE_WARN;
                moduleDesc = getString(R.string.diag_lsposed_pending);
            } else {
                moduleDesc = getString(R.string.diag_lsposed_off);
            }
        } catch (Throwable ignored) { /* unknown */ }
        rows.add(new DiagRow(moduleState, R.drawable.ic_shield,
                getString(R.string.diag_lsposed), moduleDesc, chipText(moduleState)));

        // OPPO Health
        boolean oppo = installed(OPPO_HEALTH);
        rows.add(new DiagRow(oppo ? STATE_OK : STATE_OFF, R.drawable.ic_health,
                getString(R.string.diag_oppo_health),
                getString(oppo ? R.string.diag_installed : R.string.diag_not_installed),
                chipText(oppo ? STATE_OK : STATE_OFF)));

        // Huawei Health (an installed one competes for BLE). Directly uninstalling it is
        // the only supported path: this bridge never uses system Bluetooth pairing.
        boolean huawei = installed(HUAWEI_HEALTH);
        rows.add(new DiagRow(huawei ? STATE_WARN : STATE_OK, R.drawable.ic_link,
                getString(R.string.diag_huawei_health),
                getString(huawei ? R.string.diag_huawei_hint : R.string.diag_huawei_absent),
                chipText(huawei ? STATE_WARN : STATE_OK)));

        // Bluetooth adapter state only. Bonded-device enumeration is deliberately NOT shown:
        // the system pairing list never contains a bridge-owned band, so that diagnostic
        // was meaningless (and led users to the wrong Settings page).
        int btState = STATE_OFF;
        String btDesc = getString(R.string.diag_bluetooth_na);
        try {
            android.bluetooth.BluetoothAdapter adapter =
                    android.bluetooth.BluetoothAdapter.getDefaultAdapter();
            if (adapter == null) {
                btDesc = getString(R.string.diag_bluetooth_na);
            } else if (!adapter.isEnabled()) {
                btDesc = getString(R.string.diag_bluetooth_off);
            } else {
                btState = STATE_OK;
                btDesc = getString(R.string.diag_bluetooth_on);
            }
        } catch (Throwable ignored) {
            btDesc = getString(R.string.diag_bluetooth_unknown);
        }
        rows.add(new DiagRow(btState, R.drawable.ic_bluetooth,
                getString(R.string.diag_bluetooth), btDesc, chipText(btState)));

        // Runtime permission state, so a wrong "needs permission" toast can be diagnosed.
        List<String> permMissing = missingRequiredPermissions();
        int permState = permMissing.isEmpty() ? STATE_OK : STATE_WARN;
        String permDesc = permMissing.isEmpty()
                ? getString(R.string.diag_perm_ok)
                : getString(R.string.diag_perm_missing, permissionLabel(permMissing));
        rows.add(new DiagRow(permState, R.drawable.ic_link,
                getString(R.string.diag_perm), permDesc, chipText(permState)));

        // Root is optional. The su probe is async, so show a neutral "detecting" row
        // until it answers - never block the UI thread on a shell command.
        int rootState = Boolean.TRUE.equals(rootAvailable) ? STATE_OK : STATE_OFF;
        String rootDesc = rootAvailable == null ? getString(R.string.diag_initial)
                : getString(rootState == STATE_OK ? R.string.diag_root_ok : R.string.diag_root_off);
        rows.add(new DiagRow(rootState, R.drawable.ic_shield,
                getString(R.string.diag_root), rootDesc, chipText(rootState)));

        // Multi-day forecast cache, fetched independently of OPPO Health's weather cloud.
        long forecastAt = OpenMeteoWeather.updatedAt(this);
        boolean forecastReady = forecastAt > 0;
        String forecastDesc = getString(forecastReady
                ? R.string.diag_forecast_ok : R.string.diag_forecast_pending);
        String forecastInfo = BridgePrefs.forecastInfo(this);
        if (!forecastInfo.isEmpty()) forecastDesc += " · "
                + getString(R.string.diag_forecast_detail, forecastInfo);
        rows.add(new DiagRow(forecastReady ? STATE_OK : STATE_WARN, R.drawable.ic_cloud,
                getString(R.string.diag_forecast), forecastDesc,
                chipText(forecastReady ? STATE_OK : STATE_WARN)));

        // Alarm mirroring: phone clock's next alarm and the band list we last wrote.
        String next = BridgePrefs.nextAlarm(this);
        boolean alarmReady = !BridgePrefs.alarms(this).isEmpty()
                && !next.isEmpty() && !"系统暂无闹钟".equals(next);
        rows.add(new DiagRow(alarmReady ? STATE_OK : STATE_OFF, R.drawable.ic_clock,
                getString(R.string.diag_alarm),
                alarmReady ? getString(R.string.diag_alarm_next, next)
                        : getString(R.string.diag_alarm_none),
                chipText(alarmReady ? STATE_OK : STATE_OFF)));

        // Find-phone and band battery are independent of notification access.
        rows.add(new DiagRow(STATE_OK, R.drawable.ic_bell,
                getString(R.string.diag_find_phone), getString(R.string.diag_find_phone_ok),
                chipText(STATE_OK)));
        int bandBattery = BridgePrefs.bandBattery(this);
        rows.add(new DiagRow(bandBattery >= 0 ? STATE_OK : STATE_OFF, R.drawable.ic_battery,
                getString(R.string.btn_battery),
                bandBattery >= 0 ? getString(R.string.diag_band_battery, bandBattery)
                        : getString(R.string.diag_band_battery_none),
                chipText(bandBattery >= 0 ? STATE_OK : STATE_OFF)));

        // DND access is optional; sleep linkage degrades gracefully without it.
        boolean dnd = dndAccessGranted();
        rows.add(new DiagRow(dnd ? STATE_OK : STATE_OFF, R.drawable.ic_moon,
                getString(R.string.dnd_access),
                getString(dnd ? R.string.dnd_access_on : R.string.dnd_access_off),
                chipText(dnd ? STATE_OK : STATE_OFF)));

        // Workout segments recognised from minute steps + heart rate and written to Health.
        int workouts = BridgePrefs.workouts(this);
        rows.add(new DiagRow(workouts > 0 ? STATE_OK : STATE_OFF, R.drawable.ic_pulse,
                getString(R.string.diag_workouts),
                workouts > 0 ? getString(R.string.diag_workouts_count, workouts)
                        : getString(R.string.diag_workouts_none),
                chipText(workouts > 0 ? STATE_OK : STATE_OFF)));

        // Pressure minutes downloaded from the band (rrisqi_data.bin) and written to Health.
        int stress = BridgePrefs.stress(this);
        rows.add(new DiagRow(stress > 0 ? STATE_OK : STATE_OFF, R.drawable.ic_pulse,
                getString(R.string.diag_stress),
                stress > 0 ? getString(R.string.diag_stress_count, stress)
                        : getString(R.string.diag_stress_none),
                chipText(stress > 0 ? STATE_OK : STATE_OFF)));

        // Phone media session -> band music page (needs notification access).
        boolean mediaAccess = notificationAccessEnabled();
        String media = BridgePrefs.media(this);
        int musicState;
        String musicDesc;
        if (!mediaAccess) {
            musicState = STATE_WARN;
            musicDesc = getString(R.string.diag_music_off);
        } else if (media.isEmpty()) {
            musicState = STATE_OFF;
            musicDesc = getString(R.string.diag_music_idle);
        } else if (media.contains("受限") || media.contains("不可用")) {
            musicState = STATE_WARN;
            musicDesc = media;
        } else {
            musicState = STATE_OK;
            musicDesc = media;
        }
        rows.add(new DiagRow(musicState, R.drawable.ic_bell,
                getString(R.string.diag_music), musicDesc, chipText(musicState)));

        // Persistent link: heartbeat freshness, uninterrupted duration, reconnect count.
        long nowMs = System.currentTimeMillis();
        long keepAt = BridgePrefs.keepaliveAt(this);
        long since = BridgePrefs.connectedSince(this);
        int reconnects = BridgePrefs.reconnects(this);
        boolean alive = keepAt > 0 && nowMs - keepAt < 90_000L;
        int keepState;
        String keepDesc;
        if (!BandSyncService.isRunning()) {
            keepState = STATE_OFF;
            keepDesc = getString(R.string.diag_keepalive_na);
        } else if (!alive) {
            keepState = STATE_WARN;
            keepDesc = getString(R.string.diag_keepalive_lost, reconnects);
        } else {
            keepState = STATE_OK;
            long minutes = since > 0 && since <= nowMs ? (nowMs - since) / 60_000L : 0;
            keepDesc = getString(R.string.diag_keepalive_ok, minutes, reconnects);
        }
        rows.add(new DiagRow(keepState, R.drawable.ic_link,
                getString(R.string.diag_keepalive), keepDesc, chipText(keepState)));

        // Notification access
        boolean notify = notificationAccessEnabled();
        rows.add(new DiagRow(notify ? STATE_OK : STATE_WARN, R.drawable.ic_bell,
                getString(R.string.diag_notify),
                getString(notify ? R.string.diag_notify_ok : R.string.diag_notify_off),
                chipText(notify ? STATE_OK : STATE_WARN)));

        // Data link stage / error
        String stage = BridgePrefs.stage(this);
        String err = BridgePrefs.error(this);
        int linkState = err.isEmpty() ? STATE_OK : STATE_WARN;
        String linkDesc = (stage.isEmpty() ? getString(R.string.link_prefix) :
                getString(R.string.link_prefix) + " · " + stage)
                + (err.isEmpty() ? "" : " / " + err);
        rows.add(new DiagRow(linkState, R.drawable.ic_pulse,
                getString(R.string.diag_link), linkDesc, chipText(linkState)));

        return rows;
    }

    private String chipText(int state) {
        return getString(switch (state) {
            case STATE_OK -> R.string.diag_ok;
            case STATE_WARN -> R.string.diag_warn;
            default -> R.string.diag_off;
        });
    }

    private boolean notificationAccessEnabled() {
        try {
            String flat = Settings.Secure.getString(getContentResolver(), "enabled_notification_listeners");
            return flat != null && flat.contains(getPackageName());
        } catch (Throwable ignored) {
            return false;
        }
    }

    private boolean installed(String pkg) {
        try {
            getPackageManager().getPackageInfo(pkg, 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

}
