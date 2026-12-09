package io.github.huaweiband2oplus.bridge;

import android.Manifest;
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

/** Permission gate, service control and status display. */
public class MainActivity extends AppCompatActivity {
    private static final int PERMISSION_REQUEST = 1001;
    private TextView statusText;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        statusText = findViewById(R.id.status_text);

        findViewById(R.id.btn_start).setOnClickListener(v -> {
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
            startActivity(intent);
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
            else Toast.makeText(this, "需要蓝牙权限才能连接手环", Toast.LENGTH_LONG).show();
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
        if (statusText != null) {
            statusText.setText(BridgePrefs.status(this) + "\n"
                    + (BandSyncService.isRunning() ? "服务运行中" : "服务未运行"));
        }
    }
}
