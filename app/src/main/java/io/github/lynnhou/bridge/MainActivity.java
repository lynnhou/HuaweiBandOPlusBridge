package io.github.lynnhou.bridge;

import android.Manifest;
import android.app.NotificationManager;
import android.content.ComponentName;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Paint;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.PowerManager;
import android.provider.MediaStore;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.GestureDetector;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.DecelerateInterpolator;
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
import androidx.appcompat.app.AppCompatDelegate;
import androidx.appcompat.widget.SwitchCompat;
import androidx.core.content.FileProvider;
import androidx.core.app.ActivityCompat;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;

import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

import io.github.bandbridge.core.BandSession;
import io.github.lynnhou.bridge.oppo.data.BandCatalog;
import io.github.lynnhou.bridge.oppo.data.ModuleReceiptStore;

/**
 * Permission gate, service control, visual status dashboard, environment diagnostics and
 * the 1.3.1 interaction layer: a true floating bottom bar with a water-flow indicator,
 * synchronised whole-page slides, secondary pages with a real back button / swipe-back,
 * a collapsing header whose colour block ALWAYS fills both screen edges, app-local
 * light/dark theming (never touches the system night-mode permission page), ColorOS-style
 * rounded dialogs, a user-selectable header colour, configurable log retention and
 * one-tap donations.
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
    private static final int PAGE_SETTINGS = 3;
    private static final int PAGE_LOGS = 4;
    private static final int PAGE_GUIDE = 5;
    private static final int PAGE_ABOUT = 6;
    private static final int PAGE_DONATE = 7;
    private static final int PAGE_ROOT = 8;

    /** Decoded from the two poster images supplied by the user. */
    private static final String WECHAT_PAY_URL =
            "wxp://f2f0Pt0H4HUlW3ps-msz5sy47AU1sj8Xa-w0bk46APNjOAw";
    private static final String ALIPAY_PAY_URL =
            "https://qr.alipay.com/tsx12662u7aw1qipgov2ba3";

    /** Eight common header colours, each a left-to-right gradient pair. */
    private static final int[][] HEADER_COLORS = {
            {0xFF0A59F7, 0xFF3D7BFF},  // 经典蓝
            {0xFF23262B, 0xFF3A3F47},  // 曜石黑
            {0xFF0E9F6E, 0xFF34D399},  // 薄荷绿
            {0xFFEA580C, 0xFFFB923C},  // 珊瑚橙
            {0xFFDB2777, 0xFFF472B6},  // 樱花粉
            {0xFF6D28D9, 0xFFA78BFA},  // 极光紫
            {0xFF0E7490, 0xFF22D3EE},  // 青碧蓝
            {0xFFB91C1C, 0xFFEF4444},  // 中国红
    };
    private static final int[] HEADER_COLOR_NAMES = {
            R.string.color_blue, R.string.color_black, R.string.color_green, R.string.color_orange,
            R.string.color_pink, R.string.color_purple, R.string.color_cyan, R.string.color_red,
    };

    private static final DecelerateInterpolator FLOW = new DecelerateInterpolator(1.5f);

    private View headerView;
    private View headerBack;
    private View navFrame;
    private View bottomNav;
    private View navIndicator;
    private View pages;
    /** The alarm auto-sync cadence row; greyed out while the realtime mirror is on. */
    private ScrollView rootScroll;
    private TextView headerTitle;

    private View sectionStatus;
    private View sectionGuide;
    private View sectionControls;
    private View sectionAlarm;
    private View sectionLinked;
    private View sectionHealth;
    private View sectionDiag;
    private View sectionSettings;
    private View sectionLogs;
    private View sectionAbout;
    private View sectionDonate;
    private View sectionRoot;

    private View tabHome;
    private View tabConnect;
    private View tabData;
    private View tabSettings;

    private int currentPage = PAGE_HOME;
    /** Main tab to return to when leaving a secondary page. */
    private int lastMainPage = PAGE_HOME;

    private TextView statusChip;
    private TextView statusHeadline;
    private TextView deviceName;
    private TextView deviceBadge;
    private TextView metricSamples;
    private TextView metricNights;
    private TextView metricPending;
    private TextView metricLast;
    private boolean diagLogged;   // one-shot startup switch-state diagnostic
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
    /** 1.4.3-spo2win：首个 onResume 完成前禁止一切开关行写入。系统恢复旧界面状态
     *  （onRestoreInstanceState / 跨版本遗留的保存状态）会在 onResume 之前触发监听器，
     *  12-22 实测一秒内把四个健康开关批量关掉还跳了授权页；真正的用户点击不可能发生在
     *  onResume 之前，所以这个闸门零代价挡掉全部非人为触发。 */
    private boolean rowEventsArmed;

    private int headerTopPadding;
    private float collapseProgress = -1f;
    private boolean navHidden;
    private int navTabWidth;
    private boolean touchDragging;
    private float touchStartX;
    private int lastWobbledTab = -1;
    /** 1.3.1: allow exactly one direct wxp:// transfer attempt per visit to the donate page. */
    private boolean wechatDirectTried;
    /** One night-guard re-arm per process lifetime (onResume). */
    private static boolean guardEnsured;

    private interface BoolGetter { boolean get(); }
    private interface BoolSetter { void set(boolean value); }
    private interface RowAction { void run(); }
    private interface RootAction { void run(RootEnhancer.Callback callback); }
    private interface TextSupplier { String get(); }

    @Override protected void onCreate(Bundle savedInstanceState) {
        // 1.3.1: apply the saved display mode purely inside this Activity. Calling the
        // static AppCompatDelegate.setDefaultNightMode() writes UiModeManager's
        // application night mode on API 31+, which makes ColorOS pop its system
        // "模式访问权限" page. setLocalNightMode() never touches that system setting.
        getDelegate().setLocalNightMode(
                BridgeApplication.nightModeFor(BridgePrefs.themeMode(this)));
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        bindViews();
        setupImmersive();
        applyHeaderColor();
        buildRows();
        setupButtons();
        setupScrollEffects();
        setupGestures();
        setupPredictiveBack();
        setupNavIndicator();
        applyNavGlass();
        refresh();
        // 版本检测：App 启动后延迟 3 秒，每天最多自动检查一次（发现新版弹窗）。
        headerView.postDelayed(() -> UpdateChecker.checkAuto(this), 3000L);
        RootEnhancer.probeAsync((root, lines) -> runOnUiThread(() -> {
            if (isFinishing() || isDestroyed()) return;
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
        // Re-arm the night guard once per process lifetime: it may have died with a reboot
        // or an LSPosed reload. NightGuard.start() exits immediately when one already runs.
        // The available() probe keeps the toggle honest when the root grant was revoked.
        if (!guardEnsured) {
            guardEnsured = true;
            if (BridgePrefs.nightGuard(this)) {
                new Thread(() -> {
                    boolean ok = RootEnhancer.available() && NightGuard.start(this);
                    if (!ok) runOnUiThread(() -> {
                        if (isFinishing() || isDestroyed()) return;
                        Toast.makeText(this, R.string.nightguard_restart_failed,
                                Toast.LENGTH_LONG).show();
                    });
                }, "o2o-night-guard").start();
            }
        }
        // Switch rows accept writes only from here on. The refresh() above has already
        // repainted every row from the preferences, so any pre-resume visual noise from
        // a restored stale state is gone by the time a finger can touch anything.
        rowEventsArmed = true;
    }

    private void bindViews() {
        headerView = findViewById(R.id.header_view);
        headerBack = findViewById(R.id.header_back);
        headerTitle = findViewById(R.id.header_title);
        navFrame = findViewById(R.id.nav_frame);
        bottomNav = findViewById(R.id.bottom_nav);
        navIndicator = findViewById(R.id.nav_indicator);
        pages = findViewById(R.id.pages);
        rootScroll = findViewById(R.id.root_scroll);

        sectionStatus = findViewById(R.id.section_status);
        sectionGuide = findViewById(R.id.section_guide);
        sectionControls = findViewById(R.id.section_controls);
        sectionAlarm = findViewById(R.id.section_alarm);
        sectionLinked = findViewById(R.id.section_linked);
        sectionHealth = findViewById(R.id.section_health);
        sectionDiag = findViewById(R.id.section_diag);
        sectionSettings = findViewById(R.id.section_settings);
        sectionLogs = findViewById(R.id.section_logs);
        sectionAbout = findViewById(R.id.section_about);
        sectionDonate = findViewById(R.id.section_donate);
        sectionRoot = findViewById(R.id.section_root);

        tabHome = findViewById(R.id.tab_home);
        tabConnect = findViewById(R.id.tab_connect);
        tabData = findViewById(R.id.tab_data);
        tabSettings = findViewById(R.id.tab_settings);

        statusChip = findViewById(R.id.status_chip);
        statusHeadline = findViewById(R.id.status_headline);
        deviceName = findViewById(R.id.device_name);
        deviceBadge = findViewById(R.id.device_badge);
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
     * cutout) is added to the pinned header so the centred camera never covers the
     * title; the bottom inset is added to the FLOATING nav (an overlay, not a reserved row).
     */
    private void setupImmersive() {
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        updateSystemBarIcons(0f);
        headerTopPadding = dp(24);
        ViewCompat.setOnApplyWindowInsetsListener(headerView, (v, insets) -> {
            Insets bars = insets.getInsets(
                    WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            headerTopPadding = bars.top + dp(20);
            v.setPadding(headerSidePadding(), headerTopPadding,
                    headerSidePadding(), headerBottomPadding());
            applyHeaderMargins(Math.max(0f, collapseProgress));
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

    /** White icons on the blue header; dark icons once the block has narrowed on light bg. */
    private void updateSystemBarIcons(float collapse) {
        WindowInsetsControllerCompat controller =
                WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        if (controller == null) return;
        boolean night = (getResources().getConfiguration().uiMode
                & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        // 1.3.1: the coloured header stays edge-to-edge at every scroll position, so
        // the status-bar area is always coloured and its icons must stay light/white.
        controller.setAppearanceLightStatusBars(false);
        controller.setAppearanceLightNavigationBars(!night);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private int headerSidePadding() { return dp(22); }

    private int headerBottomPadding() {
        return Math.round(dp(24) - dp(14) * Math.max(0f, collapseProgress));
    }

    /**
     * 1.3.1: the coloured header must stay edge-to-edge while scrolling. v1.3.0 animated
     * horizontal margins so the block narrowed by ~1/3, but that exposed bare background
     * strips on BOTH sides and looked broken. Only the title text and the block's HEIGHT
     * collapse now; its width is always match_parent with zero margins.
     */
    private void applyHeaderMargins(float p) {
        if (!(headerView.getLayoutParams() instanceof LinearLayout.LayoutParams)) return;
        LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) headerView.getLayoutParams();
        if (lp.leftMargin == 0 && lp.rightMargin == 0) return;
        lp.leftMargin = 0;
        lp.rightMargin = 0;
        headerView.setLayoutParams(lp);
    }

    private void applyHeaderColor() {
        int index = BridgePrefs.headerColorIndex(this);
        if (index < 0 || index >= HEADER_COLORS.length) index = 0;
        GradientDrawable bg = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                new int[]{HEADER_COLORS[index][0], HEADER_COLORS[index][1]});
        headerView.setBackground(bg);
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
            // 1.4.3: never let the system save / restore the view's own checked state.
            // CompoundButton.onRestoreInstanceState calls setChecked() AFTER onCreate,
            // which fires this listener with a stale value and silently writes it into the
            // preferences — one plausible source of "switches turned themselves off".
            // The preference is the single source of truth; buildRows() re-reads it anyway.
            sw.setSaveEnabled(false);
            sw.setOnCheckedChangeListener((button, checked) -> {
                if (suppressRowEvents || !rowEventsArmed) return;
                if (setter != null) setter.set(checked);
                refresh();
            });
            row.setOnClickListener(v -> {
                if (!suppressRowEvents && rowEventsArmed) sw.toggle();
            });
            if (getter != null) rowRefreshers.add(() -> sw.setChecked(getter.get()));
        } else {
            sw.setVisibility(View.GONE);
            arrow.setVisibility(View.VISIBLE);
            row.setOnClickListener(v -> { if (action != null) action.run(); });
        }
        host.addView(row);
        addDivider(host);
    }

    /** Action row whose description shows the current value and refreshes with refresh(). */
    private void addActionRow(LinearLayout host, int icon, String title,
                              TextSupplier desc, RowAction action) {
        addRow(host, icon, title, desc.get(), false, null, null, action);
        View row = host.getChildAt(host.getChildCount() - 2);   // addRow appends a divider
        TextView descView = row.findViewById(R.id.row_desc);
        rowRefreshers.add(() -> descView.setText(desc.get()));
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

        // --- alarm interconnection: single entry → dialog with all options ---
        LinearLayout alarm = findViewById(R.id.rows_alarm);
        addRow(alarm, R.drawable.ic_clock,
                getString(R.string.alarm_interconnect), getString(R.string.alarm_interconnect_desc),
                false, null, null, () -> showAlarmConfigDialog());

        // --- watch face management: single entry → dialog ---
        addRow(alarm, R.drawable.ic_device,
                getString(R.string.watchface_manage), getString(R.string.watchface_manage_desc),
                false, null, null, () -> showWatchfaceManageDialog());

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
        // 血氧监测设置：关闭 / 睡眠自动监测 / 全天连续监测（默认关闭）
        // 睡眠血氧由 TruSleep 采集、软件端写入 OPPO；全天连续另发 0x24
        addActionRow(health, R.drawable.ic_pulse,
                getString(R.string.spo2_allday), this::spo2Desc, this::showSpo2Dialog);
        addRow(health, R.drawable.ic_device,
                getString(R.string.health_features), getString(R.string.health_features_desc),
                true, () -> BridgePrefs.healthFeatures(this), v -> {
                    BridgePrefs.setHealthFeatures(this, v);
                    applyHealth(2, v);
                }, null);
        // 1.3.2: activate the band-side pulse-wave arrhythmia app itself (activate +
        // auto detection + alert), the step Huawei Health does in-app after the
        // capability list upload.
        addRow(health, R.drawable.ic_pulse,
                getString(R.string.health_arrhythmia), getString(R.string.health_arrhythmia_desc),
                true, () -> BridgePrefs.arrhythmiaSwitch(this), v -> {
                    BridgePrefs.setArrhythmiaSwitch(this, v);
                    applyHealth(3, v);
                }, null);

        buildSettingsRows();
        buildRootRows();
    }

    private void buildSettingsRows() {
        LinearLayout host = findViewById(R.id.rows_settings);
        addActionRow(host, R.drawable.ic_moon,
                getString(R.string.settings_theme), this::themeDesc, this::showThemeDialog);
        addActionRow(host, R.drawable.ic_palette,
                getString(R.string.settings_header_color), this::colorDesc,
                this::showHeaderColorDialog);
        addActionRow(host, R.drawable.ic_settings,
                getString(R.string.settings_glass_nav), this::glassLevelDesc,
                this::showGlassLevelDialog);
        addActionRow(host, R.drawable.ic_settings,
                getString(R.string.settings_log_retention), this::retentionDesc,
                this::showLogRetentionDialog);
        addRow(host, R.drawable.ic_queue,
                getString(R.string.settings_log_auto_trim),
                getString(R.string.settings_log_auto_trim_desc),
                true, () -> BridgePrefs.logAutoTrim(this),
                v -> BridgePrefs.setLogAutoTrim(this, v), null);
        addRow(host, R.drawable.ic_warn,
                getString(R.string.settings_log_clear),
                getString(R.string.settings_log_clear_desc),
                false, null, null, this::confirmClearLogs);
        addRow(host, R.drawable.ic_guide,
                getString(R.string.settings_guide), getString(R.string.settings_guide_desc),
                false, null, null, () -> selectPage(PAGE_GUIDE, true));
        addRow(host, R.drawable.ic_info,
                getString(R.string.settings_about), getString(R.string.settings_about_desc),
                false, null, null, () -> selectPage(PAGE_ABOUT, true));
        addRow(host, R.drawable.ic_health,
                getString(R.string.update_check), getString(R.string.update_check_desc),
                false, null, null, () -> UpdateChecker.checkManual(this));
        addRow(host, R.drawable.ic_gift,
                getString(R.string.settings_donate), getString(R.string.settings_donate_desc),
                false, null, null, () -> selectPage(PAGE_DONATE, true));
    }

    private String themeDesc() {
        int mode = BridgePrefs.themeMode(this);
        int label = switch (mode) {
            case 1 -> R.string.theme_desc_light;
            case 2 -> R.string.theme_desc_dark;
            default -> R.string.theme_desc_system;
        };
        return getString(R.string.settings_theme_desc) + " ﾷ " + getString(label);
    }

    private String colorDesc() {
        int index = BridgePrefs.headerColorIndex(this);
        if (index < 0 || index >= HEADER_COLOR_NAMES.length) index = 0;
        return getString(R.string.header_color_desc, getString(HEADER_COLOR_NAMES[index]));
    }

    private String retentionDesc() {
        return getString(R.string.log_retention_desc, retentionShort());
    }

    private String retentionShort() {
        int h = BridgePrefs.logRetentionHours(this);
        return getString(switch (h) {
            case 6 -> R.string.log_retention_6h_short;
            case 72 -> R.string.log_retention_3d_short;
            case 168 -> R.string.log_retention_7d_short;
            case 0 -> R.string.log_retention_forever_short;
            default -> R.string.log_retention_24h_short;
        });
    }

    private void buildRootRows() {
        LinearLayout host = findViewById(R.id.root_container);
        // 1.4.3: the overnight-survival switch. An independent root shell thaws ColorOS
        // freezes and restarts the service after a night kill, so sleep-window SpO2 and
        // TruSleep no longer depend on ColorOS's goodwill.
        addRow(host, R.drawable.ic_moon,
                getString(R.string.root_act_nightguard), getString(R.string.root_act_nightguard_desc),
                true, () -> BridgePrefs.nightGuard(this), v -> toggleNightGuard(v), null);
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

    private String spo2Desc() {
        return getString(switch (BridgePrefs.spo2Mode(this)) {
            case 1 -> R.string.spo2_state_sleep;
            case 2 -> R.string.spo2_state_allday;
            default -> R.string.spo2_state_off;
        });
    }

    private void showSpo2Dialog() {
        int current = BridgePrefs.spo2Mode(this);
        String[] labels = {
                getString(R.string.spo2_option_off),
                getString(R.string.spo2_option_sleep),
                getString(R.string.spo2_option_allday),
        };
        new AlertDialog.Builder(this)
                .setTitle(R.string.spo2_dialog_title)
                .setSingleChoiceItems(labels, current, (d, which) -> {
                    BridgePrefs.setSpo2Mode(this, which);
                    applyHealth(5, which == 2);
                    d.dismiss();
                    refresh();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    /** Off-thread so a BLE write can never stall the UI. */
private void applyHealth(int which, boolean enabled) {
        final Context app = getApplicationContext();
        new Thread(() -> {
            boolean sent = BandSyncService.sendHealthSwitch(app, which, enabled);
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (sent) return;
                int message = !BandSyncService.isConnected()
                        ? R.string.health_switch_pending
                        : (which == 0 ? R.string.root_stress_no_calib : R.string.health_switch_failed);
                Toast.makeText(this, message, Toast.LENGTH_LONG).show();
            });
        }, "o2o-health-switch").start();
    }

    // ---------------------------------------------------------------------
    // Settings dialogs
    // ---------------------------------------------------------------------

    private void showThemeDialog() {
        final int[] modes = {0, 1, 2};
        CharSequence[] labels = {
                getString(R.string.theme_mode_system),
                getString(R.string.theme_mode_light),
                getString(R.string.theme_mode_dark),
        };
        int current = BridgePrefs.themeMode(this);
        int checked = current >= 0 && current <= 2 ? current : 0;
        new AlertDialog.Builder(this)
                .setTitle(R.string.theme_dialog_title)
                .setSingleChoiceItems(labels, checked, (d, which) -> {
                    BridgePrefs.setThemeMode(this, modes[which]);
                    // 1.3.1: app-local only. Never writes UiModeManager's application
                    // night mode, so ColorOS cannot pop the "模式访问权限" system page.
                    getDelegate().setLocalNightMode(
                            BridgeApplication.nightModeFor(modes[which]));
                    d.dismiss();       // AppCompat recreates this Activity with the new theme
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void showHeaderColorDialog() {
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(dp(8), dp(8), dp(8), dp(8));
        ScrollView scroll = new ScrollView(this);
        scroll.addView(list);
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.header_color_dialog_title)
                .setView(scroll)
                .setNegativeButton(android.R.string.cancel, null)
                .create();
        int current = BridgePrefs.headerColorIndex(this);
        for (int i = 0; i < HEADER_COLORS.length; i++) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(android.view.Gravity.CENTER_VERTICAL);
            row.setPadding(dp(12), dp(10), dp(12), dp(10));
            row.setClickable(true);
            row.setFocusable(true);

            GradientDrawable swatch = new GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                    new int[]{HEADER_COLORS[i][0], HEADER_COLORS[i][1]});
            swatch.setShape(GradientDrawable.OVAL);
            View dot = new View(this);
            dot.setBackground(swatch);
            LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(32), dp(32));
            dotLp.setMargins(0, 0, dp(14), 0);
            row.addView(dot, dotLp);

            TextView name = new TextView(this);
            name.setText(HEADER_COLOR_NAMES[i]);
            name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            name.setTextColor(getResources().getColor(R.color.text_primary));
            LinearLayout.LayoutParams nameLp = new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            row.addView(name, nameLp);

            TextView mark = new TextView(this);
            mark.setText(i == current ? getString(R.string.color_current) : "");
            mark.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
            mark.setTextColor(getResources().getColor(R.color.accent));
            row.addView(mark);

            final int chosen = i;
            row.setOnClickListener(v -> {
                BridgePrefs.setHeaderColorIndex(this, chosen);
                applyHeaderColor();
                dialog.dismiss();
                refresh();
            });
            list.addView(row);
        }
        dialog.show();
    }

    private void showAlarmIntervalDialog(Runnable onChanged) {
        final int[] minutes = {5, 15, 30, 60, 0};
        CharSequence[] labels = {
                getString(R.string.alarm_interval_5m),
                getString(R.string.alarm_interval_15m),
                getString(R.string.alarm_interval_30m),
                getString(R.string.alarm_interval_60m),
                getString(R.string.alarm_interval_off),
        };
        int current = BridgePrefs.alarmSyncIntervalMin(this);
        int checked = 3;
        for (int i = 0; i < minutes.length; i++) if (minutes[i] == current) checked = i;
        new AlertDialog.Builder(this)
                .setTitle(R.string.alarm_interval_dialog_title)
                .setSingleChoiceItems(labels, checked, (d, which) -> {
                    BridgePrefs.setAlarmSyncIntervalMin(this, minutes[which]);
                    AlarmBridge.applyMonitorMode(this);
                    d.dismiss();
                    refresh();
                    if (onChanged != null) onChanged.run();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    /** 表盘安装：选一个 .hwt（华为表盘包 zip）→ 解包取 watchface.bin → 握手装入手环。 */
    private void openWatchfacePicker() {
        BandSession s = BandSyncService.session();
        if (s == null || !s.isReady()) {
            Toast.makeText(this, R.string.watchface_need_connect, Toast.LENGTH_SHORT).show();
            return;
        }
        startActivityForResult(new android.content.Intent(android.content.Intent.ACTION_GET_CONTENT)
                .setType("*/*")
                .putExtra(android.content.Intent.EXTRA_TITLE, getString(R.string.watchface_pick_title)),
                REQ_WATCHFACE);
    }

    private static final int REQ_WATCHFACE = 77;

    @Override protected void onActivityResult(int requestCode, int resultCode, android.content.Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_WATCHFACE || resultCode != RESULT_OK || data == null) return;
        android.net.Uri uri = data.getData();
        if (uri == null) return;
        Toast.makeText(this, R.string.watchface_installing, Toast.LENGTH_SHORT).show();
        java.util.concurrent.Executors.newSingleThreadExecutor().execute(() -> {
            try {
                byte[] raw = readAllBytes(uri);
                byte[] face = extractWatchfaceBin(raw);
                if (face == null || face.length < 16) {
                    postToast(getString(R.string.watchface_parse_failed));
                    return;
                }
                String fileName = (100000000 + (int)(java.util.concurrent.ThreadLocalRandom.current().nextLong(900000000L))) + "_1.0.0";
                BandSession s = BandSyncService.session();
                if (s == null) { postToast(getString(R.string.watchface_install_fail)); return; }
                s.installWatchface(fileName, face, (code, detail) -> postToast(switch (code) {
                    case 1 -> getString(R.string.watchface_result_ok, detail);
                    case 2 -> getString(R.string.watchface_result_unsupport);
                    case 4 -> getString(R.string.watchface_result_deleted);
                    default -> getString(R.string.watchface_result_fail, detail);
                }));
            } catch (Throwable failure) {
                postToast(getString(R.string.watchface_install_fail));
            }
        });
    }

    private byte[] readAllBytes(android.net.Uri uri) throws Exception {
        try (java.io.InputStream in = getContentResolver().openInputStream(uri)) {
            if (in == null) return null;
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) > 0) out.write(buffer, 0, read);
            return out.toByteArray();
        }
    }

    /** .hwt = zip：description.xml + com.huawei.watchface（直接二进制或嵌套 zip 里的 watchface.bin）。 */
    private byte[] extractWatchfaceBin(byte[] raw) {
        try {
            java.util.zip.ZipInputStream zin = new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(raw));
            try {
                java.util.zip.ZipEntry entry;
                while ((entry = zin.getNextEntry()) != null) {
                    String n = entry.getName();
                    if (n != null && !entry.isDirectory()
                            && (n.equals("com.huawei.watchface") || n.equals("com.honor.watchface"))) {
                        byte[] all = readAllBytes(zin);
                        if (all.length > 2 && all[0] == 0x50 && all[1] == 0x4b) {
                            java.util.zip.ZipInputStream inner = new java.util.zip.ZipInputStream(new java.io.ByteArrayInputStream(all));
                            try {
                                java.util.zip.ZipEntry innerEntry;
                                while ((innerEntry = inner.getNextEntry()) != null) {
                                    if (!innerEntry.isDirectory() && "watchface.bin".equals(innerEntry.getName())) {
                                        return readAllBytes(inner);
                                    }
                                }
                            } finally { inner.close(); }
                            return all;
                        }
                        return all;
                    }
                }
            } finally { zin.close(); }
        } catch (Throwable notZip) {
            return raw;
        }
        return null;
    }

    private byte[] readAllBytes(java.io.InputStream in) throws Exception {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int read;
        while ((read = in.read(buffer)) > 0) out.write(buffer, 0, read);
        return out.toByteArray();
    }

    private void postToast(String text) {
        runOnUiThread(() -> Toast.makeText(MainActivity.this, text, Toast.LENGTH_LONG).show());
    }

    /** 闹钟互联配置对话框（ColorOS 风格二级菜单）：罗列三项，逐项点选，不再内嵌二级弹窗。 */
    private void showAlarmConfigDialog() {
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(4);
        content.setPadding(pad, pad, pad, pad);

        // ① 实时镜像开关
        View mirrorRow = LayoutInflater.from(this).inflate(R.layout.settings_row, content, false);
        ((ImageView) mirrorRow.findViewById(R.id.row_icon)).setImageResource(R.drawable.ic_clock);
        ((TextView) mirrorRow.findViewById(R.id.row_title)).setText(R.string.alarm_mirror);
        ((TextView) mirrorRow.findViewById(R.id.row_desc)).setText(R.string.alarm_mirror_desc);
        SwitchCompat mirror = mirrorRow.findViewById(R.id.row_switch);
        mirrorRow.findViewById(R.id.row_arrow).setVisibility(View.GONE);
        mirror.setVisibility(View.VISIBLE);

        // ② 同步频率：点本行弹出选择；实时映射开启时锁定
        View intervalRow = LayoutInflater.from(this).inflate(R.layout.settings_row, content, false);
        ((ImageView) intervalRow.findViewById(R.id.row_icon)).setImageResource(R.drawable.ic_settings);
        ((TextView) intervalRow.findViewById(R.id.row_title)).setText(R.string.alarm_interval);
        TextView intervalDesc = intervalRow.findViewById(R.id.row_desc);
        intervalRow.findViewById(R.id.row_switch).setVisibility(View.GONE);
        intervalRow.findViewById(R.id.row_arrow).setVisibility(View.VISIBLE);

        Runnable updateIntervalDesc = () -> intervalDesc.setText(
                BridgePrefs.alarmMirror(this)
                        ? getString(R.string.alarm_interval_locked_by_mirror)
                        : getString(R.string.alarm_interval_desc_current, currentIntervalLabel()));

        mirror.setChecked(BridgePrefs.alarmMirror(this));
        mirror.setOnCheckedChangeListener((v, checked) -> {
            BridgePrefs.setAlarmMirror(this, checked);
            AlarmBridge.applyMonitorMode(this);
            updateIntervalDesc.run();
            refresh();
        });
        mirrorRow.setOnClickListener(v -> mirror.toggle());

        intervalRow.setOnClickListener(v -> {
            if (BridgePrefs.alarmMirror(this)) {
                Toast.makeText(this, R.string.alarm_interval_locked_by_mirror_desc,
                        Toast.LENGTH_SHORT).show();
            } else {
                showAlarmIntervalDialog(updateIntervalDesc);
            }
        });

        // ③ 立即同步
        View syncRow = LayoutInflater.from(this).inflate(R.layout.settings_row, content, false);
        ((ImageView) syncRow.findViewById(R.id.row_icon)).setImageResource(R.drawable.ic_check);
        ((TextView) syncRow.findViewById(R.id.row_title)).setText(R.string.alarm_sync_now);
        ((TextView) syncRow.findViewById(R.id.row_desc)).setText(R.string.alarm_sync_now_desc);
        syncRow.findViewById(R.id.row_switch).setVisibility(View.GONE);
        syncRow.findViewById(R.id.row_arrow).setVisibility(View.VISIBLE);
        syncRow.setOnClickListener(v -> {
            AlarmBridge.syncNow(this);
            Toast.makeText(this, R.string.alarm_sync_triggered, Toast.LENGTH_SHORT).show();
        });

        updateIntervalDesc.run();
        content.addView(mirrorRow);
        content.addView(intervalRow);
        content.addView(syncRow);

        new AlertDialog.Builder(this)
                .setTitle(R.string.alarm_interconnect)
                .setView(content)
                .setPositiveButton(android.R.string.ok, null)
                .show();
    }

    /** 当前同步频率的短标签（供闹钟互联列表行展示）。 */
    private String currentIntervalLabel() {
        int current = BridgePrefs.alarmSyncIntervalMin(this);
        return getString(current == 5 ? R.string.alarm_interval_5m
                : current == 15 ? R.string.alarm_interval_15m
                : current == 30 ? R.string.alarm_interval_30m
                : current == 60 ? R.string.alarm_interval_60m
                : R.string.alarm_interval_off);
    }

    /** 表盘管理对话框（尚未开发）：安装 + 切换入口集中在此，标注功能待完善。 */
    private void showWatchfaceManageDialog() {
        BandSession s = BandSyncService.session();
        if (s == null || !s.isReady()) {
            Toast.makeText(this, R.string.watchface_need_connect, Toast.LENGTH_SHORT).show();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.watchface_manage_title)
                .setMessage(R.string.watchface_not_developed)
                .setPositiveButton(R.string.watchface_install_now, (d, which) -> openWatchfacePicker())
                .setNeutralButton(R.string.watchface_switch_now, (d, which) -> showWatchfaceListDialog())
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void showWatchfaceListDialog() {
        BandSession s = BandSyncService.session();
        if (s == null || !s.isReady()) {
            Toast.makeText(this, R.string.watchface_need_connect, Toast.LENGTH_SHORT).show();
            return;
        }
        java.util.concurrent.Executors.newSingleThreadExecutor().execute(() -> {
            org.json.JSONArray list = s.readInstalledWatchfaces();
            final java.util.List<org.json.JSONObject> items = new java.util.ArrayList<>();
            if (list != null) {
                for (int i = 0; i < list.length(); i++) {
                    org.json.JSONObject o = list.optJSONObject(i);
                    if (o != null) items.add(o);
                }
            }
            runOnUiThread(() -> {
                    if (items.isEmpty()) {
                        Toast.makeText(this, R.string.watchface_switch_empty, Toast.LENGTH_LONG).show();
                        return;
                    }
                    String[] labels = new String[items.size()];
                    for (int i = 0; i < items.size(); i++) {
                        org.json.JSONObject o = items.get(i);
                        labels[i] = o.optString("fileName", "表盘 " + (i + 1))
                                + (o.optBoolean("isCurrent") ? "  ✓使用中" : "");
                    }
                    new AlertDialog.Builder(this)
                            .setTitle(R.string.watchface_switch_title)
                            .setItems(labels, (d, which) -> {
                                org.json.JSONObject o = items.get(which);
                                BandSession band = BandSyncService.session();
                                if (band == null) return;
                                int id;
                                try { id = Integer.parseInt(o.optString("fileName").split("_")[0]); }
                                catch (Throwable bad) { return; }
                                String result = band.activateWatchface(id, o.optString("version"));
                                if (result == null || result.isEmpty()) {
                                    postToast(getString(R.string.watchface_switch_activated,
                                            o.optString("fileName")));
                                } else {
                                    postToast(result);
                                }
                            })
                            .show();
                });
        });
    }

    private String glassLevelDesc() {
        int level = BridgePrefs.glassLevel(this);
        return getString(switch (level) {
            case 0 -> R.string.glass_level_off;
            case 1 -> R.string.glass_level_standard;
            default -> R.string.glass_level_enhanced;
        });
    }

    private void showGlassLevelDialog() {
        final int[] levels = {0, 1, 2};
        final int current = BridgePrefs.glassLevel(this);
        new AlertDialog.Builder(this)
                .setTitle(R.string.settings_glass_nav)
                .setSingleChoiceItems(
                        new String[]{
                                getString(R.string.glass_level_off),
                                getString(R.string.glass_level_standard),
                                getString(R.string.glass_level_enhanced),
                        }, current, (d, which) -> {
                    BridgePrefs.setGlassLevel(this, levels[which]);
                    applyNavGlass();
                    d.dismiss();
                    refresh();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void showLogRetentionDialog() {
        final int[] hours = {6, 24, 72, 168, 0};
        CharSequence[] labels = {
                getString(R.string.log_retention_6h),
                getString(R.string.log_retention_24h),
                getString(R.string.log_retention_3d),
                getString(R.string.log_retention_7d),
                getString(R.string.log_retention_forever),
        };
        int current = BridgePrefs.logRetentionHours(this);
        int checked = 1;
        for (int i = 0; i < hours.length; i++) if (hours[i] == current) checked = i;
        new AlertDialog.Builder(this)
                .setTitle(R.string.log_retention_dialog_title)
                .setSingleChoiceItems(labels, checked, (d, which) -> {
                    BridgePrefs.setLogRetentionHours(this, hours[which]);
                    SyncLog.prune(this);       // apply immediately, not only after 40 new lines
                    d.dismiss();
                    refresh();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    // ---------------------------------------------------------------------
    // Navigation: water-flow indicator + synchronised full-page slides
    // ---------------------------------------------------------------------

    private static boolean isSubPage(int page) { return page >= PAGE_LOGS; }

    private void setupButtons() {
        startButton.setOnClickListener(v -> {
            if (startButton.getTag() != null && "loading".equals(startButton.getTag())) return; // debounce
            if (BandSyncService.isRunning()) {
                startButton.setTag("loading");
                startButton.setText("断开中…");
                startButton.setEnabled(false);
                stopService(new Intent(this, BandSyncService.class));
                BridgePrefs.setEnabled(this, false);
                BridgePrefs.setStatus(this, "已停止");
                startButton.postDelayed(this::refresh, 500);
            } else if (checkPermissions()) {
                startButton.setTag("loading");
                startButton.setText("连接中…");
                startButton.setEnabled(false);
                startBandService();
                startButton.postDelayed(this::refresh, 500);
            }
        });
        headerBack.setOnClickListener(v -> goBack());
        TextView aboutLink = findViewById(R.id.about_link);
        aboutLink.setPaintFlags(aboutLink.getPaintFlags() | Paint.UNDERLINE_TEXT_FLAG);
        aboutLink.setOnClickListener(v -> openRepository());
        findViewById(R.id.btn_logs).setOnClickListener(v -> selectPage(PAGE_LOGS, true));
        findViewById(R.id.btn_home_donate).setOnClickListener(v -> selectPage(PAGE_DONATE, true));
        findViewById(R.id.btn_log_clear).setOnClickListener(v -> confirmClearLogs());
        findViewById(R.id.btn_log_export).setOnClickListener(v -> exportLogs());
        findViewById(R.id.btn_donate_wechat).setOnClickListener(v -> donateWechat());
        findViewById(R.id.btn_donate_alipay).setOnClickListener(v -> donateAlipay());
        findViewById(R.id.btn_save_wechat).setOnClickListener(v ->
                saveDonateQr("donate_wechat.png", getString(R.string.donate_wechat_title)));
        findViewById(R.id.btn_save_alipay).setOnClickListener(v ->
                saveDonateQr("donate_alipay.png", getString(R.string.donate_alipay_title)));

        tabHome.setOnClickListener(v -> selectPage(PAGE_HOME, true));
        tabConnect.setOnClickListener(v -> selectPage(PAGE_CONNECT, true));
        tabData.setOnClickListener(v -> selectPage(PAGE_DATA, true));
        tabSettings.setOnClickListener(v -> selectPage(PAGE_SETTINGS, true));
        setupNavTouchFollow();
        selectPage(PAGE_HOME, false);
    }

    /** 液态玻璃导航栏：按档位选 drawable（多层仿玻璃已有足够质感，不再加 RenderEffect——会把文字也模糊）。 */
    private void applyNavGlass() {
        if (bottomNav == null) return;
        int level = BridgePrefs.glassLevel(this);
        if (level <= 0) {
            bottomNav.setBackgroundResource(R.drawable.nav_plain);
        } else {
            bottomNav.setBackgroundResource(level >= 2
                    ? R.drawable.nav_glass_enhanced : R.drawable.nav_glass_standard);
        }
        bottomNav.setRenderEffect(null);
    }

    /** 触摸跟手：用透明覆盖 View（普通 View，OnTouchListener 正常触发；ViewGroup 不触发）。
     *  手指拖动时指示器实时跟随，松手吸附到最近标签并切换页面；轻点直接选中。 */
    private void setupNavTouchFollow() {
        View touch = findViewById(R.id.nav_touch);
        if (touch == null || bottomNav == null) return;
        touch.setOnTouchListener((v, event) -> {
            if (navTabWidth <= 0) return false;
            int action = event.getActionMasked();
            // event.getX() is relative to nav_touch (= bottomNav content area, inside 5dp padding)
            float x = event.getX();
            switch (action) {
                case MotionEvent.ACTION_DOWN:
                    touchStartX = x;
                    touchDragging = false;
                    navIndicator.animate().cancel();
                    v.getParent().requestDisallowInterceptTouchEvent(true);
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (Math.abs(x - touchStartX) > dp(8)) touchDragging = true;
                    if (touchDragging) {
                        float frac = Math.max(0f, Math.min(3f, x / navTabWidth));
                        navIndicator.setTranslationX(frac * navTabWidth);
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    v.getParent().requestDisallowInterceptTouchEvent(false);
                    int tab;
                    if (touchDragging) {
                        touchDragging = false;
                        tab = Math.round(navIndicator.getTranslationX() / navTabWidth);
                    } else {
                        tab = Math.round(x / navTabWidth);
                    }
                    tab = Math.max(PAGE_HOME, Math.min(PAGE_SETTINGS, tab));
                    selectPage(tab, true);
                    return true;
            }
            return false;
        });
    }

    /** 选中标签的液态玻璃晃动：scale 弹跳（0.92 → 1.0 → 1.04 → 1.0），模拟液滴落定。 */
    private void wobbleTab(int page) {
        View tab = tabForPage(page);
        if (tab == null) return;
        tab.animate().cancel();
        tab.setScaleX(0.92f);
        tab.setScaleY(0.92f);
        tab.animate().scaleX(1f).scaleY(1f).setDuration(180)
                .setInterpolator(new android.view.animation.OvershootInterpolator(2.5f))
                .start();
    }

    private View tabForPage(int page) {
        return switch (page) {
            case PAGE_HOME -> tabHome;
            case PAGE_CONNECT -> tabConnect;
            case PAGE_DATA -> tabData;
            default -> tabSettings;
        };
    }

    private void setupNavIndicator() {
        bottomNav.post(() -> {
            int inner = bottomNav.getWidth() - dp(10);
            if (inner <= 0) return;
            navTabWidth = inner / 4;
            ViewGroup.LayoutParams lp = navIndicator.getLayoutParams();
            lp.width = navTabWidth;
            navIndicator.setLayoutParams(lp);
            animateNavTo(currentPage, false);
        });
    }

    private int mainTabFor(int page) {
        if (!isSubPage(page)) return page;
        return Math.max(PAGE_HOME, Math.min(PAGE_SETTINGS, lastMainPage));
    }

    private void animateNavTo(int page, boolean animate) {
        if (navTabWidth <= 0) return;
        float x = (float) mainTabFor(page) * navTabWidth;
        navIndicator.animate().cancel();
        if (animate) {
            navIndicator.animate().translationX(x).setDuration(480)
                    .setInterpolator(FLOW).start();
        } else {
            navIndicator.setTranslationX(x);
        }
    }

    /**
     * v1.3.6 验证过的整容器切换：pages 整体滑出 → 换页 → 滑入。
     * （1.3.8-fix2 的分 section 推挤动画在真机上整页空白，已回退到这份稳定实现。）
     */
    private void selectPage(int page, boolean animate) {
        if (page < PAGE_HOME || page > PAGE_ROOT) return;
        if (isSubPage(page) && !isSubPage(currentPage)) lastMainPage = currentPage;
        if (!animate || page == currentPage) {
            applyPage(page);
            animateNavTo(page, false);
            return;
        }
        int dir = page > currentPage ? 1 : -1;
        float w = rootScroll.getWidth() > 0
                ? rootScroll.getWidth() : getResources().getDisplayMetrics().widthPixels;
        pages.animate().cancel();
        pages.animate().translationX(-dir * w).setDuration(200)
                .setInterpolator(FLOW)
                .withEndAction(() -> {
                    applyPage(page);
                    pages.setTranslationX(dir * w);
                    pages.animate().translationX(0f).setDuration(280)
                            .setInterpolator(FLOW).start();
                }).start();
        animateNavTo(page, true);
    }

    private void applyPage(int page) {
        currentPage = page;
        boolean home = page == PAGE_HOME;
        boolean connect = page == PAGE_CONNECT;
        sectionStatus.setVisibility(home ? View.VISIBLE : View.GONE);
        sectionControls.setVisibility(connect ? View.VISIBLE : View.GONE);
        sectionAlarm.setVisibility(connect ? View.VISIBLE : View.GONE);
        sectionLinked.setVisibility(connect ? View.VISIBLE : View.GONE);
        sectionHealth.setVisibility(connect ? View.VISIBLE : View.GONE);
        sectionDiag.setVisibility(page == PAGE_DATA ? View.VISIBLE : View.GONE);
        sectionSettings.setVisibility(page == PAGE_SETTINGS ? View.VISIBLE : View.GONE);
        sectionLogs.setVisibility(page == PAGE_LOGS ? View.VISIBLE : View.GONE);
        sectionGuide.setVisibility(page == PAGE_GUIDE ? View.VISIBLE : View.GONE);
        sectionAbout.setVisibility(page == PAGE_ABOUT ? View.VISIBLE : View.GONE);
        sectionDonate.setVisibility(page == PAGE_DONATE ? View.VISIBLE : View.GONE);
        sectionRoot.setVisibility(page == PAGE_ROOT ? View.VISIBLE : View.GONE);

        headerTitle.setText(switch (page) {
            case PAGE_CONNECT -> R.string.header_connect;
            case PAGE_DATA -> R.string.header_data;
            case PAGE_SETTINGS -> R.string.header_settings;
            case PAGE_GUIDE -> R.string.header_guide;
            case PAGE_ABOUT -> R.string.header_about;
            case PAGE_DONATE -> R.string.header_donate;
            case PAGE_LOGS -> R.string.header_logs;
            case PAGE_ROOT -> R.string.header_root;
            default -> R.string.header_home;
        });
        headerBack.setVisibility(isSubPage(page) ? View.VISIBLE : View.GONE);

        int selected = mainTabFor(page);
        boolean tabChanged = selected != lastWobbledTab;
        applyTab(tabHome, selected == PAGE_HOME);
        applyTab(tabConnect, selected == PAGE_CONNECT);
        applyTab(tabData, selected == PAGE_DATA);
        applyTab(tabSettings, selected == PAGE_SETTINGS);
        if (tabChanged) { lastWobbledTab = selected; wobbleTab(selected); }

        rootScroll.scrollTo(0, 0);
        collapseProgress = -1f;          // force a fresh collapse measurement
        applyHeaderCollapse(0);
        showNav();
        refresh();
        if (page == PAGE_LOGS) renderLogs();
        if (page == PAGE_ROOT) updateRootStatus();
        if (page == PAGE_DONATE) wechatDirectTried = false;  // 1.3.1: one direct transfer retry per visit
    }

    /** The sliding pill owns selection; labels only change colour / weight. */
    private void applyTab(View tab, boolean selected) {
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

    private void applyHeaderCollapse(int scrollY) {
        float p = Math.min(1f, Math.max(0f, scrollY / (float) dp(130)));
        if (collapseProgress >= 0f && Math.abs(p - collapseProgress) < 0.004f) return;
        collapseProgress = p;
        headerTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 34f - 14f * p);
        headerView.setPadding(headerSidePadding(), headerTopPadding,
                headerSidePadding(), headerBottomPadding());
        applyHeaderMargins(p);
        updateSystemBarIcons(p);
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

    /** No horizontal swipe — page switching is via the bottom nav bar only.
     *  This avoids accidental page switches during vertical scrolling. */
    private void setupGestures() {
        // Intentionally empty: no GestureDetector, no touch listener on rootScroll.
        // ScrollView handles all vertical scrolling naturally.
    }

    private void goBack() {
        if (isSubPage(currentPage)) selectPage(lastMainPage, true);
        else if (currentPage != PAGE_HOME) selectPage(PAGE_HOME, true);
        else {
            setBackDispatcherEnabled(false);
            getOnBackPressedDispatcher().onBackPressed();
        }
    }

    private OnBackPressedCallback backCallback;
    private void setBackDispatcherEnabled(boolean enabled) {
        if (backCallback != null) backCallback.setEnabled(enabled);
    }

    /** Android 13+ predictive back: sub-page -> parent tab, other tabs -> home, home -> exit. */
    private void setupPredictiveBack() {
        backCallback = new OnBackPressedCallback(true) {
            @Override public void handleOnBackPressed() {
                if (isSubPage(currentPage)) selectPage(lastMainPage, true);
                else if (currentPage != PAGE_HOME) selectPage(PAGE_HOME, true);
                else {
                    setEnabled(false);
                    getOnBackPressedDispatcher().onBackPressed();
                }
            }
        };
        getOnBackPressedDispatcher().addCallback(this, backCallback);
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

    /** Export the FULL log (retention window ignored) as a readable text file and open the
     *  share sheet — the user can send it to the developer for diagnosis. */
    private void exportLogs() {
        java.io.File exported = SyncLog.export(this);
        if (exported == null) {
            Toast.makeText(this, R.string.logs_export_empty, Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            Uri uri = FileProvider.getUriForFile(this,
                    "io.github.lynnhou.bridge.fileprovider", exported);
            Intent send = new Intent(Intent.ACTION_SEND)
                    .setType("text/plain")
                    .putExtra(Intent.EXTRA_SUBJECT, "O2O 同步日志")
                    .putExtra(Intent.EXTRA_TEXT, "O2O 同步日志导出")
                    .putExtra(Intent.EXTRA_STREAM, uri)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(send, getString(R.string.logs_export)));
        } catch (Throwable failure) {
            Toast.makeText(this, R.string.logs_export_failed, Toast.LENGTH_LONG).show();
        }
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
    // Donations: direct payment intents + offline QR fallback
    // ---------------------------------------------------------------------

    private boolean launch(Intent intent) {
        if (intent == null) return false;
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try { startActivity(intent); return true; }
        catch (Throwable ignored) { return false; }
    }

    private Intent wechatScanIntent() {
        Intent intent = new Intent(Intent.ACTION_VIEW);
        intent.setComponent(new ComponentName("com.tencent.mm", "com.tencent.mm.ui.LauncherUI"));
        intent.putExtra("LauncherUI.From.Scaner.Shortcut", true);
        intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        return intent;
    }

    private void donateWechat() {
        // 1.3.1: hand the personal f2f collection code straight to WeChat first. On builds
        // that accept wxp:// this lands on the "转账给作者 / 付款" cashier - the closest a
        // third-party app can get to a one-tap transfer. Pin the intent to WeChat so no
        // browser or ROM scanner swallows the scheme. Only one attempt per visit: if the
        // user returns without a cashier, the next tap goes straight to 扫一扫.
        if (!wechatDirectTried) {
            wechatDirectTried = true;
            Intent transfer = new Intent(Intent.ACTION_VIEW, Uri.parse(WECHAT_PAY_URL));
            transfer.setPackage("com.tencent.mm");
            if (launch(transfer)) {
                Toast.makeText(this, R.string.donate_wechat_transfer, Toast.LENGTH_LONG).show();
                return;
            }
            // A few ROM scanners still handle the bare scheme without an explicit package.
            if (launch(new Intent(Intent.ACTION_VIEW, Uri.parse(WECHAT_PAY_URL)))) return;
        }
        // WeChat officially blocks third-party apps from opening the cashier for a personal
        // collection code, so save the QR and jump straight into 扫一扫 (one tap to album).
        boolean saved = saveDonateQrSilent("donate_wechat.png",
                getString(R.string.donate_wechat_title));
        if (launch(wechatScanIntent())) {
            Toast.makeText(this, saved
                    ? R.string.donate_wechat_saved_scan : R.string.donate_wechat_scan,
                    Toast.LENGTH_LONG).show();
            return;
        }
        Intent main = getPackageManager().getLaunchIntentForPackage("com.tencent.mm");
        if (launch(main)) {
            Toast.makeText(this, R.string.donate_wechat_scan, Toast.LENGTH_LONG).show();
            return;
        }
        showQrDialog(R.drawable.donate_wechat, R.string.donate_wechat_title,
                "donate_wechat.png");
    }

    private void donateAlipay() {
        // Documented Alipay cashier jump: saId 10000007 + the qr.alipay.com code.
        String encoded = Uri.encode(ALIPAY_PAY_URL);
        if (launch(new Intent(Intent.ACTION_VIEW, Uri.parse(
                "alipays://platformapi/startapp?saId=10000007&qrcode=" + encoded)))) return;
        Intent inApp = new Intent(Intent.ACTION_VIEW, Uri.parse(ALIPAY_PAY_URL));
        inApp.setPackage("com.eg.android.AlipayGphone");
        if (launch(inApp)) return;
        if (launch(new Intent(Intent.ACTION_VIEW, Uri.parse(ALIPAY_PAY_URL)))) return;
        if (launch(new Intent(Intent.ACTION_VIEW,
                Uri.parse("alipayqr://platformapi/startapp?saId=10000007")))) {
            Toast.makeText(this, R.string.donate_alipay_fallback, Toast.LENGTH_LONG).show();
            return;
        }
        saveDonateQrSilent("donate_alipay.png", getString(R.string.donate_alipay_title));
        Intent main = getPackageManager().getLaunchIntentForPackage("com.eg.android.AlipayGphone");
        if (launch(main)) {
            Toast.makeText(this, R.string.donate_alipay_fallback, Toast.LENGTH_LONG).show();
            return;
        }
        showQrDialog(R.drawable.donate_alipay, R.string.donate_alipay_title,
                "donate_alipay.png");
    }

    private void saveDonateQr(String asset, String title) {
        boolean ok = saveDonateQrSilent(asset, title);
        Toast.makeText(this, ok ? R.string.donate_saved : R.string.donate_save_failed,
                Toast.LENGTH_SHORT).show();
    }

    /** Insert the bundled QR into the public gallery so 扫一扫 → 相册 can pick it. */
    private boolean saveDonateQrSilent(String asset, String title) {
        try {
            Bitmap bitmap = BitmapFactory.decodeStream(getAssets().open(asset));
            if (bitmap == null) return false;
            ContentValues values = new ContentValues();
            values.put(MediaStore.Images.Media.DISPLAY_NAME, title + ".png");
            values.put(MediaStore.Images.Media.MIME_TYPE, "image/png");
            values.put(MediaStore.Images.Media.TITLE, title);
            if (Build.VERSION.SDK_INT >= 29) {
                values.put(MediaStore.Images.Media.RELATIVE_PATH,
                        Environment.DIRECTORY_PICTURES + "/O2O");
                values.put(MediaStore.Images.Media.IS_PENDING, 0);
            }
            Uri uri = getContentResolver().insert(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
            if (uri == null) return false;
            try (OutputStream out = getContentResolver().openOutputStream(uri)) {
                if (out == null) return false;
                return bitmap.compress(Bitmap.CompressFormat.PNG, 100, out);
            }
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void showQrDialog(int imageRes, int titleRes, String asset) {
        ImageView image = new ImageView(this);
        image.setImageResource(imageRes);
        image.setAdjustViewBounds(true);
        image.setScaleType(ImageView.ScaleType.FIT_CENTER);
        image.setPadding(dp(12), dp(12), dp(12), dp(12));
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(dp(260), dp(260));
        lp.gravity = android.view.Gravity.CENTER_HORIZONTAL;
        image.setLayoutParams(lp);
        new AlertDialog.Builder(this)
                .setTitle(titleRes)
                .setView(image)
                .setMessage(R.string.donate_qr_dialog_msg)
                .setPositiveButton(android.R.string.ok, null)
                .setNegativeButton(R.string.donate_save,
                        (d, w) -> saveDonateQr(asset, getString(titleRes)))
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

    /** Root-page switch: turn the independent night-watch shell on / off. */
    private void toggleNightGuard(boolean on) {
        if (!on) {
            BridgePrefs.setNightGuard(this, false);
            NightGuard.stop(this);
            return;
        }
        BridgePrefs.setNightGuard(this, true);
        SyncLog.append(this, "guard", "夜间保活开启中（需要 Root 授权）");
        new Thread(() -> {
            boolean ok = RootEnhancer.available() && NightGuard.start(this);
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (!ok) {
                    BridgePrefs.setNightGuard(this, false);
                    Toast.makeText(this, R.string.nightguard_no_root, Toast.LENGTH_LONG).show();
                } else {
                    Toast.makeText(this, R.string.nightguard_on, Toast.LENGTH_LONG).show();
                }
                refresh();
            });
        }, "o2o-night-guard").start();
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
                    Uri.parse(getString(R.string.about_repo_url))));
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
        // One-shot startup diagnostic: if the morning "switches auto-off" report happens
        // again, this line shows whether the persisted switches survived (ColorOS
        // clearing app data would reset them) or only the live access state flipped.
        if (!diagLogged) {
            diagLogged = true;
            SyncLog.append(this, "diag", "启动开关状态 · 压力=" + BridgePrefs.stressSwitch(this)
                    + " 传感器=" + BridgePrefs.healthSensors(this)
                    + " 血氧模式=" + BridgePrefs.spo2Mode(this)
                    + " 心律失常=" + BridgePrefs.arrhythmiaSwitch(this)
                    + " 通知使用权=" + notificationAccessEnabled()
                    + " 免打扰=" + dndAccessGranted());
            // 1.4.3: the four health switches flipped themselves off two nights in a row
            // with no in-app writer. Restore them from the witness file and say so — the
            // user should never have to re-toggle by hand again.
            String healed = BridgePrefs.healHealthSwitches(this);
            if (!healed.isEmpty()) {
                SyncLog.append(this, "diag", "开关自愈 · 已按见证还原 " + healed);
                Toast.makeText(this, getString(R.string.switches_healed, healed),
                        Toast.LENGTH_LONG).show();
            }
        }
        // Clear loading state on button
        startButton.setTag(null);
        startButton.setEnabled(true);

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
        statusHeadline.setText(headline.isEmpty()
                ? (running ? getString(R.string.status_running) : getString(R.string.status_stopped))
                : headline);

        String device = BridgePrefs.device(this);
        deviceName.setText(device.isEmpty() ? getString(R.string.device_none) : device);
        deviceBadge.setText(getString(BandCatalog.watchForm(device)
                ? R.string.device_badge_watch : R.string.device_badge_band));
        applyChip(deviceBadge, STATE_OK);


        metricSamples.setText(String.valueOf(BridgePrefs.samples(this)));
        metricNights.setText(String.valueOf(BridgePrefs.nights(this)));
        metricPending.setText(String.valueOf(BridgePrefs.pending(this)));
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
        final Runnable action;
        DiagRow(int state, int icon, String title, String desc, String chip) {
            this(state, icon, title, desc, chip, null);
        }
        DiagRow(int state, int icon, String title, String desc, String chip, Runnable action) {
            this.state = state; this.icon = icon;
            this.title = title; this.desc = desc; this.chip = chip; this.action = action;
        }
    }

    /** 手动刷新天气：请求 OPPO 健康快照 + Open-Meteo 预报 + 通知手环重收。 */
    private void refreshWeatherNow() {
        HuaweiWeatherSource.requestRefresh(this);
        HuaweiWeatherSource.refreshForecast(this);
        SyncLog.append(this, "weather", "手动刷新天气已请求");
        Toast.makeText(this, R.string.weather_refresh_triggered, Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            try { Thread.sleep(3000); } catch (InterruptedException ignored) { }
            runOnUiThread(this::renderDiagnostics);
        }, "o2o-weather-refresh").start();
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
            if (row.action != null) {
                item.setOnClickListener(v -> row.action.run());
                item.setClickable(true);
            }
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
        // The band shows weather from EITHER source: the independent Open-Meteo cache
        // or OPPO Health's own fresh snapshot — the diagnostic must not claim "pending"
        // when the snapshot alone already feeds the band.
        long forecastAt = OpenMeteoWeather.updatedAt(this);
        boolean weatherReady = forecastAt > 0 || HuaweiWeatherSource.snapshotFresh(this);
        String forecastDesc = getString(weatherReady
                ? R.string.diag_forecast_ok : R.string.diag_forecast_pending);
        String forecastInfo = BridgePrefs.forecastInfo(this);
        if (!forecastInfo.isEmpty()) forecastDesc += " · "
                + getString(R.string.diag_forecast_detail, forecastInfo);
        rows.add(new DiagRow(weatherReady ? STATE_OK : STATE_WARN, R.drawable.ic_cloud,
                getString(R.string.diag_forecast), forecastDesc,
                weatherReady ? getString(R.string.diag_weather_ok) : chipText(STATE_WARN),
                this::refreshWeatherNow));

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
                && BridgePrefs.healthSensors(this) && BridgePrefs.healthFeatures(this)
                && BridgePrefs.arrhythmiaSwitch(this);
        rows.add(new DiagRow(healthOn ? STATE_OK : STATE_WARN, R.drawable.ic_pulse,
                getString(R.string.section_health),
                getString(healthOn ? R.string.diag_health_all_on : R.string.diag_health_partial),
                chipText(healthOn ? STATE_OK : STATE_WARN)));

        // Pulse-wave arrhythmia analysis: the band's own hardware capability (expand
        // bit 113/168/255) decides whether the feature can work at all; the switch above
        // then activates it over DataSync without Huawei Health.
        BandSession live = BandSyncService.session();
        int arhyState;
        String arhyDesc;
        if (live == null || !live.isReady()) {
            arhyState = STATE_OFF;
            arhyDesc = getString(R.string.diag_arrhythmia_hw_unknown);
        } else if (live.bandSupportsArrhythmia()) {
            boolean on = BridgePrefs.arrhythmiaSwitch(this);
            arhyState = on ? STATE_OK : STATE_WARN;
            arhyDesc = on ? getString(R.string.diag_arrhythmia_hw_ok)
                    : getString(R.string.diag_arrhythmia_off);
        } else {
            arhyState = STATE_OFF;
            arhyDesc = getString(R.string.diag_arrhythmia_hw_no);
        }
        rows.add(new DiagRow(arhyState, R.drawable.ic_pulse,
                getString(R.string.health_arrhythmia), arhyDesc, chipText(arhyState)));

        // Sleep apnea: OPPO Health's apnea module only feeds on its own watch data —
        // third-party band data cannot be bridged (1.3.5 decision), so the switch was
        // removed. Stated plainly in the diagnostics instead of probing a removed feature.
        rows.add(new DiagRow(STATE_OFF, R.drawable.ic_moon,
                getString(R.string.band_apnea_rdi),
                getString(R.string.diag_apnea_not_supported),
                chipText(STATE_OFF)));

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
        boolean stressSwitch = BridgePrefs.stressSwitch(this);
        int stressState = stress > 0 ? STATE_OK : (stressSwitch ? STATE_WARN : STATE_OFF);
        rows.add(new DiagRow(stressState, R.drawable.ic_pulse,
                getString(R.string.diag_stress),
                stress > 0 ? getString(R.string.diag_stress_count, stress)
                        : getString(R.string.diag_stress_none),
                chipText(stressState)));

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
