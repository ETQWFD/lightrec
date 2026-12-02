package com.etc.lightrec;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.PixelFormat;
import android.graphics.drawable.Drawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.ImageView;
import android.widget.TextView;

/** 右上角悬浮控制条：计时、暂停/继续、麦克风开关、停止。 */
public class FloatingOverlay implements RecState.Listener {

    private final Context ctx;
    private final WindowManager wm;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private View root;
    private TextView timeView;
    private ImageView micView;
    private ImageView pauseView;

    private WindowManager.LayoutParams params;
    private int screenW;
    private int screenH;

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            if (root == null) return;
            timeView.setText(RecState.elapsedText());
            View dot = root.findViewById(R.id.iv_dot);
            if (dot != null) {
                // 红点随音量轻微呼吸，一眼能看出到底有没有在收音
                float a = 0.35f + Math.min(0.65f, RecState.audioPeak / 120f);
                dot.setAlpha(RecState.paused ? 0.2f : a);
            }
            handler.postDelayed(this, 500);
        }
    };

    public FloatingOverlay(Context ctx) {
        this.ctx = ctx;
        this.wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
    }

    public static boolean canShow(Context ctx) {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(ctx);
    }

    @SuppressLint("ClickableViewAccessibility")
    public void show() {
        if (root != null || wm == null) return;
        if (!canShow(ctx)) return;

        root = LayoutInflater.from(ctx).inflate(R.layout.overlay, null);
        timeView = root.findViewById(R.id.tv_time);
        micView = root.findViewById(R.id.btn_mic);
        pauseView = root.findViewById(R.id.btn_pause);
        View stopView = root.findViewById(R.id.btn_stop);

        DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
        screenW = dm.widthPixels;
        screenH = dm.heightPixels;

        int type = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;

        params = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.TOP | Gravity.START;

        int savedX = Prefs.sp(ctx).getInt(Prefs.KEY_OVERLAY_X, Integer.MIN_VALUE);
        int savedY = Prefs.sp(ctx).getInt(Prefs.KEY_OVERLAY_Y, Integer.MIN_VALUE);
        int defaultY = dp(24) + statusBarHeight();
        params.x = savedX == Integer.MIN_VALUE ? Math.max(0, screenW - dp(210)) : savedX;
        params.y = savedY == Integer.MIN_VALUE ? defaultY : savedY;

        micView.setOnClickListener(v -> {
            boolean next = !RecState.micOn;
            RecordService service = RecordService.getInstance();
            if (service != null) service.toggleMic(next);
        });
        pauseView.setOnClickListener(v -> {
            RecordService service = RecordService.getInstance();
            if (service == null) return;
            if (RecState.paused) service.resumeRecording();
            else service.pauseRecording();
        });
        stopView.setOnClickListener(v -> {
            RecordService service = RecordService.getInstance();
            if (service != null) service.stopRecording();
        });

        root.setOnTouchListener(new View.OnTouchListener() {
            float downX;
            float downY;
            int startX;
            int startY;

            @Override
            public boolean onTouch(View v, MotionEvent event) {
                switch (event.getAction()) {
                    case MotionEvent.ACTION_DOWN:
                        downX = event.getRawX();
                        downY = event.getRawY();
                        startX = params.x;
                        startY = params.y;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        params.x = startX + (int) (event.getRawX() - downX);
                        params.y = startY + (int) (event.getRawY() - downY);
                        params.x = Math.max(0, Math.min(params.x, screenW - dp(40)));
                        params.y = Math.max(0, Math.min(params.y, screenH - dp(40)));
                        try {
                            wm.updateViewLayout(root, params);
                        } catch (Throwable ignored) {
                        }
                        return true;
                    case MotionEvent.ACTION_UP:
                        Prefs.setInt(ctx, Prefs.KEY_OVERLAY_X, params.x);
                        Prefs.setInt(ctx, Prefs.KEY_OVERLAY_Y, params.y);
                        return true;
                    default:
                        return false;
                }
            }
        });

        try {
            wm.addView(root, params);
        } catch (Throwable t) {
            root = null;
            return;
        }

        root.post(() -> {
            if (root == null || params == null) return;
            int w = root.getWidth();
            if (w > 0 && params.x > screenW - w - dp(4)) {
                params.x = screenW - w - dp(4);
                params.y = Math.max(0, params.y);
                try {
                    wm.updateViewLayout(root, params);
                } catch (Throwable ignored) {
                }
            }
        });

        RecState.addListener(this);
        handler.post(ticker);
        syncState();
    }

    public void hide() {
        handler.removeCallbacks(ticker);
        RecState.removeListener(this);
        if (root != null && wm != null) {
            try {
                wm.removeView(root);
            } catch (Throwable ignored) {
            }
        }
        root = null;
    }

    @Override
    public void onStateChanged() {
        handler.post(this::syncState);
    }

    private void syncState() {
        if (root == null) return;
        timeView.setText(RecState.elapsedText());
        if (RecState.micOn) {
            micView.setImageResource(R.drawable.ic_mic_on);
            micView.setAlpha(1f);
        } else {
            micView.setImageResource(R.drawable.ic_mic_off);
            micView.setAlpha(0.55f);
        }
        pauseView.setImageResource(RecState.paused ? R.drawable.ic_play : R.drawable.ic_pause);
        View dot = root.findViewById(R.id.iv_dot);
        if (dot != null) dot.setAlpha(RecState.paused ? 0.35f : 1f);
    }

    private int statusBarHeight() {
        int id = ctx.getResources().getIdentifier("status_bar_height", "dimen", "android");
        if (id > 0) {
            return ctx.getResources().getDimensionPixelSize(id);
        }
        return dp(24);
    }

    private int dp(int v) {
        return (int) (v * ctx.getResources().getDisplayMetrics().density + 0.5f);
    }
}
