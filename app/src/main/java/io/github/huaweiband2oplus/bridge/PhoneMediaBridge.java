package io.github.huaweiband2oplus.bridge;

import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.service.notification.NotificationListenerService;
import android.util.Log;
import android.view.KeyEvent;

import org.json.JSONObject;

import java.util.List;

/**
 * 手机媒体会话 ↔ 手环音乐页（华为 0x25 私有协议）。
 *
 * <p>{@code BandSession} 早已把「歌名 / 歌手 / 播放态」和「手环按键」封装成
 * {@code Hooks.nowPlaying()} / {@code Hooks.musicButton()} / {@code nowPlayingChanged()}，
 * 但主路径从没接过这两个 Hook，所以手环音乐页一直是空的、按了也没反应。本类补齐
 * App 进程这一侧：</p>
 *
 * <ul>
 *   <li>以【通知使用权】身份读系统 active media sessions ——
 *       {@code MediaSessionManager.getActiveSessions(ComponentName)} 只认已连接的通知监听组件，
 *       而本项目的 {@link BridgeNotificationListener} 正是；不需要 LSPosed，也不需要
 *       碰 OPPO 健康进程里那套小米手环遗留的音乐 Hook。</li>
 *   <li>元数据 / 播放态变化 → 回调 {@link Listener#onMediaChanged()} →
 *       {@code BandSyncService} 调 {@code session.nowPlayingChanged()} 推到手环。</li>
 *   <li>手环按键 → {@code MediaController.TransportControls} / {@code AudioManager} 媒体键。</li>
 *   <li>ROM 拒绝 getActiveSessions 时，用媒体类 ongoing 通知的标题做歌名兜底。</li>
 * </ul>
 *
 * <p>全部 best-effort：没有通知使用权、没有媒体会话、ROM 拒绝授权时，桥接的其它功能
 * （步数 / 心率 / 压力 / 通知 / 天气）完全不受影响。</p>
 */
public final class PhoneMediaBridge {
    private static final String TAG = "HuaweiOplusBridge";

    public interface Listener {
        /** Metadata or playback state changed; BandSyncService forwards it to the band. */
        void onMediaChanged();
    }

    private static volatile Listener listener;
    private static final Handler main = new Handler(Looper.getMainLooper());
    private static volatile MediaController controller;
    private static volatile NotificationListenerService host;

    /** Latest snapshot, read directly by BandSession.Hooks.nowPlaying() (same process). */
    private static volatile String title = "";
    private static volatile String artist = "";
    private static volatile boolean playing = false;
    private static volatile boolean hasSession = false;
    private static volatile boolean volumeRegistered = false;

    private PhoneMediaBridge() {}

    public static void setListener(Listener l) { listener = l; }

    /** Pause the current media session (used by optional sleep linkage). */
    public static void pause() {
        main.post(() -> {
            MediaController c = controller;
            MediaController.TransportControls tc = c == null ? null : c.getTransportControls();
            Context ctx = host;
            if (tc != null) {
                try { tc.pause(); return; } catch (Throwable ignored) { }
            }
            if (ctx != null) mediaKey(ctx.getApplicationContext(), KeyEvent.KEYCODE_MEDIA_PAUSE);
        });
    }

    private static final MediaController.Callback mediaCallback = new MediaController.Callback() {
        @Override public void onPlaybackStateChanged(PlaybackState state) { publish(); }
        @Override public void onMetadataChanged(MediaMetadata metadata) { publish(); }
        @Override public void onSessionDestroyed() { controller = null; publish(); }
    };

    private static final MediaSessionManager.OnActiveSessionsChangedListener sessionsListener =
            active -> main.post(() -> pick(active));

