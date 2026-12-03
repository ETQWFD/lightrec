package com.etc.lightrec;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.util.Log;

import java.io.File;
import java.io.FileDescriptor;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** 录屏前台服务：把 MediaProjection 交给引擎，并维护通知栏与悬浮窗。 */
public class RecordService extends Service {

    private static final String TAG = "LightRec";
    public static final String ACTION_START = "com.etc.lightrec.action.START";
    public static final String ACTION_STOP = "com.etc.lightrec.action.STOP";
    public static final String ACTION_PAUSE = "com.etc.lightrec.action.PAUSE";
    public static final String ACTION_RESUME = "com.etc.lightrec.action.RESUME";
    public static final String ACTION_TOGGLE_MIC = "com.etc.lightrec.action.TOGGLE_MIC";
    public static final String ACTION_STANDBY = "com.etc.lightrec.action.STANDBY";
    public static final String ACTION_EXIT_STANDBY = "com.etc.lightrec.action.EXIT_STANDBY";
    public static final String EXTRA_RESULT_CODE = "result_code";
    public static final String EXTRA_RESULT_DATA = "result_data";
    public static final String EXTRA_MIC = "mic";
    public static final String EXTRA_WARM = "warm";

    private static final int NOTIF_ID = 1001;
    private static final String CHANNEL_ID = "record";
    private static final String CHANNEL_STANDBY = "standby";

    private static RecordService instance;

    private RecorderEngine engine;
    private FloatingOverlay overlay;
    private final Handler main = new Handler(Looper.getMainLooper());

    private Uri outputUri;
    private File outputFile;
    private ParcelFileDescriptor outputPfd;
    private boolean stopping;
    private boolean foreground;
    private boolean standby;
    private String lastError;

