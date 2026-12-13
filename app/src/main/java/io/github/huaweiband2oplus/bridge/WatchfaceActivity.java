package io.github.huaweiband2oplus.bridge;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;

import io.github.huaweiband2oplus.bridge.protocol.HuaweiBleClient;
import io.github.huaweiband2oplus.bridge.protocol.HuaweiWatchfaceManager;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * Watch face management activity.
 * Install .hwtzip files, list installed watchfaces, activate/delete.
 */
public class WatchfaceActivity extends AppCompatActivity {
    private TextView statusText;
    private Button installBtn;
    private Button listBtn;
    private Button refreshBtn;
    private ListView listView;
    private ArrayAdapter<String> adapter;
    private List<String> watchfaceList = new ArrayList<>();

    private HuaweiWatchfaceManager watchfaceManager;
    private HuaweiBleClient bleClient;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_watchface);

        statusText = findViewById(R.id.wf_status);
        installBtn = findViewById(R.id.btn_install_wf);
        listBtn = findViewById(R.id.btn_list_wf);
        refreshBtn = findViewById(R.id.btn_refresh_wf);
        listView = findViewById(R.id.wf_list);

        adapter = new ArrayAdapter<>(this, android.R.layout.simple_list_item_1, watchfaceList);
        listView.setAdapter(adapter);

        // Get BLE client from service (simplified: create new instance)
        bleClient = new HuaweiBleClient(this, new HuaweiBleClient.DataCallback() {
            @Override
            public void onPacketReceived(io.github.huaweiband2oplus.bridge.protocol.HuaweiPacket packet) {
                // Handle watchface responses
                if (packet.serviceId == 0x27 || packet.serviceId == 0x28) {
                    runOnUiThread(() -> statusText.setText(
                        "收到表盘响应: service=0x" + Integer.toHexString(packet.serviceId)
                        + " cmd=0x" + Integer.toHexString(packet.commandId)));
                }
            }

            @Override
            public void onConnected() {
                runOnUiThread(() -> statusText.setText("手环已连接"));
            }

            @Override
            public void onDisconnected() {
                runOnUiThread(() -> statusText.setText("手环未连接"));
            }

            @Override
            public void onError(String error) {
                runOnUiThread(() -> statusText.setText("错误: " + error));
            }
        });

        watchfaceManager = new HuaweiWatchfaceManager(bleClient, new HuaweiWatchfaceManager.WatchfaceCallback() {
            @Override
            public void onProgress(String message) {
                runOnUiThread(() -> statusText.setText(message));
            }

            @Override
            public void onComplete(boolean success, String message) {
                runOnUiThread(() -> {
                    statusText.setText(message);
                    Toast.makeText(WatchfaceActivity.this, message, Toast.LENGTH_LONG).show();
                });
            }

            @Override
            public void onWatchfaceList(List<HuaweiWatchfaceManager.WatchfaceInfo> list) {
                runOnUiThread(() -> {
                    watchfaceList.clear();
                    for (HuaweiWatchfaceManager.WatchfaceInfo info : list) {
                        String status = info.active ? " [当前]" : "";
                        watchfaceList.add(info.name + " (" + info.version + ")" + status);
                    }
                    adapter.notifyDataSetChanged();
                });
            }
        });

        installBtn.setOnClickListener(v -> installWatchface());
        listBtn.setOnClickListener(v -> listWatchfaces());
        refreshBtn.setOnClickListener(v -> watchfaceManager.getWatchfaceParams());
    }

    private void installWatchface() {
        Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
        intent.setType("*/*");
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        String[] mimeTypes = {"application/zip", "application/octet-stream", "*/*"};
        intent.putExtra(Intent.EXTRA_MIME_TYPES, mimeTypes);
        startActivityForResult(intent, 1001);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, @Nullable Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == 1001 && resultCode == RESULT_OK && data != null) {
            Uri uri = data.getData();
            if (uri != null) {
                File file = new File(getCacheDir(), "temp_watchface.hwtzip");
                try {
                    try (java.io.InputStream is = getContentResolver().openInputStream(uri);
                         java.io.FileOutputStream fos = new java.io.FileOutputStream(file)) {
                        byte[] buf = new byte[8192];
                        int len;
                        while ((len = is.read(buf)) > 0) fos.write(buf, 0, len);
                    }
                    statusText.setText("开始安装表盘...");
                    watchfaceManager.installWatchface(file);
                } catch (Exception e) {
                    statusText.setText("文件读取失败: " + e.getMessage());
                }
            }
        }
    }

    private void listWatchfaces() {
        watchfaceManager.getWatchfaceList();
        statusText.setText("正在获取表盘列表...");
    }
}
