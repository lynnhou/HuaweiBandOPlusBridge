package io.github.huaweiband2oplus.bridge;

import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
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

    private View headerView;
    private View contentRoot;
    private TextView statusChip;
    private TextView statusHeadline;
    private TextView deviceName;
    private TextView deviceBadge;
    private TextView bridgeId;
    private TextView metricSamples;
    private TextView metricNights;
    private TextView metricPending;
    private TextView metricLast;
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
        findViewById(R.id.btn_battery).setOnClickListener(v -> {
            Intent intent = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
            intent.setData(Uri.parse("package:" + getPackageName()));
            try { startActivity(intent); }
            catch (Throwable ignored) { Toast.makeText(this, "请手动将 O2O 加入电池优化白名单", Toast.LENGTH_LONG).show(); }
        });
        findViewById(R.id.btn_root).setOnClickListener(v -> showRootDialog());
        findViewById(R.id.btn_notify).setOnClickListener(v -> {
            try { startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)); }
            catch (Throwable ignored) { Toast.makeText(this, "请在系统设置中开启 O2O 的「通知使用权」", Toast.LENGTH_LONG).show(); }
        });
    }

    // ---------------------------------------------------------------------
    // Optional Root enhancements. Every action is best-effort and runs off the
    // main thread; a missing / denied su never affects normal non-root bridging.
    // ---------------------------------------------------------------------

    private interface RootAction {
        void run(RootEnhancer.Callback callback);
    }

    private void showRootDialog() {
        CharSequence[] items = {
                getString(R.string.root_action_setup),
                getString(R.string.root_action_freeze),
                getString(R.string.root_action_uninstall),
                getString(R.string.root_action_restore),
                getString(R.string.root_action_restart),
                getString(R.string.root_action_calibrate)
        };
        new AlertDialog.Builder(this)
                .setTitle(R.string.root_dialog_title)
                .setMessage(R.string.root_dialog_msg)
                .setItems(items, (dialog, which) -> {
                    switch (which) {
                        case 0 -> runRootAction(cb -> RootEnhancer.setupAsync(this, cb));
                        case 1 -> runRootAction(cb -> RootEnhancer.freezeHuaweiAsync(cb));
                        case 2 -> confirmUninstallHuawei();
                        case 3 -> runRootAction(cb -> RootEnhancer.restoreHuaweiAsync(cb));
                        case 4 -> runRootAction(cb -> RootEnhancer.restartHealthAsync(this, cb));
                        case 5 -> runCalibration();
                        default -> { }
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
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
        String city = OpenMeteoWeather.city(this);
        if (forecastReady && city != null && !city.isEmpty()) forecastDesc += " · " + city;
        rows.add(new DiagRow(forecastReady ? STATE_OK : STATE_WARN, R.drawable.ic_cloud,
                getString(R.string.diag_forecast), forecastDesc,
                chipText(forecastReady ? STATE_OK : STATE_WARN)));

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