    private final RecState.Listener stateListener = this::updateNotification;

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            updateNotification();
            if (RecState.running) main.postDelayed(this, 1000);
        }
    };

    public static RecordService getInstance() {
        return instance;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        createChannel();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_START.equals(action)) {
            standby = false;
            startForegroundSafely(false);
            int code = intent.getIntExtra(EXTRA_RESULT_CODE, 0);
            Intent data = intent.getParcelableExtra(EXTRA_RESULT_DATA);
            boolean mic = intent.getBooleanExtra(EXTRA_MIC, Prefs.micDefault(this));
            boolean warm = intent.getBooleanExtra(EXTRA_WARM, false);
            startRecording(code, data, mic, warm);
            return START_NOT_STICKY;
        }
        if (ACTION_STOP.equals(action)) {
            stopRecording();
            return START_NOT_STICKY;
        }
        if (ACTION_PAUSE.equals(action)) {
            pauseRecording();
            return START_NOT_STICKY;
        }
        if (ACTION_RESUME.equals(action)) {
            resumeRecording();
            return START_NOT_STICKY;
        }
        if (ACTION_TOGGLE_MIC.equals(action)) {
            toggleMic(!RecState.micOn);
            return START_NOT_STICKY;
        }
        if (ACTION_STANDBY.equals(action)) {
            enterStandby();
            return START_STICKY;
        }
        if (ACTION_EXIT_STANDBY.equals(action)) {
            standby = false;
            WarmProjection.clear();
            stopSelfSafely();
            return START_NOT_STICKY;
        }
        // 服务被系统重建：如果还留着录屏授权，回到待命而不是直接退出
        if (!RecState.running) {
            if (Prefs.standby(this) && WarmProjection.has()) {
                enterStandby();
                return START_STICKY;
            }
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    // ------------------------------------------------------------ 录制流程

    private void startRecording(int resultCode, Intent data, boolean micWanted, boolean warm) {
        if (RecState.running || engine != null) return;

        MediaProjection projection = null;
        if (warm) {
            // 复用上次的授权：完全不弹系统授权框，点一下就开始录
            projection = WarmProjection.take();
            if (projection == null) {
                requestConsent();
                stopSelfSafely();
                return;
            }
        } else {
            if (resultCode == 0 || data == null) {
                toast("没有拿到录屏授权，请重新开始");
                stopSelfSafely();
                return;
            }
        }

        RecConfig cfg = RecConfig.fromPrefs(this);
        cfg.micEnabled = micWanted && hasMicPermission();
        RecState.micOn = cfg.micEnabled;

        try {
            openOutput();
        } catch (Throwable t) {
            Log.e(TAG, "open output failed", t);
            toast("无法创建视频文件：" + t.getMessage());
            stopSelfSafely();
            return;
        }

        if (!warm) {
            MediaProjectionManager mpm =
                    (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
            try {
                projection = mpm.getMediaProjection(resultCode, data);
            } catch (Throwable t) {
                Log.e(TAG, "getMediaProjection failed", t);
                projection = null;
            }
            if (projection == null) {
                toast("录屏授权失效，请重试");
                closeOutput(true);
                stopSelfSafely();
                return;
            }
        }

        FileDescriptor fd = outputPfd.getFileDescriptor();
        engine = new RecorderEngine(this, cfg, message -> {
            lastError = message;
            main.post(() -> {
                toast(message);
                stopRecording();
            });
        });

        engine.setKeepProjection(true);
        try {
            engine.start(projection, fd);
        } catch (Throwable t) {
            Log.e(TAG, "engine start failed", t);
            try {
                engine.stop();
            } catch (Throwable ignored) {
            }
            engine = null;
            closeOutput(true);
            if (warm) {
                // 缓存授权失效（例如系统刚回收），退回弹一次授权
                WarmProjection.clear();
                toast("录屏授权已失效，请确认系统弹窗后重试");
                requestConsent();
            } else {
                toast("启动录屏失败：" + t.getMessage());
            }
            stopSelfSafely();
            return;
        }

        standby = false;
        RecState.onStart(cfg.micEnabled);
        RecState.addListener(stateListener);
        overlay = new FloatingOverlay(this);
        overlay.show();

        updateNotification();
        main.post(ticker);
        startForegroundSafely(true);
        Log.i(TAG, "recording started " + cfg.width + "x" + cfg.height + " @" + cfg.fps
                + " " + cfg.videoBitrate + "bps mic=" + cfg.micEnabled);
    }

    /** 待命：保持住录屏授权，下拉开关随时零弹窗开录。 */
    private void enterStandby() {
        if (RecState.running || engine != null) return;
        if (!Prefs.standby(this) || !WarmProjection.has()) {
            stopSelfSafely();
            return;
        }
        if (standby) return;
        standby = true;
        startForegroundSafely(true);
        updateNotification();
        try {
            // 再发一次 STICKY 启动：进程被系统回收后会自动回到待命，授权不丢
            startService(new Intent(this, RecordService.class).setAction(ACTION_STANDBY));
        } catch (Throwable ignored) {
        }
        Log.i(TAG, "standby");
    }

    public void pauseRecording() {
        if (engine == null || !RecState.running) return;
        engine.pause();
        updateNotification();
    }

    public void resumeRecording() {
        if (engine == null || !RecState.running) return;
        engine.resume();
        updateNotification();
    }

    public void toggleMic(boolean on) {
        if (engine == null) return;
        if (on && !hasMicPermission()) {
            toast("没有麦克风权限");
            return;
        }
        engine.setMicEnabled(on);
        updateNotification();
    }

    public void stopRecording() {
        if (stopping) return;
        if (engine == null && !RecState.running) {
            stopSelfSafely();
            return;
        }
        stopping = true;
        main.removeCallbacks(ticker);
        final RecorderEngine e = engine;
        engine = null;
        new Thread(() -> {
            boolean ok = false;
            int peak = 0;
            try {
                if (e != null) {
                    e.stop();
                    ok = e.hasData();
                    peak = e.maxAudioPeak();
                }
            } catch (Throwable t) {
                Log.w(TAG, "stop failed", t);
            }
            final boolean saved = ok;
            final int maxPeak = peak;
            main.post(() -> finish(saved, maxPeak));
        }, "lr-stop").start();
    }

    private void finish(boolean saved, int maxPeak) {
        long durationMs = RecState.elapsedMs();
        RecState.onStop();
        RecState.removeListener(stateListener);
        if (overlay != null) {
            overlay.hide();
            overlay = null;
        }
        String path = closeOutput(!saved);
        if (saved) {
            RecState.lastSavedPath = path;
            toast("已保存到相册" + (durationMs > 0 ? "（" + (durationMs / 1000) + " 秒）" : ""));
            if (maxPeak < 300) {
                main.postDelayed(() -> toast("这段完全没录到声音：请确认手机没静音，或该机型限制了内部声音录制"), 1800);
            }
        } else if (lastError == null) {
            toast("录制时间太短，已丢弃");
        }
        if (Prefs.standby(this) && WarmProjection.has()) {
            enterStandby();
        } else {
            stopSelfSafely();
        }
    }

    // ------------------------------------------------------------ 文件

    private void openOutput() throws Exception {
        String name = "LightRec_" + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
                .format(new Date()) + ".mp4";
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContentValues values = new ContentValues();
            values.put(MediaStore.Video.Media.DISPLAY_NAME, name);
            values.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
            values.put(MediaStore.Video.Media.RELATIVE_PATH,
                    Environment.DIRECTORY_MOVIES + "/" + AppInfo.APP_NAME);
            values.put(MediaStore.Video.Media.IS_PENDING, 1);
            outputUri = getContentResolver().insert(
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values);
            if (outputUri == null) throw new IllegalStateException("MediaStore 插入失败");
            outputPfd = getContentResolver().openFileDescriptor(outputUri, "rw");
            if (outputPfd == null) throw new IllegalStateException("无法打开输出文件");
        } else {
            File dir = new File(getExternalFilesDir(Environment.DIRECTORY_MOVIES), "");
            if (!dir.exists()) dir.mkdirs();
            outputFile = new File(dir, name);
            outputPfd = ParcelFileDescriptor.open(outputFile,
                    ParcelFileDescriptor.MODE_CREATE | ParcelFileDescriptor.MODE_READ_WRITE
                            | ParcelFileDescriptor.MODE_TRUNCATE);
        }
    }

    private String closeOutput(boolean delete) {
        String path = null;
        try {
            if (outputPfd != null) {
                outputPfd.close();
            }
        } catch (Throwable ignored) {
        }
        outputPfd = null;
        if (outputUri != null) {
            if (delete) {
                try {
                    getContentResolver().delete(outputUri, null, null);
                } catch (Throwable ignored) {
                }
                path = null;
            } else {
                ContentValues v = new ContentValues();
                v.put(MediaStore.Video.Media.IS_PENDING, 0);
                try {
                    getContentResolver().update(outputUri, v, null, null);
                } catch (Throwable ignored) {
                }
                path = "相册/影片/" + AppInfo.APP_NAME;
            }
            outputUri = null;
        } else if (outputFile != null) {
            if (delete) {
                //noinspection ResultOfMethodCallIgnored
                outputFile.delete();
                path = null;
            } else {
                path = outputFile.getAbsolutePath();
            }
            outputFile = null;
        }
        return path;
    }

    // ------------------------------------------------------------ 通知

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm == null) return;
            NotificationChannel channel = new NotificationChannel(CHANNEL_ID,
                    getString(R.string.channel_record), NotificationManager.IMPORTANCE_LOW);
            channel.setShowBadge(false);
            channel.setSound(null, null);
            nm.createNotificationChannel(channel);
            NotificationChannel standbyChannel = new NotificationChannel(CHANNEL_STANDBY,
                    "待命状态", NotificationManager.IMPORTANCE_MIN);
            standbyChannel.setShowBadge(false);
            standbyChannel.setSound(null, null);
            standbyChannel.setLockscreenVisibility(Notification.VISIBILITY_SECRET);
            nm.createNotificationChannel(standbyChannel);
        }
    }

    private void startForegroundSafely(boolean recording) {
        if (foreground && !recording) {
            // 已有通知，无需重复
        }
        Notification notification = buildNotification();
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                int type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION;
                // 麦克风前台类型从 Android 11(30) 才有，低版本传入未知位会被系统拒绝
                if (hasMicPermission() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
                }
                startForeground(NOTIF_ID, notification, type);
            } else {
                startForeground(NOTIF_ID, notification);
            }
            foreground = true;
        } catch (Throwable t) {
            Log.e(TAG, "startForeground failed", t);
        }
    }

    private Notification buildNotification() {
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent content = PendingIntent.getActivity(this, 10, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        if (standby && !RecState.running) {
            Notification.Builder sb = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    ? new Notification.Builder(this, CHANNEL_STANDBY)
                    : new Notification.Builder(this);
            sb.setContentTitle("轻录 · 待命中")
                    .setContentText("点下拉开关即可开录，不用再授权")
                    .setSmallIcon(R.drawable.ic_tile)
                    .setContentIntent(content)
                    .setOngoing(true)
                    .setOnlyAlertOnce(true)
                    .setShowWhen(false)
                    .setPriority(Notification.PRIORITY_MIN);
            Intent exit = new Intent(this, RecordService.class).setAction(ACTION_EXIT_STANDBY);
            sb.addAction(new Notification.Action.Builder(
                    android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_stop),
                    "退出待命", PendingIntent.getService(this, 25, exit,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE)).build());
            return sb.build();
        }

        String title;
        if (!RecState.running) {
            title = getString(R.string.notif_recording);
        } else if (RecState.paused) {
            title = getString(R.string.notif_paused) + " · " + RecState.elapsedText();
        } else {
            title = getString(R.string.notif_recording) + " · " + RecState.elapsedText();
        }

        Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        builder.setContentTitle(title)
                .setSmallIcon(R.drawable.ic_tile)
                .setContentIntent(content)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setPriority(Notification.PRIORITY_LOW);

        if (RecState.running) {
            if (RecState.paused) {
                builder.addAction(new Notification.Action.Builder(
                        android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_play),
                        getString(R.string.action_resume), serviceIntent(ACTION_RESUME, 21)).build());
            } else {
                builder.addAction(new Notification.Action.Builder(
                        android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_pause),
                        getString(R.string.action_pause), serviceIntent(ACTION_PAUSE, 22)).build());
            }
            builder.addAction(new Notification.Action.Builder(
                    android.graphics.drawable.Icon.createWithResource(this,
                            RecState.micOn ? R.drawable.ic_mic_on : R.drawable.ic_mic_off),
                    RecState.micOn ? getString(R.string.action_mic_off) : getString(R.string.action_mic_on),
                    serviceIntent(ACTION_TOGGLE_MIC, 23)).build());
            builder.addAction(new Notification.Action.Builder(
                    android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_stop),
                    getString(R.string.action_stop), serviceIntent(ACTION_STOP, 24)).build());
        }
        return builder.build();
    }

    private PendingIntent serviceIntent(String action, int req) {
        Intent i = new Intent(this, RecordService.class).setAction(action);
        return PendingIntent.getService(this, req, i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    private void updateNotification() {
        if (!foreground) return;
        try {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.notify(NOTIF_ID, buildNotification());
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------------------ 杂项

    /**
     * 下拉快捷开关/主界面按钮的统一入口：有缓存授权就直接开录（无任何弹窗），
     * 否则走一次性授权页。
     *
     * @return true 表示已经在无弹窗的情况下开始录制
     */
    public static boolean startWarmIfPossible(Context ctx) {
        if (RecState.running || !WarmProjection.has()) return false;
        if (!FloatingOverlay.canShow(ctx)) return false;
        Intent i = new Intent(ctx, RecordService.class)
                .setAction(ACTION_START)
                .putExtra(EXTRA_WARM, true)
                .putExtra(EXTRA_MIC, Prefs.micDefault(ctx));
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(i);
            } else {
                ctx.startService(i);
            }
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "warm start failed", t);
            return false;
        }
    }

    private void requestConsent() {
        try {
            Intent i = new Intent(this, CaptureRequestActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Throwable ignored) {
        }
    }

    private boolean hasMicPermission() {
        return checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                == android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    private void stopSelfSafely() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE);
            } else {
                stopForeground(true);
            }
        } catch (Throwable ignored) {
        }
        foreground = false;
        stopSelf();
    }

    private void toast(String msg) {
        main.post(() -> android.widget.Toast.makeText(getApplicationContext(), msg,
                android.widget.Toast.LENGTH_SHORT).show());
    }

    @Override
    public void onDestroy() {
        RecState.removeListener(stateListener);
        if (overlay != null) {
            overlay.hide();
            overlay = null;
        }
        if (engine != null) {
            final RecorderEngine e = engine;
            engine = null;
            new Thread(() -> {
                try {
                    e.stop();
                } catch (Throwable ignored) {
                }
            }, "lr-destroy").start();
        }
        closeOutput(true);
        if (RecState.running) {
            RecState.onStop();
        }
        standby = false;
        instance = null;
        super.onDestroy();
    }
}
