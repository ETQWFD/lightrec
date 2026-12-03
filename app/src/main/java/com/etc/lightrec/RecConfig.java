package com.etc.lightrec;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.Surface;

/** 一次录制的参数快照。 */
public final class RecConfig {

    public int width;
    public int height;
    public int dpi;
    public int fps;
    public int videoBitrate;
    public int audioBitrate;
    public boolean micEnabled;
    public boolean captureAudio;

    public static RecConfig fromPrefs(Context ctx) {
        Prefs.migrate(ctx);
        RecConfig c = new RecConfig();
        c.fps = Prefs.fps(ctx);
        c.audioBitrate = Prefs.audioBitrate(ctx);
        c.micEnabled = Prefs.micDefault(ctx);
        c.captureAudio = true;

        DisplayManager dm = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
        Display d = dm == null ? null : dm.getDisplay(Display.DEFAULT_DISPLAY);
        int sw = 1080, sh = 1920, dpi = 420;
        if (d != null) {
            Display.Mode mode = d.getMode();
            if (mode != null) {
                sw = mode.getPhysicalWidth();
                sh = mode.getPhysicalHeight();
            } else {
                DisplayMetrics m = new DisplayMetrics();
                d.getRealMetrics(m);
                sw = m.widthPixels;
                sh = m.heightPixels;
            }
            DisplayMetrics dm2 = new DisplayMetrics();
            d.getRealMetrics(dm2);
            dpi = dm2.densityDpi > 0 ? dm2.densityDpi : 420;
        }

        // 跟随开始录制时的屏幕方向：横屏游戏/视频直接按横屏出片
        if (d != null) {
            int rotation = d.getRotation();
            if (rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270) {
                int t = sw;
                sw = sh;
                sh = t;
            }
        }

        int maxShort = Prefs.resShortSide(ctx);
        float scale = 1f;
        if (maxShort > 0) {
            int shortSide = Math.min(sw, sh);
            scale = Math.min(1f, maxShort / (float) shortSide);
        }
        c.width = align16((int) (sw * scale));
        c.height = align16((int) (sh * scale));
        c.dpi = Math.max(120, (int) (dpi * scale));

        // 码率：自动档按 像素数 x 帧率 估算（约 0.04 bit/像素/帧），
        // 720x1600@30 ≈ 2.6Mbps；若最终用 H.265 编码会自动降到 62%（同画质体积更小）。
        int vb = Prefs.videoBitrate(ctx);
        if (vb <= 0) {
            vb = (int) (c.width * (long) c.height * c.fps * 0.075);
            vb = Math.max(900_000, Math.min(8_000_000, vb));
        }
        c.videoBitrate = vb;
        return c;
    }

    private static int align16(int v) {
        int a = (v / 16) * 16;
        if (a < 16) a = 16;
        return a;
    }
}
