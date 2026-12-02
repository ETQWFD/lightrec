package com.etc.lightrec;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/** 从 GitHub Release 检查新版本，并在后台悄悄下载 APK。 */
public final class UpdateChecker {

    private static final String TAG = "LightRec";
    private static final String CHANNEL_ID = "update";
    private static final int NOTIF_ID = 2001;

    public interface Callback {
        void onResult(String message, boolean hasUpdate);
    }

    private UpdateChecker() {
    }

    public static File updateDir(Context ctx) {
        File dir = new File(ctx.getCacheDir(), "update");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    public static void checkAsync(Context ctx, boolean silent, Callback callback) {
        final Context app = ctx.getApplicationContext();
        new Thread(() -> {
            String message;
            boolean hasUpdate = false;
            try {
                Release release = fetchLatest();
                if (release == null) {
                    message = "暂无发布版本";
                } else if (compareVersion(release.version, AppInfo.VERSION_NAME) <= 0) {
                    message = "当前已是最新版本 v" + AppInfo.VERSION_NAME;
                } else {
                    hasUpdate = true;
                    if (release.apkUrl == null) {
                        message = "发现新版本 v" + release.version + "（该版本未附带安装包）";
                    } else {
                        File apk = download(app, release);
                        if (apk == null) {
                            message = "发现新版本 v" + release.version + "，下载失败";
                        } else {
                            message = "发现新版本 v" + release.version + "，已下载完成";
                            if (silent) {
                                notifyReady(app, release.version, apk);
                            } else {
                                InstallReceiver.install(app, apk);
                            }
                        }
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "update check failed", t);
                message = "检查更新失败：" + t.getMessage();
            }
            Prefs.setInt(app, Prefs.KEY_LAST_UPDATE_CHECK, (int) (System.currentTimeMillis() / 1000));
            if (callback != null) {
                final String m = message;
                final boolean u = hasUpdate;
                new android.os.Handler(android.os.Looper.getMainLooper())
                        .post(() -> callback.onResult(m, u));
            }
        }, "lr-update").start();
    }

    private static final class Release {
        String version;
        String apkUrl;
    }

    private static Release fetchLatest() throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(AppInfo.latestReleaseApi()).openConnection();
        conn.setConnectTimeout(12000);
        conn.setReadTimeout(12000);
        conn.setRequestProperty("Accept", "application/vnd.github+json");
        conn.setRequestProperty("User-Agent", "LightRec/" + AppInfo.VERSION_NAME);
        int code = conn.getResponseCode();
        if (code == 404) {
            conn.disconnect();
            return null;
        }
        if (code != 200) {
            conn.disconnect();
            throw new IllegalStateException("HTTP " + code);
        }
        StringBuilder sb = new StringBuilder();
        try (InputStream in = new BufferedInputStream(conn.getInputStream())) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) sb.append(new String(buf, 0, n, "UTF-8"));
        } finally {
            conn.disconnect();
        }
        JSONObject json = new JSONObject(sb.toString());
        Release r = new Release();
        r.version = json.optString("tag_name", "").trim();
        if (r.version.startsWith("v") || r.version.startsWith("V")) {
            r.version = r.version.substring(1);
        }
        JSONArray assets = json.optJSONArray("assets");
        if (assets != null) {
            for (int i = 0; i < assets.length(); i++) {
                JSONObject a = assets.getJSONObject(i);
                String name = a.optString("name", "");
                if (name.toLowerCase().endsWith(".apk")) {
                    r.apkUrl = a.optString("browser_download_url", null);
                    break;
                }
            }
        }
        return r;
    }

    private static File download(Context ctx, Release release) {
        File target = new File(updateDir(ctx), "LightRec-" + release.version + ".apk");
        File tmp = new File(updateDir(ctx), "download.tmp");
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(release.apkUrl).openConnection();
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(30000);
            conn.setRequestProperty("User-Agent", "LightRec/" + AppInfo.VERSION_NAME);
            conn.setInstanceFollowRedirects(true);
            int code = conn.getResponseCode();
            if (code != 200) return null;
            try (InputStream in = new BufferedInputStream(conn.getInputStream());
                 FileOutputStream out = new FileOutputStream(tmp)) {
                byte[] buf = new byte[32768];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                }
            }
            if (tmp.length() < 1024) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                return null;
            }
            if (target.exists()) {
                //noinspection ResultOfMethodCallIgnored
                target.delete();
            }
            if (!tmp.renameTo(target)) {
                return tmp;
            }
            // 清理旧包
            File[] old = updateDir(ctx).listFiles();
            if (old != null) {
                for (File f : old) {
                    if (!f.equals(target)) {
                        //noinspection ResultOfMethodCallIgnored
                        f.delete();
                    }
                }
            }
            return target;
        } catch (Throwable t) {
            Log.w(TAG, "download failed", t);
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static void notifyReady(Context ctx, String version, File apk) {
        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(CHANNEL_ID,
                    ctx.getString(R.string.channel_update), NotificationManager.IMPORTANCE_DEFAULT);
            nm.createNotificationChannel(channel);
        }
        Intent install = InstallReceiver.installIntent(ctx, apk);
        PendingIntent pi = PendingIntent.getActivity(ctx, 40, install,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(ctx, CHANNEL_ID)
                : new Notification.Builder(ctx);
        b.setSmallIcon(R.drawable.ic_tile)
                .setContentTitle("轻录 v" + version + " 已下载")
                .setContentText("点一下即可安装，全程后台完成，不打断你")
                .setAutoCancel(true)
                .setContentIntent(pi);
        try {
            nm.notify(NOTIF_ID, b.build());
        } catch (Throwable ignored) {
        }
    }

    static int compareVersion(String a, String b) {
        String[] pa = a.split("[^0-9]");
        String[] pb = b.split("[^0-9]");
        int len = Math.max(pa.length, pb.length);
        for (int i = 0; i < len; i++) {
            int va = i < pa.length && !pa[i].isEmpty() ? Integer.parseInt(pa[i]) : 0;
            int vb = i < pb.length && !pb[i].isEmpty() ? Integer.parseInt(pb[i]) : 0;
            if (va != vb) return va > vb ? 1 : -1;
        }
        return 0;
    }
}
