package com.etc.lightrec;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.widget.Toast;

import java.io.File;

/** 处理 APK 安装（含安装权限引导），并在升级完成后清理安装包缓存。 */
public class InstallReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) return;
        if (Intent.ACTION_MY_PACKAGE_REPLACED.equals(intent.getAction())) {
            File dir = UpdateChecker.updateDir(context);
            File[] files = dir.listFiles();
            if (files != null) {
                for (File f : files) {
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                }
            }
        }
    }

    static Uri apkUri(Context ctx, File apk) {
        return new Uri.Builder()
                .scheme("content")
                .authority(ctx.getPackageName() + ".apkprovider")
                .appendPath(apk.getName())
                .build();
    }

    static Intent installIntent(Context ctx, File apk) {
        return new Intent(Intent.ACTION_VIEW)
                .setDataAndType(apkUri(ctx, apk), "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
    }

    static void install(Context ctx, File apk) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                && !ctx.getPackageManager().canRequestPackageInstalls()) {
            try {
                ctx.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + ctx.getPackageName()))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                Toast.makeText(ctx, "允许安装未知应用后，点通知即可安装", Toast.LENGTH_LONG).show();
            } catch (Throwable ignored) {
            }
            return;
        }
        try {
            ctx.startActivity(installIntent(ctx, apk));
        } catch (Throwable t) {
            Toast.makeText(ctx, "安装器启动失败", Toast.LENGTH_SHORT).show();
        }
    }
}
