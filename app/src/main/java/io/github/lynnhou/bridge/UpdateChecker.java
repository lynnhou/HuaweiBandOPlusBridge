package io.github.lynnhou.bridge;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 版本检测：查 GitHub Releases 的最新版，与当前 versionCode 比较。
 * 主动检查（每天一次，App 启动时）+ 关于页手动检查；发现新版弹窗，可取消或下载。
 * GitHub API 不稳定时静默失败（手动检查给 Toast），绝不阻塞用户。
 */
public final class UpdateChecker {
    private static final String TAG = "HuaweiOplusBridge";
    private static final String API = "https://api.github.com/repos/lynnhou/HuaweiBandOPlusBridge/releases/latest";
    /** 按版本号拼的备用直链（仅在 assets 里找不到时兜底）。 */
    private static String apkUrl(String tagName) {
        return "https://github.com/lynnhou/HuaweiBandOPlusBridge/releases/download/"
                + tagName + "/O2O-" + tagName.replace("v", "") + "-release.apk";
    }

    /**
     * 从 release 的 assets 里取真实 APK 下载地址：优先「O2O-v版本号」命名的那一个，
     * 避开 O2O-latest-release.apk（那是给外部直链用的固定名）。1.3.7 删除重发时曾出现
     * 资产命名/删除错位导致 404，所以一律以 API 返回的 browser_download_url 为准。
     */
    private static String pickApkAssetUrl(org.json.JSONArray assets) {
        String fallback = null;
        try {
            for (int i = 0; assets != null && i < assets.length(); i++) {
                org.json.JSONObject a = assets.optJSONObject(i);
                if (a == null) continue;
                String name = a.optString("name", "");
                String url = a.optString("browser_download_url", "");
                if (!name.endsWith(".apk") || url.isEmpty()) continue;
                if (name.startsWith("O2O-latest")) continue;
                if (name.startsWith("O2O-v")) return url;
                if (fallback == null) fallback = url;
            }
        } catch (Throwable ignored) { }
        return fallback;
    }
    private static final String PREF = "o2o_update";

