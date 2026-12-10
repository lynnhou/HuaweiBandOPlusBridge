package io.github.huaweiband2oplus.bridge;

import android.Manifest;
import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.GestureDetector;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.SwitchCompat;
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

/**
 * Permission gate, service control, visual status dashboard, environment diagnostics and
 * the 1.2.0 interaction layer: directional page slides, horizontal swipe navigation,
 * Android predictive back, a collapsing pinned header and a scroll-reactive bottom bar.
 */
public class MainActivity extends AppCompatActivity {
    private static final int PERMISSION_REQUEST = 1001;
    private static final String HUAWEI_HEALTH = "com.huawei.health";
    private static final String OPPO_HEALTH = "com.heytap.health";

    private static final int STATE_OK = 0;
    private static final int STATE_WARN = 1;
    private static final int STATE_OFF = 2;

    private static final int PAGE_HOME = 0;
    private static final int PAGE_CONNECT = 1;
    private static final int PAGE_DATA = 2;
    private static final int PAGE_ABOUT = 3;
    private static final int PAGE_LOGS = 4;
    private static final int PAGE_ROOT = 5;

    private View headerView;
    private View headerTagline;
    private View navFrame;
    private View pages;
    private ScrollView rootScroll;
    private TextView headerTitle;
    private TextView headerSubtitle;

    private View sectionStatus;
    private View sectionGuide;
    private View sectionControls;
    private View sectionAlarm;
    private View sectionLinked;
    private View sectionHealth;
    private View sectionDiag;
    private View sectionAbout;
    private View sectionLogs;
    private View sectionRoot;

    private View tabHome;
    private View tabConnect;
    private View tabData;
    private View tabAbout;

    private int currentPage = PAGE_HOME;
    /** Main tab to return to when leaving a sub-page (logs / root). */
    private int lastMainPage = PAGE_HOME;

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
    private TextView rootStatus;
    private TextView startButton;
    private LinearLayout diagContainer;
    private LinearLayout logContainer;

    /** Null until the (off-main-thread) su probe finishes. Never block the UI on Root. */
    private Boolean rootAvailable;

    /** Row state refreshers, guarded by {@link #suppressRowEvents} during refresh(). */
    private final List<Runnable> rowRefreshers = new ArrayList<>();
    private boolean suppressRowEvents;

    private int headerTopPadding;
    private float collapseProgress = -1f;
    private boolean navHidden;

    private interface BoolGetter { boolean get(); }
    private interface BoolSetter { void set(boolean value); }
    private interface RowAction { void run(); }
    private interface RootAction { void run(RootEnhancer.Callback callback); }

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        bindViews();
        setupImmersive();
        buildRows();
        setupButtons();
        setupScrollEffects();
        setupGestures();
        setupPredictiveBack();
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
        headerTagline = findViewById(R.id.header_tagline);
        headerTitle = findViewById(R.id.header_title);
        headerSubtitle = findViewById(R.id.header_subtitle);
        navFrame = findViewById(R.id.nav_frame);
        pages = findViewById(R.id.pages);
        rootScroll = findViewById(R.id.root_scroll);

        sectionStatus = findViewById(R.id.section_status);
        sectionGuide = findViewById(R.id.section_guide);
        sectionControls = findViewById(R.id.section_controls);
        sectionAlarm = findViewById(R.id.section_alarm);
        sectionLinked = findViewById(R.id.section_linked);
        sectionHealth = findViewById(R.id.section_health);
        sectionDiag = findViewById(R.id.section_diag);
        sectionAbout = findViewById(R.id.section_about);
        sectionLogs = findViewById(R.id.section_logs);
        sectionRoot = findViewById(R.id.section_root);

        tabHome = findViewById(R.id.tab_home);
        tabConnect = findViewById(R.id.tab_connect);
        tabData = findViewById(R.id.tab_data);
        tabAbout = findViewById(R.id.tab_about);

