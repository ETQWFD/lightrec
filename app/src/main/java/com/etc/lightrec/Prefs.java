package com.etc.lightrec;

import android.content.Context;
import android.content.SharedPreferences;

/** 录制参数持久化。 */
public final class Prefs {

    private static final String FILE = "lightrec";

    public static final String KEY_RES = "res_short_side";     // 0=原始
    public static final String KEY_FPS = "fps";
    public static final String KEY_VBITRATE = "v_bitrate";     // bps
    public static final String KEY_ABITRATE = "a_bitrate";     // bps
    public static final String KEY_MIC = "mic_default";
    public static final String KEY_AUTO_UPDATE = "auto_update";
    public static final String KEY_OVERLAY_X = "overlay_x";
    public static final String KEY_OVERLAY_Y = "overlay_y";
    public static final String KEY_LAST_UPDATE_CHECK = "last_update_check";
    public static final String KEY_CODEC = "codec";           // 0=自动(H.265优先) 1=H.264
    public static final String KEY_STANDBY = "standby";       // 常驻待命，保持授权不丢

    private Prefs() {
    }

    /** 1.0.2 一次性迁移：老版本可能存着 60 帧 / 超高码率，统一回到省电省空间的默认值。 */
    @SuppressWarnings("ApplySharedPref")
    public static void migrate(Context c) {
        SharedPreferences p = sp(c);
        if (p.getBoolean("migrated_102", false)) return;
        p.edit()
                .putInt(KEY_RES, 0)
                .putInt(KEY_FPS, 30)
                .putInt(KEY_VBITRATE, 0)
                .putBoolean("migrated_102", true)
                .commit();
    }

    public static SharedPreferences sp(Context c) {
        return c.getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    public static int resShortSide(Context c) {
        // 0 = 原始分辨率（不做任何放大，720P 屏幕就按 720P 录）
        return sp(c).getInt(KEY_RES, 0);
    }

    public static int fps(Context c) {
        return sp(c).getInt(KEY_FPS, 30);
    }

    /** 0 = 自动：按 分辨率 x 帧率 估算，避免小屏幕被塞进超高码率导致文件巨大。 */
    public static int videoBitrate(Context c) {
        return sp(c).getInt(KEY_VBITRATE, 0);
    }

    public static int audioBitrate(Context c) {
        return sp(c).getInt(KEY_ABITRATE, 96_000);
    }

    public static int codec(Context c) {
        return sp(c).getInt(KEY_CODEC, 0);
    }

    /** 常驻待命：默认开启，保证下拉开关永远零弹窗。 */
    public static boolean standby(Context c) {
        return sp(c).getBoolean(KEY_STANDBY, true);
    }

    public static boolean micDefault(Context c) {
        return sp(c).getBoolean(KEY_MIC, true);
    }

    public static boolean autoUpdate(Context c) {
        return sp(c).getBoolean(KEY_AUTO_UPDATE, true);
    }

    public static void setBoolean(Context c, String key, boolean v) {
        sp(c).edit().putBoolean(key, v).apply();
    }

    public static void setInt(Context c, String key, int v) {
        sp(c).edit().putInt(key, v).apply();
    }
}
