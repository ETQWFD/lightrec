package com.etc.lightrec;

import android.os.SystemClock;

import java.util.concurrent.CopyOnWriteArrayList;

/** 全局录制状态，供悬浮窗、通知栏、主界面共享（无第三方依赖）。 */
public final class RecState {

    public interface Listener {
        void onStateChanged();
    }

    private static final CopyOnWriteArrayList<Listener> LISTENERS = new CopyOnWriteArrayList<>();

    public static volatile boolean running = false;
    public static volatile boolean paused = false;
    public static volatile boolean micOn = true;
    public static volatile String lastSavedPath = null;
    public static volatile String lastError = null;
    /** 实时音频峰值 0..100，用于界面提示是否真的在收音 */
    public static volatile int audioPeak = 0;

    private static long startElapsedMs = 0;
    private static long pausedTotalMs = 0;
    private static long pauseStartMs = 0;

    private RecState() {
    }

    public static synchronized void onStart(boolean mic) {
        running = true;
        paused = false;
        micOn = mic;
        startElapsedMs = SystemClock.elapsedRealtime();
        pausedTotalMs = 0;
        pauseStartMs = 0;
        lastError = null;
        audioPeak = 0;
        notifyChanged();
    }

    public static synchronized void onStop() {
        running = false;
        paused = false;
        startElapsedMs = 0;
        pausedTotalMs = 0;
        pauseStartMs = 0;
        audioPeak = 0;
        notifyChanged();
    }

    public static synchronized void setPaused(boolean p) {
        if (paused == p) return;
        if (p) {
            pauseStartMs = SystemClock.elapsedRealtime();
        } else if (pauseStartMs > 0) {
            pausedTotalMs += SystemClock.elapsedRealtime() - pauseStartMs;
            pauseStartMs = 0;
        }
        paused = p;
        notifyChanged();
    }

    public static synchronized void setMic(boolean on) {
        micOn = on;
        notifyChanged();
    }

    /** 已录制时长（毫秒，不含暂停）。 */
    public static synchronized long elapsedMs() {
        if (!running) return 0;
        long now = SystemClock.elapsedRealtime();
        long total = now - startElapsedMs - pausedTotalMs;
        if (paused && pauseStartMs > 0) {
            total -= (now - pauseStartMs);
        }
        return Math.max(0, total);
    }

    public static String elapsedText() {
        long ms = elapsedMs();
        long s = ms / 1000;
        long h = s / 3600;
        long m = (s % 3600) / 60;
        long sec = s % 60;
        if (h > 0) {
            return String.format("%d:%02d:%02d", h, m, sec);
        }
        return String.format("%02d:%02d", m, sec);
    }

    public static void addListener(Listener l) {
        if (l != null && !LISTENERS.contains(l)) LISTENERS.add(l);
    }

    public static void removeListener(Listener l) {
        LISTENERS.remove(l);
    }

    public static void notifyChanged() {
        for (Listener l : LISTENERS) {
            try {
                l.onStateChanged();
            } catch (Throwable ignored) {
            }
        }
    }
}
