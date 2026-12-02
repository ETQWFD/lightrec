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

    private Prefs() {
    }

    public static SharedPreferences sp(Context c) {
        return c.getSharedPreferences(FILE, Context.MODE_PRIVATE);
    }

    public static int resShortSide(Context c) {
        return sp(c).getInt(KEY_RES, 1080);
    }

    public static int fps(Context c) {
        return sp(c).getInt(KEY_FPS, 30);
    }

    public static int videoBitrate(Context c) {
        return sp(c).getInt(KEY_VBITRATE, 8_000_000);
    }

    public static int audioBitrate(Context c) {
        return sp(c).getInt(KEY_ABITRATE, 128_000);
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