        statusChip = findViewById(R.id.status_chip);
        statusHeadline = findViewById(R.id.status_headline);
        deviceName = findViewById(R.id.device_name);
        deviceBadge = findViewById(R.id.device_badge);
        bridgeId = findViewById(R.id.bridge_id);
        metricSamples = findViewById(R.id.metric_samples);
        metricNights = findViewById(R.id.metric_nights);
        metricPending = findViewById(R.id.metric_pending);
        metricLast = findViewById(R.id.metric_last);
        alarmStatus = findViewById(R.id.alarm_status);
        rootStatus = findViewById(R.id.root_status);
        startButton = findViewById(R.id.btn_start);
        diagContainer = findViewById(R.id.diag_container);
        logContainer = findViewById(R.id.log_container);
    }

    /**
     * Edge-to-edge with a transparent status bar. The top inset (status bar + display
     * cutout) is added to the pinned blue header so the centred camera never covers the
     * title; the bottom inset is added to the floating nav so it clears the gesture bar.
     */
    private void setupImmersive() {
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        WindowInsetsControllerCompat controller =
                WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        if (controller != null) {
            controller.setAppearanceLightStatusBars(false);   // white icons on blue header
            controller.setAppearanceLightNavigationBars(true); // dark icons on light content
        }
        headerTopPadding = dp(24);
        ViewCompat.setOnApplyWindowInsetsListener(headerView, (v, insets) -> {
            Insets bars = insets.getInsets(
                    WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            headerTopPadding = bars.top + dp(20);
            v.setPadding(headerSidePadding(), headerTopPadding,
                    headerSidePadding(), headerBottomPadding());
            return insets;
        });
        ViewCompat.setOnApplyWindowInsetsListener(navFrame, (v, insets) -> {
            Insets bars = insets.getInsets(WindowInsetsCompat.Type.systemBars());
            v.setPadding(v.getPaddingLeft(), v.getPaddingTop(), v.getPaddingRight(),
                    bars.bottom + dp(10));
            return insets;
        });
        ViewCompat.requestApplyInsets(headerView);
        ViewCompat.requestApplyInsets(navFrame);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private int headerSidePadding() {
        return dp(22) + Math.round(dp(12) * collapseProgress);
    }

    private int headerBottomPadding() {
        return Math.round(dp(24) - dp(14) * collapseProgress);
    }

    // ---------------------------------------------------------------------
    // ColorOS-style settings rows
    // ---------------------------------------------------------------------

    /** Adds one row: a real SwitchCompat, or a chevron row that performs an action. */
    private void addRow(LinearLayout host, int icon, String title, String desc,
                        boolean asSwitch, BoolGetter getter, BoolSetter setter, RowAction action) {
        View row = LayoutInflater.from(this).inflate(R.layout.settings_row, host, false);
        ((ImageView) row.findViewById(R.id.row_icon)).setImageResource(icon);
        ((TextView) row.findViewById(R.id.row_title)).setText(title);
        ((TextView) row.findViewById(R.id.row_desc)).setText(desc);
        SwitchCompat sw = row.findViewById(R.id.row_switch);
        View arrow = row.findViewById(R.id.row_arrow);

        if (asSwitch) {
            sw.setVisibility(View.VISIBLE);
            arrow.setVisibility(View.GONE);
            sw.setChecked(getter != null && getter.get());
            sw.setOnCheckedChangeListener((button, checked) -> {
                if (suppressRowEvents) return;
                if (setter != null) setter.set(checked);
                refresh();
            });
            row.setOnClickListener(v -> { if (!suppressRowEvents) sw.toggle(); });
            if (getter != null) rowRefreshers.add(() -> sw.setChecked(getter.get()));
        } else {
            sw.setVisibility(View.GONE);
            arrow.setVisibility(View.VISIBLE);
            row.setOnClickListener(v -> { if (action != null) action.run(); });
        }
        host.addView(row);
        addDivider(host);
    }

    private void addDivider(LinearLayout host) {
        View line = new View(this);
        line.setBackgroundColor(getResources().getColor(R.color.divider));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1)));
        lp.setMargins(dp(52), 0, 0, 0);
        host.addView(line, lp);
    }

    private boolean batteryWhitelisted() {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            return pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void buildRows() {
        rowRefreshers.clear();

        // --- connection control: every capability is a switch-style row ---
        LinearLayout connect = findViewById(R.id.rows_connect);
        addRow(connect, R.drawable.ic_battery,
                getString(R.string.row_battery), getString(R.string.row_battery_desc),
                true, this::batteryWhitelisted, v -> openBatteryWhitelist(), null);
        addRow(connect, R.drawable.ic_bell,
                getString(R.string.row_notify), getString(R.string.row_notify_desc),
                true, this::notificationAccessEnabled, v -> openNotificationAccess(), null);
        addRow(connect, R.drawable.ic_shield,
                getString(R.string.row_root_entry), getString(R.string.row_root_entry_desc),
                false, null, null, () -> selectPage(PAGE_ROOT, true));

        // --- alarm interconnection: realtime mirror, no editor ---
        LinearLayout alarm = findViewById(R.id.rows_alarm);
        addRow(alarm, R.drawable.ic_clock,
                getString(R.string.alarm_mirror), getString(R.string.alarm_mirror_desc),
                true, () -> BridgePrefs.alarmMirror(this), v -> {
                    BridgePrefs.setAlarmMirror(this, v);
                    if (v) AlarmBridge.syncNow(this);
                }, null);
        addRow(alarm, R.drawable.ic_link,
                getString(R.string.alarm_sync_now), getString(R.string.alarm_sync_now_desc),
                false, null, null, () -> {
                    AlarmBridge.syncNow(this);
                    Toast.makeText(this, R.string.alarm_sync_triggered, Toast.LENGTH_SHORT).show();
                });
        addRow(alarm, R.drawable.ic_info,
                getString(R.string.alarm_read_only), getString(R.string.alarm_read_only_desc),
                false, null, null, () -> readAlarms(true));

        // --- the three linked capabilities, now real ColorOS switches ---
        LinearLayout linked = findViewById(R.id.rows_linked);
        addRow(linked, R.drawable.ic_moon,
                getString(R.string.linked_sleep_title), getString(R.string.linked_sleep_desc),
                true, () -> BridgePrefs.sleepAutomation(this),
                v -> BridgePrefs.setSleepAutomation(this, v), null);
        addRow(linked, R.drawable.ic_bell,
                getString(R.string.linked_buffer_title), getString(R.string.linked_buffer_desc),
                true, () -> BridgePrefs.notifyBuffer(this),
                v -> BridgePrefs.setNotifyBuffer(this, v), null);
        addRow(linked, R.drawable.ic_shield,
                getString(R.string.linked_dnd_title), getString(R.string.linked_dnd_desc),
                true, this::dndAccessGranted, v -> openDndAccess(), null);

        // --- software-side health switches (mimics Huawei Health on every connect) ---
        LinearLayout health = findViewById(R.id.rows_health);
        addRow(health, R.drawable.ic_pulse,
                getString(R.string.health_stress), getString(R.string.health_stress_desc),
                true, () -> BridgePrefs.stressSwitch(this), v -> {
                    BridgePrefs.setStressSwitch(this, v);
                    applyHealth(0, v);
                }, null);
        addRow(health, R.drawable.ic_health,
                getString(R.string.health_sensors), getString(R.string.health_sensors_desc),
                true, () -> BridgePrefs.healthSensors(this), v -> {
                    BridgePrefs.setHealthSensors(this, v);
                    applyHealth(1, v);
                }, null);
        addRow(health, R.drawable.ic_device,
                getString(R.string.health_features), getString(R.string.health_features_desc),
                true, () -> BridgePrefs.healthFeatures(this), v -> {
                    BridgePrefs.setHealthFeatures(this, v);
                    applyHealth(2, v);
                }, null);

        buildRootRows();
    }

    private void buildRootRows() {
        LinearLayout host = findViewById(R.id.root_container);
        addRow(host, R.drawable.ic_shield,
                getString(R.string.root_act_setup), getString(R.string.root_act_setup_desc),
                false, null, null,
                () -> runRootAction(cb -> RootEnhancer.setupAsync(this, cb)));
        addRow(host, R.drawable.ic_link,
                getString(R.string.root_act_freeze), getString(R.string.root_act_freeze_desc),
                false, null, null,
                () -> runRootAction(cb -> RootEnhancer.freezeHuaweiAsync(cb)));
        addRow(host, R.drawable.ic_warn,
                getString(R.string.root_act_uninstall), getString(R.string.root_act_uninstall_desc),
                false, null, null, this::confirmUninstallHuawei);
        addRow(host, R.drawable.ic_check,
                getString(R.string.root_act_restore), getString(R.string.root_act_restore_desc),
                false, null, null,
                () -> runRootAction(cb -> RootEnhancer.restoreHuaweiAsync(cb)));
        addRow(host, R.drawable.ic_health,
                getString(R.string.root_act_restart), getString(R.string.root_act_restart_desc),
                false, null, null,
                () -> runRootAction(cb -> RootEnhancer.restartHealthAsync(this, cb)));
        addRow(host, R.drawable.ic_device_main,
                getString(R.string.root_act_cards), getString(R.string.root_act_cards_desc),
                false, null, null,
                () -> runRootAction(cb -> RootEnhancer.refreshDeviceCardsAsync(this, cb)));
        addRow(host, R.drawable.ic_pulse,
                getString(R.string.root_act_calibrate), getString(R.string.root_act_calibrate_desc),
                false, null, null, this::runCalibration);
        addRow(host, R.drawable.ic_clock,
                getString(R.string.root_act_alarm), getString(R.string.root_act_alarm_desc),
                false, null, null, () -> {
                    AlarmBridge.syncNow(this);
                    Toast.makeText(this, R.string.alarm_sync_triggered, Toast.LENGTH_SHORT).show();
                });
    }

    /** Off-thread so a BLE write can never stall the UI. */
    private void applyHealth(int which, boolean enabled) {
        final Context app = getApplicationContext();
        new Thread(() -> {
            boolean sent = BandSyncService.sendHealthSwitch(app, which, enabled);
            runOnUiThread(() -> {
                if (sent) return;
                int message = !BandSyncService.isConnected()
                        ? R.string.health_switch_pending
                        : (which == 0 ? R.string.root_stress_no_calib : R.string.health_switch_failed);
                Toast.makeText(this, message, Toast.LENGTH_LONG).show();
            });
        }, "o2o-health-switch").start();
    }

    // ---------------------------------------------------------------------
    // Navigation, animation, gestures and predictive back
    // ---------------------------------------------------------------------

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
        findViewById(R.id.about_repo).setOnClickListener(v -> openRepository());
        findViewById(R.id.section_metrics).setOnClickListener(v -> selectPage(PAGE_LOGS, true));
        findViewById(R.id.btn_logs).setOnClickListener(v -> selectPage(PAGE_LOGS, true));
        findViewById(R.id.btn_log_clear).setOnClickListener(v -> confirmClearLogs());

        tabHome.setOnClickListener(v -> selectPage(PAGE_HOME, true));
        tabConnect.setOnClickListener(v -> selectPage(PAGE_CONNECT, true));
        tabData.setOnClickListener(v -> selectPage(PAGE_DATA, true));
        tabAbout.setOnClickListener(v -> selectPage(PAGE_ABOUT, true));

        selectPage(PAGE_HOME, false);
    }

    /**
     * Directional page transition: going right slides the old page left and the new one
     * in from the right; going left does the mirror. Sub-pages keep track of their parent
     * tab so the predictive-back gesture can return there.
     */
    private void selectPage(int page, boolean animate) {
        if (page < PAGE_HOME || page > PAGE_ROOT) return;
        if ((page == PAGE_LOGS || page == PAGE_ROOT) && currentPage <= PAGE_ABOUT) {
            lastMainPage = currentPage;
        }
        if (!animate || page == currentPage) {
            applyPage(page);
            return;
        }
        int dir = page > currentPage ? 1 : -1;
        float offset = Math.max(dp(120), rootScroll.getWidth() * 0.28f);
        pages.animate().cancel();
        pages.animate()
                .translationX(-dir * offset)
                .alpha(0f)
                .setDuration(130)
                .withEndAction(() -> {
                    applyPage(page);
                    pages.setTranslationX(dir * offset);
                    pages.setAlpha(0f);
                    pages.animate().translationX(0f).alpha(1f).setDuration(210).start();
                })
                .start();
    }

    private void applyPage(int page) {
        currentPage = page;
        boolean home = page == PAGE_HOME;
        boolean connect = page == PAGE_CONNECT;
        sectionStatus.setVisibility(home ? View.VISIBLE : View.GONE);
        sectionGuide.setVisibility(home ? View.VISIBLE : View.GONE);
        sectionControls.setVisibility(connect ? View.VISIBLE : View.GONE);
        sectionAlarm.setVisibility(connect ? View.VISIBLE : View.GONE);
        sectionLinked.setVisibility(connect ? View.VISIBLE : View.GONE);
        sectionHealth.setVisibility(connect ? View.VISIBLE : View.GONE);
        sectionDiag.setVisibility(page == PAGE_DATA ? View.VISIBLE : View.GONE);
        sectionAbout.setVisibility(page == PAGE_ABOUT ? View.VISIBLE : View.GONE);
        sectionLogs.setVisibility(page == PAGE_LOGS ? View.VISIBLE : View.GONE);
        sectionRoot.setVisibility(page == PAGE_ROOT ? View.VISIBLE : View.GONE);

        headerTitle.setText(switch (page) {
            case PAGE_CONNECT -> R.string.header_connect;
            case PAGE_DATA -> R.string.header_data;
            case PAGE_ABOUT -> R.string.header_about;
            case PAGE_LOGS -> R.string.header_logs;
            case PAGE_ROOT -> R.string.header_root;
            default -> R.string.header_home;
        });
        headerSubtitle.setText(switch (page) {
            case PAGE_CONNECT -> R.string.header_connect_sub;
            case PAGE_DATA -> R.string.header_data_sub;
            case PAGE_ABOUT -> R.string.header_about_sub;
            case PAGE_LOGS -> R.string.header_logs_sub;
            case PAGE_ROOT -> R.string.header_root_sub;
            default -> R.string.header_home_sub;
        });
        applyTab(tabHome, page == PAGE_HOME);
        applyTab(tabConnect, page == PAGE_CONNECT);
        applyTab(tabData, page == PAGE_DATA);
        applyTab(tabAbout, page == PAGE_ABOUT);

        rootScroll.scrollTo(0, 0);
        collapseProgress = -1f;          // force a fresh collapse measurement
        applyHeaderCollapse(0);
        showNav();
        refresh();
        if (page == PAGE_LOGS) renderLogs();
        if (page == PAGE_ROOT) updateRootStatus();
    }

    private void applyTab(View tab, boolean selected) {
        tab.setBackgroundResource(selected ? R.drawable.nav_pill : 0);
        if (tab instanceof ViewGroup && ((ViewGroup) tab).getChildCount() > 0) {
            View child = ((ViewGroup) tab).getChildAt(0);
            if (child instanceof TextView) {
                ((TextView) child).setTextColor(getResources().getColor(selected
                        ? R.color.text_primary : R.color.text_secondary));
                ((TextView) child).setTypeface(null, selected
                        ? android.graphics.Typeface.BOLD : android.graphics.Typeface.NORMAL);
            }
        }
    }

    /** Collapsing pinned header + nav bar that hides on scroll-down. */
    private void setupScrollEffects() {
        rootScroll.setOnScrollChangeListener((View v, int sx, int sy, int oldX, int oldY) -> {
            applyHeaderCollapse(sy);
            int dy = sy - oldY;
            if (sy <= 4) showNav();
            else if (dy > 6) hideNav();
            else if (dy < -6) showNav();
        });
    }

    /**
     * Text shrinks from 34sp to 20sp, then holds. The blue block narrows by a fixed
     * 12dp on each side and loses 14dp of bottom padding over the same range, then holds.
     */
    private void applyHeaderCollapse(int scrollY) {
        float p = Math.min(1f, Math.max(0f, scrollY / (float) dp(130)));
        if (collapseProgress >= 0f && Math.abs(p - collapseProgress) < 0.004f) return;
        collapseProgress = p;
        headerTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 34f - 14f * p);
        headerSubtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f - 3f * p);
        headerTagline.setScaleX(1f - 0.14f * p);
        headerTagline.setScaleY(1f - 0.14f * p);
        headerTagline.setAlpha(1f - 0.35f * p);
        headerView.setPadding(headerSidePadding(), headerTopPadding,
                headerSidePadding(), headerBottomPadding());
    }

    private void hideNav() {
        if (navHidden) return;
        navHidden = true;
        navFrame.animate().cancel();
        navFrame.animate().translationY(navFrame.getHeight() + dp(24)).setDuration(180).start();
    }

    private void showNav() {
        if (!navHidden) return;
        navHidden = false;
        navFrame.animate().cancel();
        navFrame.animate().translationY(0f).setDuration(180).start();
    }

    /** Horizontal fling switches pages; purely vertical scrolling is left to ScrollView. */
    private void setupGestures() {
        final GestureDetector detector = new GestureDetector(this,
                new GestureDetector.SimpleOnGestureListener() {
                    @Override public boolean onDown(MotionEvent e) { return true; }

                    @Override public boolean onFling(MotionEvent e1, MotionEvent e2,
                                                    float velocityX, float velocityY) {
                        if (e1 == null || e2 == null) return false;
                        float dx = e2.getX() - e1.getX();
                        float dy = e2.getY() - e1.getY();
                        if (Math.abs(dx) < dp(80) || Math.abs(dx) < Math.abs(dy) * 1.3f) return false;
                        if (currentPage == PAGE_LOGS || currentPage == PAGE_ROOT) {
                            if (dx > 0) { selectPage(lastMainPage, true); return true; }
                            return false;
                        }
                        int target = dx < 0
                                ? (currentPage < PAGE_ABOUT ? currentPage + 1 : PAGE_HOME)
                                : (currentPage > PAGE_HOME ? currentPage - 1 : PAGE_ABOUT);
                        if (target == currentPage) return false;
                        selectPage(target, true);
                        return true;
                    }
                });
        // Returning false lets the ScrollView keep normal vertical scrolling.
        rootScroll.setOnTouchListener((v, event) -> {
            detector.onTouchEvent(event);
            return false;
        });
    }

    /** Android 13+ predictive back: sub-page -> parent tab, other tabs -> home, home -> exit. */
    private void setupPredictiveBack() {
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override public void handleOnBackPressed() {
                if (currentPage == PAGE_LOGS || currentPage == PAGE_ROOT) {
                    selectPage(lastMainPage, true);
                } else if (currentPage != PAGE_HOME) {
                    selectPage(PAGE_HOME, true);
                } else {
                    setEnabled(false);
                    getOnBackPressedDispatcher().onBackPressed();
                }
            }
        });
    }

    // ---------------------------------------------------------------------
    // Timeline log page
    // ---------------------------------------------------------------------

    private void renderLogs() {
        logContainer.removeAllViews();
        List<SyncLog.Entry> entries = SyncLog.read(this);
        if (entries.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText(R.string.logs_empty);
            empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            empty.setTextColor(getResources().getColor(R.color.text_secondary));
            empty.setPadding(0, dp(14), 0, dp(14));
            empty.setLineSpacing(dp(3), 1f);
            logContainer.addView(empty);
            return;
        }
        LayoutInflater inflater = LayoutInflater.from(this);
        for (SyncLog.Entry e : entries) {
            View row = inflater.inflate(R.layout.log_row, logContainer, false);
            ((TextView) row.findViewById(R.id.log_time)).setText(e.timeLabel());
            ((TextView) row.findViewById(R.id.log_kind)).setText(kindLabel(e.kind));
            ((TextView) row.findViewById(R.id.log_text)).setText(e.text);
            logContainer.addView(row);
        }
    }

    private String kindLabel(String kind) {
        if (kind == null) return getString(R.string.log_kind_app);
        return switch (kind) {
            case "app" -> getString(R.string.log_kind_app);
            case "service" -> getString(R.string.log_kind_service);
            case "state" -> getString(R.string.log_kind_state);
            case "sync" -> getString(R.string.log_kind_sync);
            case "weather" -> getString(R.string.log_kind_weather);
            case "alarm" -> getString(R.string.log_kind_alarm);
            case "health" -> getString(R.string.log_kind_health);
            case "hwauth" -> getString(R.string.log_kind_hwauth);
            case "hwinit" -> getString(R.string.log_kind_hwinit);
            case "hwhealth" -> getString(R.string.log_kind_hwhealth);
            case "hwalarm" -> getString(R.string.log_kind_hwalarm);
            case "hwweather" -> getString(R.string.log_kind_hwweather);
            case "hwtru" -> getString(R.string.log_kind_hwtru);
            default -> kind;
        };
    }

    private void confirmClearLogs() {
        new AlertDialog.Builder(this)
                .setTitle(R.string.logs_title)
                .setMessage(R.string.logs_hint)
                .setPositiveButton(R.string.logs_clear, (d, w) -> {
                    SyncLog.clear(this);
                    renderLogs();
                    Toast.makeText(this, R.string.logs_cleared, Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    // ---------------------------------------------------------------------
    // Root actions (every row runs a real command and shows its output)
    // ---------------------------------------------------------------------

    private void updateRootStatus() {
        if (rootStatus == null) return;
        rootStatus.setText(rootAvailable == null ? R.string.root_page_hint
                : (Boolean.TRUE.equals(rootAvailable)
                        ? R.string.root_status_on : R.string.root_status_off));
    }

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

    private void readAlarms(boolean showToast) {
        new Thread(() -> {
            AlarmBridge.Result result = AlarmBridge.read(this);
            runOnUiThread(() -> {
                if (showToast) Toast.makeText(this, result.message, Toast.LENGTH_LONG).show();
                refresh();
            });
        }, "o2o-alarm-read").start();
    }

    // ---------------------------------------------------------------------
    // Permissions and service control
    // ---------------------------------------------------------------------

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

    /**
     * Only the Bluetooth runtime permissions are a hard gate. Location is NOT required on
     * Android 12+ ({@code BLUETOOTH_SCAN} declares neverForLocation), and POST_NOTIFICATIONS
     * only affects the status notification's visibility - neither should block connecting.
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

    private boolean dndAccessGranted() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        return nm != null && nm.isNotificationPolicyAccessGranted();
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
            alarmStatus.setText(getString(R.string.diag_alarm_next, nextAlarm) + "\n"
                    + getString(R.string.alarm_section_hint));
        } else if (storedAlarms.isEmpty()) {
            alarmStatus.setText(getString(R.string.diag_alarm_none) + "\n"
                    + getString(R.string.alarm_section_hint));
        } else {
            alarmStatus.setText(getString(R.string.section_alarm) + " · "
                    + getString(R.string.alarm_read_done) + "\n"
                    + getString(R.string.alarm_section_hint));
        }

        suppressRowEvents = true;
        for (Runnable refresher : rowRefreshers) refresher.run();
        suppressRowEvents = false;

        renderDiagnostics();
        updateRootStatus();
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
        boolean alarmReady = BridgePrefs.alarmMirror(this)
                && !BridgePrefs.alarms(this).isEmpty()
                && !next.isEmpty() && !"系统暂无闹钟".equals(next);
        rows.add(new DiagRow(alarmReady ? STATE_OK : STATE_OFF, R.drawable.ic_clock,
                getString(R.string.diag_alarm),
                alarmReady ? getString(R.string.diag_alarm_next, next)
                        : getString(R.string.diag_alarm_none),
                chipText(alarmReady ? STATE_OK : STATE_OFF)));

        // Software-side health switches: what will be re-sent on every connect.
        boolean healthOn = BridgePrefs.stressSwitch(this)
                && BridgePrefs.healthSensors(this) && BridgePrefs.healthFeatures(this);
        rows.add(new DiagRow(healthOn ? STATE_OK : STATE_WARN, R.drawable.ic_pulse,
                getString(R.string.section_health),
                getString(healthOn ? R.string.diag_health_all_on : R.string.diag_health_partial),
                chipText(healthOn ? STATE_OK : STATE_WARN)));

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
