package io.github.huaweiband2oplus.bridge;

import android.Manifest;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import io.github.huaweiband2oplus.bridge.oppo.data.BandCatalog;
import io.github.huaweiband2oplus.bridge.oppo.data.HuaweiDeviceFamilies;
import io.github.huaweiband2oplus.bridge.oppo.data.ModuleReceiptStore;

/** Permission gate, service control, status display and environment diagnostics. */
public class MainActivity extends AppCompatActivity {
    private static final int PERMISSION_REQUEST = 1001;
    private static final String HUAWEI_HEALTH = "com.huawei.health";
    private static final String OPPO_HEALTH = "com.heytap.health";

    private TextView statusText;
    private TextView diagText;
    private Button startButton;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        statusText = findViewById(R.id.status_text);
        diagText = findViewById(R.id.diag_text);
        startButton = findViewById(R.id.btn_start);

        startButton.setOnClickListener(v -> {
            if (BandSyncService.isRunning()) {
                stopService(new Intent(this, BandSyncService.class));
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
            catch (Throwable ignored) { Toast.makeText(this, "请手动将该应用加入电池优化白名单", Toast.LENGTH_LONG).show(); }
        });
        findViewById(R.id.btn_bluetooth).setOnClickListener(v -> {
            try { startActivity(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS)); }
            catch (Throwable ignored) { Toast.makeText(this, "请到系统设置中配对华为手表/手环", Toast.LENGTH_LONG).show(); }
        });
        findViewById(R.id.btn_notify).setOnClickListener(v -> {
            try { startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)); }
            catch (Throwable ignored) { Toast.makeText(this, "请在系统设置中开启本应用的「通知使用权」", Toast.LENGTH_LONG).show(); }
        });
        refresh();
    }

    @Override protected void onResume() {
        super.onResume();
        refresh();
    }

    private boolean checkPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            String[] needed = {Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT};
            for (String permission : needed) {
                if (ActivityCompat.checkSelfPermission(this, permission)
                        != PackageManager.PERMISSION_GRANTED) {
                    ActivityCompat.requestPermissions(this, needed, PERMISSION_REQUEST);
                    return false;
                }
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                && ActivityCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
                != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this,
                    new String[]{Manifest.permission.ACCESS_FINE_LOCATION}, PERMISSION_REQUEST);
            return false;
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ActivityCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(this,
                        new String[]{Manifest.permission.POST_NOTIFICATIONS}, PERMISSION_REQUEST);
                return false;
            }
        }
        return true;
    }

    @Override public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions,
            @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == PERMISSION_REQUEST && grantResults.length > 0) {
            boolean allGranted = true;
            for (int result : grantResults) {
                if (result != PackageManager.PERMISSION_GRANTED) { allGranted = false; break; }
            }
            if (allGranted) startBandService();
            else Toast.makeText(this, "需要蓝牙与定位权限才能连接手环", Toast.LENGTH_LONG).show();
        }
    }

    private void startBandService() {
        Intent intent = new Intent(this, BandSyncService.class);
        intent.setAction(BandSyncService.ACTION_START);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent);
        else startService(intent);
        BridgePrefs.setStatus(this, "正在启动");
        refresh();
    }

    private void refresh() {
        boolean running = BandSyncService.isRunning();
        if (statusText != null) {
            statusText.setText(BridgePrefs.status(this) + "\n"
                    + (running ? "● 服务运行中" : "○ 服务未运行")
                    + " · 桥接ID " + shortId(BridgePrefs.deviceId(this)) + "（OPPO 侧识别用）");
        }
        if (startButton != null) {
            startButton.setText(running ? R.string.btn_start_stop : R.string.btn_start);
        }
        if (diagText != null) diagText.setText(buildDiagnostics());
    }

    private String buildDiagnostics() {
        StringBuilder sb = new StringBuilder();
        try {
            String boot = ModuleReceiptStore.currentBootId(this);
            long now = System.currentTimeMillis();
            boolean oppoSeen = false, oppoOk = false;
            for (ModuleReceiptStore.Receipt r : ModuleReceiptStore.read(this)) {
                if (!OPPO_HEALTH.equals(r.packageName())) continue;
                oppoSeen = true;
                String state = ModuleReceiptStore.effectiveState(r, boot, null, now);
                if (ModuleReceiptStore.INITIALIZED.equals(state)
                        || ModuleReceiptStore.LOADED.equals(state)) oppoOk = true;
            }
            if (oppoOk) sb.append("● LSPosed 模块：已激活（OPPO 健康已加载）\n");
            else if (oppoSeen) sb.append("▲ LSPosed 模块：已加载但未就绪，请重启 OPPO 健康\n");
            else sb.append("○ LSPosed 模块：未检测到，请在 LSPosed 启用并勾选作用域后重启\n");
        } catch (Throwable ignored) {
            sb.append("○ LSPosed 模块：状态未知\n");
        }

        sb.append(installed(OPPO_HEALTH) ? "● OPPO 健康：已安装\n" : "○ OPPO 健康：未安装\n");
        boolean huawei = installed(HUAWEI_HEALTH);
        sb.append(huawei ? "▲ 华为运动健康：已安装" : "● 华为运动健康：未安装");
        if (huawei) sb.append("（会占用手环蓝牙，需二选一）");
        sb.append("\n");

        try {
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            if (adapter == null) {
                sb.append("○ 蓝牙：不可用\n");
            } else {
                sb.append(adapter.isEnabled() ? "● 蓝牙：已开启\n" : "○ 蓝牙：未开启\n");
                if (ActivityCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT)
                        == PackageManager.PERMISSION_GRANTED) {
                    Set<BluetoothDevice> bonded = adapter.getBondedDevices();
                    List<String> wearables = new ArrayList<>();
                    if (bonded != null) {
                        for (BluetoothDevice device : bonded) {
                            String name;
                            try { name = device.getName(); } catch (Throwable ignored) { continue; }
                            if (BandCatalog.looksLikeBand(name)) {
                                wearables.add(BandCatalog.normalize(name) + " · "
                                        + HuaweiDeviceFamilies.describe(name));
                            }
                        }
                    }
                    if (wearables.isEmpty()) {
                        sb.append("○ 系统蓝牙：未配对华为穿戴（GT/WATCH 类需先配对）\n");
                    } else {
                        sb.append("● 系统已配对华为穿戴 ").append(wearables.size()).append(" 台：\n");
                        for (String item : wearables) sb.append("   · ").append(item).append("\n");
                    }
                }
            }
        } catch (Throwable ignored) {
            sb.append("○ 蓝牙：状态未知（需蓝牙权限）\n");
        }
        sb.append(notificationAccessEnabled()
                ? "● 通知使用权：已开启（手机通知会推送到手环）\n"
                : "▲ 通知使用权：未开启，点上方按钮授权后手环才能收通知\n");
        sb.append("● 天气：连接成功后由 OPPO 健康提供并自动下发\n");
        return sb.toString();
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

    private static String shortId(String id) {
        if (id == null || id.length() < 12) return id == null ? "?" : id;
        return id.substring(0, 11) + "…";
    }
}
