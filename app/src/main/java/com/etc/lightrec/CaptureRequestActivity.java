package com.etc.lightrec;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.widget.Toast;

/** 从快捷开关/通知栏启动时用的透明中转页：只负责申请录屏授权。 */
public class CaptureRequestActivity extends Activity {

    private static final int REQ_PROJECTION = 200;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (RecState.running) {
            startService(new Intent(this, RecordService.class)
                    .setAction(RecordService.ACTION_STOP));
            finish();
            return;
        }
        if (RecordService.startWarmIfPossible(this)) {
            finish();
            return;
        }
        if (!FloatingOverlay.canShow(this)) {
            Toast.makeText(this, "请先在「轻录」里授予悬浮窗权限", Toast.LENGTH_LONG).show();
            finish();
            return;
        }
        MediaProjectionManager mpm =
                (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        if (mpm == null) {
            finish();
            return;
        }
        try {
            startActivityForResult(mpm.createScreenCaptureIntent(), REQ_PROJECTION);
        } catch (Throwable t) {
            Toast.makeText(this, "无法申请录屏权限：" + t.getMessage(), Toast.LENGTH_LONG).show();
            finish();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_PROJECTION && resultCode == RESULT_OK && data != null) {
            Intent intent = new Intent(this, RecordService.class)
                    .setAction(RecordService.ACTION_START)
                    .putExtra(RecordService.EXTRA_RESULT_CODE, resultCode)
                    .putExtra(RecordService.EXTRA_RESULT_DATA, data)
                    .putExtra(RecordService.EXTRA_MIC, Prefs.micDefault(this));
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent);
            } else {
                startService(intent);
            }
        }
        finish();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
    }
}
