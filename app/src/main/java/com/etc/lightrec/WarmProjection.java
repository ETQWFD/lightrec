package com.etc.lightrec;

import android.media.projection.MediaProjection;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

/**
 * 录屏授权缓存。
 *
 * MediaProjection 只要不 stop()，在进程存活期间可以反复创建虚拟屏幕。
 * 录完把授权留在这里，下次点下拉开关就能直接开录，不再每次都弹
 * “即将开始截取您的屏幕” 的系统授权框。进程被杀或超过 30 分钟自动失效。
 */
final class WarmProjection {

    private static final long TTL_MS = 12 * 60 * 60 * 1000L;

    private static MediaProjection projection;
    private static long savedAt;

    private static final MediaProjection.Callback CALLBACK = new MediaProjection.Callback() {
        @Override
        public void onStop() {
            synchronized (WarmProjection.class) {
                projection = null;
            }
        }
    };

    private WarmProjection() {
    }

    static synchronized void put(MediaProjection mp) {
        if (mp == null) return;
        clearLocked();
        projection = mp;
        savedAt = SystemClock.elapsedRealtime();
        try {
            mp.registerCallback(CALLBACK, new Handler(Looper.getMainLooper()));
        } catch (Throwable ignored) {
        }
    }

    static synchronized boolean has() {
        if (projection == null) return false;
        if (SystemClock.elapsedRealtime() - savedAt > TTL_MS) {
            clearLocked();
            return false;
        }
        return true;
    }

    /** 取出并清空（一个授权同时只能给一次录制用）。 */
    static synchronized MediaProjection take() {
        if (!has()) return null;
        MediaProjection p = projection;
        projection = null;
        try {
            p.unregisterCallback(CALLBACK);
        } catch (Throwable ignored) {
        }
        return p;
    }

    static synchronized void clear() {
        clearLocked();
    }

    private static void clearLocked() {
        if (projection != null) {
            try {
                projection.unregisterCallback(CALLBACK);
            } catch (Throwable ignored) {
            }
            try {
                projection.stop();
            } catch (Throwable ignored) {
            }
        }
        projection = null;
    }
}