    private static final BroadcastReceiver volumeReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) { publish(); }
    };

    /** Called from {@code BridgeNotificationListener.onListenerConnected()}. */
    public static void attach(NotificationListenerService service) {
        host = service;
        main.post(() -> attachOnMain(service));
    }

    private static void attachOnMain(NotificationListenerService service) {
        try {
            MediaSessionManager mgr = service.getSystemService(MediaSessionManager.class);
            if (mgr == null) {
                BridgePrefs.setMedia(service, "媒体服务不可用");
                return;
            }
            ComponentName cn = new ComponentName(service, BridgeNotificationListener.class);
            mgr.addOnActiveSessionsChangedListener(sessionsListener, cn, main);
            pick(mgr.getActiveSessions(cn));
            if (!volumeRegistered) {
                IntentFilter filter = new IntentFilter("android.media.VOLUME_CHANGED_ACTION");
                if (Build.VERSION.SDK_INT >= 33) {
                    service.registerReceiver(volumeReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
                } else {
                    service.registerReceiver(volumeReceiver, filter);
                }
                volumeRegistered = true;
            }
            Log.i(TAG, "media bridge attached");
        } catch (SecurityException denied) {
            // Some ROMs deny getActiveSessions even to an enabled notification listener.
            // The media-notification fallback in onMediaNotification() still supplies a title.
            BridgePrefs.setMedia(service, "媒体会话受限 · 已启用通知兜底");
            Log.w(TAG, "media sessions denied: " + denied);
        } catch (Throwable t) {
            Log.w(TAG, "media attach failed: " + t);
        }
    }

    public static void detach() {
        main.post(() -> {
            NotificationListenerService s = host;
            host = null;
            if (s != null) {
                try {
                    MediaSessionManager mgr = s.getSystemService(MediaSessionManager.class);
                    if (mgr != null) mgr.removeOnActiveSessionsChangedListener(sessionsListener);
                } catch (Throwable ignored) { }
                if (volumeRegistered) {
                    try { s.unregisterReceiver(volumeReceiver); } catch (Throwable ignored) { }
                    volumeRegistered = false;
                }
            }
            MediaController c = controller;
            if (c != null) {
                try { c.unregisterCallback(mediaCallback); } catch (Throwable ignored) { }
            }
            controller = null;
            hasSession = false;
        });
    }

    /** Prefer a playing session, then a paused one, then any idle session. */
    private static void pick(List<MediaController> active) {
        MediaController best = null;
        int rank = -1;
        if (active != null) {
            for (MediaController c : active) {
                if (c == null) continue;
                PlaybackState st = c.getPlaybackState();
                int state = st == null ? 0 : st.getState();
                int score = state == PlaybackState.STATE_PLAYING ? 3
                        : (state == PlaybackState.STATE_PAUSED
                            || state == PlaybackState.STATE_BUFFERING) ? 2 : 1;
                if (score > rank) { rank = score; best = c; }
            }
        }
        MediaController old = controller;
        if (old != best) {
            if (old != null) {
                try { old.unregisterCallback(mediaCallback); } catch (Throwable ignored) { }
            }
            controller = best;
            if (best != null) {
                try { best.registerCallback(mediaCallback, main); } catch (Throwable ignored) { }
            }
        }
        hasSession = best != null;
        publish();
    }

    private static void publish() {
        MediaController c = controller;
        PlaybackState ps = c == null ? null : c.getPlaybackState();
        MediaMetadata md = c == null ? null : c.getMetadata();
        String t = md == null ? "" : nullToEmpty(md.getString(MediaMetadata.METADATA_KEY_TITLE));
        String a = md == null ? "" : nullToEmpty(md.getString(MediaMetadata.METADATA_KEY_ARTIST));
        boolean p = ps != null && ps.getState() == PlaybackState.STATE_PLAYING;
        title = t;
        artist = a;
        playing = p;
        Context ctx = host;
        if (ctx != null) {
            BridgePrefs.setMedia(ctx, !t.isEmpty()
                    ? (p ? "正在播放 · " : "已暂停 · ") + t + (a.isEmpty() ? "" : " — " + a)
                    : (c == null ? "暂无播放" : "播放中（无曲目信息）"));
        }
        Listener l = listener;
        if (l != null) {
            try { l.onMediaChanged(); } catch (Throwable ignored) { }
        }
    }

    /**
     * Fallback for ROMs that deny getActiveSessions: media players still post an ongoing
     * notification carrying the track title. Called before ongoing notifications are skipped.
     */
    public static void onMediaNotification(Context ctx, String track, String sub) {
        if (track == null || track.isEmpty()) return;
        if (controller != null) return;   // a precise media session wins
        title = track;
        artist = sub == null ? "" : sub;
        playing = true;
        hasSession = true;
        BridgePrefs.setMedia(ctx, "正在播放 · " + track + (artist.isEmpty() ? "" : " — " + artist));
        Listener l = listener;
        if (l != null) {
            try { l.onMediaChanged(); } catch (Throwable ignored) { }
        }
    }

    /** {@code BandSession.Hooks.nowPlaying()}: null means "nothing playing". */
    public static JSONObject snapshot() {
        if (!hasSession && title.isEmpty()) return null;
        try {
            JSONObject o = new JSONObject();
            o.put("title", title);
            o.put("artist", artist);
            o.put("playing", playing);
            return o;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Band music page button (see MusicControl.Control.Response):
     * 1 play / 2 pause / 3 previous / 4 next / 5 volume up / 6 volume down.
     *
     * <p>Absolute volume is already applied by bandcore's {@code c.volumePresent} branch
     * ({@code AudioManager.setStreamVolume}). The relative adjust here is only a fallback for
     * firmwares that send a volume button without a value tag; if a value tag exists bandcore
     * overwrites it right afterwards, so the extra step is harmless.</p>
     */
    public static void dispatchKey(Context ctx, int button) {
        Context app = ctx.getApplicationContext();
        main.post(() -> {
            MediaController c = controller;
            MediaController.TransportControls tc = c == null ? null : c.getTransportControls();
            try {
                switch (button) {
                    case 1 -> {
                        if (tc != null) tc.play(); else mediaKey(app, KeyEvent.KEYCODE_MEDIA_PLAY);
                    }
                    case 2 -> {
                        if (tc != null) tc.pause(); else mediaKey(app, KeyEvent.KEYCODE_MEDIA_PAUSE);
                    }
                    case 3 -> {
                        if (tc != null) tc.skipToPrevious();
                        else mediaKey(app, KeyEvent.KEYCODE_MEDIA_PREVIOUS);
                    }
                    case 4 -> {
                        if (tc != null) tc.skipToNext();
                        else mediaKey(app, KeyEvent.KEYCODE_MEDIA_NEXT);
                    }
                    case 5 -> adjust(app, AudioManager.ADJUST_RAISE);
                    case 6 -> adjust(app, AudioManager.ADJUST_LOWER);
                    default -> { }
                }
            } catch (Throwable t) {
                Log.w(TAG, "music key " + button + " failed: " + t);
            }
            // Refresh title / play state on the band shortly after a key press.
            main.postDelayed(PhoneMediaBridge::publish, 400);
        });
    }

    private static void adjust(Context ctx, int direction) {
        try {
            AudioManager am = ctx.getSystemService(AudioManager.class);
            if (am != null) am.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, 0);
        } catch (Throwable ignored) { }
    }

    /** No MediaController: fall back to a system-wide media key via AudioManager. */
    private static void mediaKey(Context ctx, int keyCode) {
        try {
            AudioManager am = ctx.getSystemService(AudioManager.class);
            if (am == null) return;
            am.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, keyCode));
            am.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, keyCode));
        } catch (Throwable ignored) { }
    }

    private static String nullToEmpty(String s) { return s == null ? "" : s; }
}