    private static final ExecutorService IO = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "o2o-update"); t.setDaemon(true); return t;
    });
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private UpdateChecker() {}

    public interface Callback {
        void onResult(int result, String tag, String notes, String apkUrl);
        /** result: 0=已是最新 1=发现新版 2=检查失败 */
    }

    /** 解析 "v1.3.5" / "1.3.5" → [1,3,5]；解析不出返回 null。 */
    private static int[] parseVersion(String text) {
        if (text == null) return null;
        String s = text.trim();
        if (s.startsWith("v") || s.startsWith("V")) s = s.substring(1);
        String[] parts = s.split("\\.");
        if (parts.length == 0) return null;
        int[] out = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            try { out[i] = Integer.parseInt(parts[i].trim()); }
            catch (Throwable bad) { return null; }
        }
        return out;
    }

    /** 逐段比较；a>b 返回 1，相等 0，a<b -1，无法比较返回 0（保守视为不更新）。 */
    private static int compare(int[] a, int[] b) {
        if (a == null || b == null) return 0;
        int n = Math.max(a.length, b.length);
        for (int i = 0; i < n; i++) {
            int x = i < a.length ? a[i] : 0;
            int y = i < b.length ? b[i] : 0;
            if (x != y) return x < y ? -1 : 1;
        }
        return 0;
    }

    public static void check(Context context, boolean manual, Callback cb) {
        Context app = context.getApplicationContext();
        IO.execute(() -> {
            int result = 2;
            String tag = "";
            String notes = "";
            String apk = "";
            HttpURLConnection conn = null;
            try {
                URL url = new URL(API);
                conn = (HttpURLConnection) url.openConnection();
                conn.setConnectTimeout(10_000);
                conn.setReadTimeout(10_000);
                conn.setRequestProperty("Accept", "application/vnd.github+json");
                conn.setRequestProperty("User-Agent", "O2O-Updater");
                int code = conn.getResponseCode();
                if (code == 200) {
                    StringBuilder sb = new StringBuilder();
                    try (BufferedReader r = new BufferedReader(new InputStreamReader(conn.getInputStream()))) {
                        String line;
                        while ((line = r.readLine()) != null) sb.append(line);
                        }
                    JSONObject json = new JSONObject(sb.toString());
                    tag = json.optString("tag_name", "");
                    notes = json.optString("body", "");
                    apk = pickApkAssetUrl(json.optJSONArray("assets"));
                    int[] latest = parseVersion(tag);
                    int[] current = parseVersion(BuildConfig.VERSION_NAME);
                    if (latest != null && compare(latest, current) > 0) {
                        result = 1;
                    } else {
                        result = 0;
                    }
                }
            } catch (Throwable failure) {
                if (manual) android.util.Log.w(TAG, "update check failed: " + failure);
                result = 2;
            } finally {
                if (conn != null) conn.disconnect();
            }
            final int r = result;
            final String t = tag;
            final String n = notes;
            final String u = apk;
            if (cb != null) MAIN.post(() -> cb.onResult(r, t, n, u));
        });
    }

    /** 主动检查：每天最多一次；发现新版且未对当前版本点过取消 → 弹窗。 */
    public static void checkAuto(Context context) {
        Context app = context.getApplicationContext();
        if (!BridgePrefs.updateCheckEnabled(app)) return;
        android.content.SharedPreferences p = app.getSharedPreferences(PREF, 0);
        long now = System.currentTimeMillis();
        long last = p.getLong("lastCheckAt", 0);
        if (now - last < 24L * 3_600_000L) return;   // 一天一次
        p.edit().putLong("lastCheckAt", now).apply();
        check(app, false, (result, tag, notes, apk) -> {
            if (result != 1) return;
            String dismissed = p.getString("dismissed", "");
            if (tag.equals(dismissed)) return;   // 这个版本点过取消，不再弹
            showUpdateDialog(context, tag, notes, apk);
        });
    }

    /** 手动检查：关于页触发。 */
    public static void checkManual(Context context) {
        Toast.makeText(context, R.string.update_checking, Toast.LENGTH_SHORT).show();
        check(context, true, (result, tag, notes, apk) -> {
            if (result == 2) {
                Toast.makeText(context, R.string.update_check_failed, Toast.LENGTH_LONG).show();
            } else if (result == 1) {
                showUpdateDialog(context, tag, notes, apk);
            } else {
                Toast.makeText(context, R.string.update_latest, Toast.LENGTH_SHORT).show();
            }
        });
    }

    /** 更新弹窗：取消（记 dismissed）/ 下载更新（浏览器打开 assets 里的真实 APK 直链）。 */
    private static void showUpdateDialog(Context context, String tag, String notes, String apk) {
        String summary = notes == null ? "" : notes.trim();
        if (summary.length() > 220) summary = summary.substring(0, 220) + "…";
        android.app.AlertDialog dlg = new android.app.AlertDialog.Builder(context)
                .setTitle(context.getString(R.string.update_available_title, tag))
                .setMessage(summary.isEmpty()
                        ? context.getString(R.string.update_available_default)
                        : summary)
                .setPositiveButton(R.string.update_download, (d, which) -> {
                    String target = apk != null && !apk.isEmpty() ? apk : apkUrl(tag);
                    try {
                        context.startActivity(new Intent(Intent.ACTION_VIEW,
                                Uri.parse(target)));
                    } catch (Throwable failure) {
                        Toast.makeText(context, R.string.update_download_failed, Toast.LENGTH_LONG).show();
                    }
                })
                .setNegativeButton(R.string.update_cancel, (d, which) -> {
                    context.getSharedPreferences(PREF, 0).edit()
                            .putString("dismissed", tag).apply();
                })
                .setCancelable(true)
                .create();
        dlg.show();
    }
}
