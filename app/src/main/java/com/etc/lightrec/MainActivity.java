package com.etc.lightrec;

import android.Manifest;
import android.app.Activity;
import android.app.StatusBarManager;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

/** 主界面：权限、画质参数、更新。 */
public class MainActivity extends Activity {

    private static final int REQ_PROJECTION = 100;
    private static final int REQ_MIC = 101;
    private static final int REQ_NOTIF = 102;

    private TextView tvOverlayState;
    private TextView tvMicState;
    private TextView tvNotifState;
    private TextView tvInstallState;
    private TextView btnOverlay;
    private TextView btnMic;
    private TextView btnNotif;
    private TextView btnInstall;
    private Button btnRecord;
    private TextView tvBitrate;
    private SeekBar sbBitrate;
    private Spinner spRes;
    private Spinner spFps;
    private Spinner spAbit;
    private Spinner spCodec;
    private Switch swMic;
    private Switch swAuto;
    private TextView tvUpdateState;

    private boolean binding = true;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            syncRecordButton();
            if (RecState.running) ui.postDelayed(this, 1000);
        }
    };

    private final RecState.Listener stateListener = () -> runOnUiThread(this::syncRecordButton);

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        tvOverlayState = findViewById(R.id.tv_overlay_state);
        tvMicState = findViewById(R.id.tv_mic_state);
        tvNotifState = findViewById(R.id.tv_notif_state);
        tvInstallState = findViewById(R.id.tv_install_state);
        btnOverlay = findViewById(R.id.btn_overlay);
        btnMic = findViewById(R.id.btn_mic);
        btnNotif = findViewById(R.id.btn_notif);
        btnInstall = findViewById(R.id.btn_install);
        btnRecord = findViewById(R.id.btn_record);
        tvBitrate = findViewById(R.id.tv_bitrate);
        sbBitrate = findViewById(R.id.sb_bitrate);
        spRes = findViewById(R.id.sp_res);
        spFps = findViewById(R.id.sp_fps);
        spAbit = findViewById(R.id.sp_abit);
        spCodec = findViewById(R.id.sp_codec);
        swMic = findViewById(R.id.sw_mic);
        swAuto = findViewById(R.id.sw_auto);
        tvUpdateState = findViewById(R.id.tv_update_state);

        TextView about = findViewById(R.id.tv_about);
        if (about != null) {
            about.setText("应用：轻录 LightRec\n作者：" + AppInfo.AUTHOR + "\n版本：" + AppInfo.VERSION_NAME
                    + "\n实现：纯系统 API，无第三方依赖");
        }
        TextView version = findViewById(R.id.tv_version);
        version.setText("v" + AppInfo.VERSION_NAME + " · 极轻量录屏 · 作者 " + AppInfo.AUTHOR);

        bindSpinner(spRes, R.array.res_entries, new int[]{0, 1080, 720, 480}, Prefs.resShortSide(this));
        bindSpinner(spFps, R.array.fps_entries, new int[]{30, 60, 24}, Prefs.fps(this));
        bindSpinner(spAbit, R.array.abitrate_entries, new int[]{96000, 128000, 192000},
                Prefs.audioBitrate(this));
        bindSpinner(spCodec, R.array.codec_entries, new int[]{0, 1}, Prefs.codec(this));

        int mbps = Prefs.videoBitrate(this) / 1_000_000;
        sbBitrate.setProgress(Math.max(0, Math.min(10, mbps)));
        tvBitrate.setText(mbps <= 0 ? "自动（按分辨率与帧率）" : mbps + " Mbps");
        sbBitrate.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                String text = progress == 0 ? "自动（按分辨率与帧率）" : progress + " Mbps";
                tvBitrate.setText(text);
                if (!binding) Prefs.setInt(MainActivity.this, Prefs.KEY_VBITRATE, progress * 1_000_000);
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
            }
        });

        swMic.setChecked(Prefs.micDefault(this));
        swMic.setOnCheckedChangeListener((b, checked) -> {
            if (!binding) Prefs.setBoolean(MainActivity.this, Prefs.KEY_MIC, checked);
        });

        Switch swStandby = findViewById(R.id.sw_standby);
        if (swStandby != null) {
            swStandby.setChecked(Prefs.standby(this));
            swStandby.setOnCheckedChangeListener((b, checked) -> {
                if (binding) return;
                Prefs.setBoolean(MainActivity.this, Prefs.KEY_STANDBY, checked);
                if (!checked) {
                    startService(new Intent(MainActivity.this, RecordService.class)
                            .setAction(RecordService.ACTION_EXIT_STANDBY));
                }
            });
        }
        TextView btnBattery = findViewById(R.id.btn_battery);
        if (btnBattery != null) {
            btnBattery.setOnClickListener(v -> {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
                    toast("该机型无需设置");
                    return;
                }
                try {
                    safeStart(new Intent(
                            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:" + getPackageName())));
                } catch (Throwable t) {
                    toast("请手动在系统设置里允许后台运行");
                }
            });
        }

        swAuto.setChecked(Prefs.autoUpdate(this));
        swAuto.setOnCheckedChangeListener((b, checked) -> {
            if (binding) return;
            Prefs.setBoolean(MainActivity.this, Prefs.KEY_AUTO_UPDATE, checked);
            if (checked) {
                UpdateJobService.schedule(MainActivity.this);
                toast("将在手机空闲充电时检查更新");
            } else {
                UpdateJobService.cancel(MainActivity.this);
            }
        });

        TextView btnRelease = findViewById(R.id.btn_release);
        if (btnRelease != null) {
            btnRelease.setOnClickListener(v -> {
                if (RecState.running) {
                    toast("请先停止录制");
                    return;
                }
                WarmProjection.clear();
                toast("已释放录屏授权，状态栏图标会消失");
                refreshPermissions();
            });
        }

        btnRecord.setOnClickListener(v -> {
            if (RecState.running) {
                startService(new Intent(this, RecordService.class)
                        .setAction(RecordService.ACTION_STOP));
            } else {
                requestStart();
            }
        });

        btnOverlay.setOnClickListener(v -> {
            Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + getPackageName()));
            safeStart(i);
        });
        btnMic.setOnClickListener(v -> requestPermissions(
                new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MIC));
        btnNotif.setOnClickListener(v -> {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIF);
            }
        });
        btnInstall.setOnClickListener(v -> {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                safeStart(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + getPackageName())));
            }
        });

        findViewById(R.id.btn_tile).setOnClickListener(v -> addTile());
        findViewById(R.id.btn_check).setOnClickListener(v -> {
            tvUpdateState.setText("正在检查更新…");
            UpdateChecker.checkAsync(this, false, new UpdateChecker.Callback() {
                @Override
                public void onResult(String message, boolean hasUpdate) {
                    runOnUiThread(() -> tvUpdateState.setText(message));
                }
            });
        });

        TextView github = findViewById(R.id.tv_github);
        github.setText("开源地址：" + AppInfo.repoUrl());
        github.setOnClickListener(v -> {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("LightRec", AppInfo.repoUrl()));
                toast("开源地址已复制");
            }
        });

        binding = false;
        tvUpdateState.setText("当前版本 " + AppInfo.VERSION_NAME);
        if (Prefs.autoUpdate(this)) {
            UpdateJobService.schedule(this);
        }
    }

    private void bindSpinner(Spinner spinner, int entriesRes, final int[] values, int current) {
        ArrayAdapter<CharSequence> adapter = ArrayAdapter.createFromResource(this, entriesRes,
                android.R.layout.simple_spinner_item);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spinner.setAdapter(adapter);
        int index = 0;
        for (int i = 0; i < values.length; i++) {
            if (values[i] == current) index = i;
        }
        spinner.setSelection(index);
        final String key = entriesRes == R.array.res_entries ? Prefs.KEY_RES
                : entriesRes == R.array.fps_entries ? Prefs.KEY_FPS
                : entriesRes == R.array.codec_entries ? Prefs.KEY_CODEC : Prefs.KEY_ABITRATE;
        spinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (!binding) Prefs.setInt(MainActivity.this, key, values[position]);
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });
    }

    private void requestStart() {
        // 有缓存授权：直接开录，不弹系统授权框
        if (RecordService.startWarmIfPossible(this)) return;
        if (!FloatingOverlay.canShow(this)) {
            toast("请先授予悬浮窗权限");
            safeStart(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + getPackageName())));
            return;
        }
        MediaProjectionManager mpm =
                (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        if (mpm == null) return;
        try {
            startActivityForResult(mpm.createScreenCaptureIntent(), REQ_PROJECTION);
        } catch (Throwable t) {
            toast("无法申请录屏权限：" + t.getMessage());
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_PROJECTION) return;
        if (resultCode != RESULT_OK || data == null) {
            toast("已取消录屏授权");
            return;
        }
        Intent intent = new Intent(this, RecordService.class)
                .setAction(RecordService.ACTION_START)
                .putExtra(RecordService.EXTRA_RESULT_CODE, resultCode)
                .putExtra(RecordService.EXTRA_RESULT_DATA, data)
                .putExtra(RecordService.EXTRA_MIC, swMic.isChecked());
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent);
        } else {
            startService(intent);
        }
    }

    private void addTile() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            StatusBarManager sbm = getSystemService(StatusBarManager.class);
            if (sbm != null) {
                try {
                    sbm.requestAddTileService(
                            new android.content.ComponentName(this, QsTileService.class),
                            getString(R.string.tile_label),
                            android.graphics.drawable.Icon.createWithResource(this, R.drawable.ic_tile),
                            getMainExecutor(),
                            result -> toast(result == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED
                                    ? "已添加到快捷开关" : "请手动在通知栏下拉编辑中添加"));
                    return;
                } catch (Throwable ignored) {
                }
            }
        }
        toast("下拉通知栏 → 点「编辑」→ 把「轻录屏」拖进快捷开关");
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshPermissions();
        RecState.addListener(stateListener);
        syncRecordButton();
        ui.removeCallbacks(ticker);
        ui.post(ticker);
        if (RecState.running) {
            tvUpdateState.setText("正在录屏 " + RecState.elapsedText());
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        RecState.removeListener(stateListener);
        ui.removeCallbacks(ticker);
    }

    private void syncRecordButton() {
        btnRecord.setText(RecState.running ? "停止录屏 " + RecState.elapsedText() : "开始录屏");
    }

    private void refreshPermissions() {
        boolean overlay = FloatingOverlay.canShow(this);
        setRow(tvOverlayState, btnOverlay, "悬浮窗权限", overlay);

        boolean mic = checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;
        setRow(tvMicState, btnMic, "麦克风权限", mic);

        boolean notif = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU
                || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED;
        setRow(tvNotifState, btnNotif, "通知权限", notif);
        btnNotif.setVisibility(Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                ? View.VISIBLE : View.GONE);

        boolean install = Build.VERSION.SDK_INT < Build.VERSION_CODES.O
                || getPackageManager().canRequestPackageInstalls();
        setRow(tvInstallState, btnInstall, "安装新版本", install);
        btnInstall.setVisibility(Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? View.VISIBLE : View.GONE);
    }

    private void setRow(TextView label, TextView button, String name, boolean granted) {
        label.setText(name + (granted ? "：已授权" : "：未授权"));
        label.setTextColor(granted ? 0xFFECEDEF : 0xFFFF9F0A);
        button.setText(granted ? "已开启" : "去授权");
        button.setAlpha(granted ? 0.55f : 1f);
    }

    private void safeStart(Intent intent) {
        try {
            startActivity(intent);
        } catch (Throwable t) {
            toast("无法打开系统设置");
        }
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }
}
