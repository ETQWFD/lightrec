package com.etc.lightrec;

import android.content.Intent;
import android.graphics.drawable.Icon;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

/** 下拉通知栏里的「轻录屏」快捷开关。 */
public class QsTileService extends TileService {

    private final RecState.Listener listener = this::refresh;

    @Override
    public void onStartListening() {
        super.onStartListening();
        RecState.addListener(listener);
        refresh();
    }

    @Override
    public void onStopListening() {
        RecState.removeListener(listener);
        super.onStopListening();
    }

    private void refresh() {
        new android.os.Handler(getMainLooper()).post(this::applyState);
    }

    private void applyState() {
        Tile tile = getQsTile();
        if (tile == null) return;
        if (RecState.running) {
            tile.setState(RecState.paused ? Tile.STATE_INACTIVE : Tile.STATE_ACTIVE);
            tile.setLabel(RecState.paused ? "轻录 · 已暂停" : "轻录 " + RecState.elapsedText());
        } else {
            tile.setState(Tile.STATE_INACTIVE);
            tile.setLabel("轻录屏");
        }
        try {
            tile.setIcon(Icon.createWithResource(this, R.drawable.ic_tile));
        } catch (Throwable ignored) {
        }
        tile.updateTile();
    }

    @Override
    public void onClick() {
        super.onClick();
        if (RecState.running) {
            unlockAndRun(() -> startService(new Intent(this, RecordService.class)
                    .setAction(RecordService.ACTION_STOP)));
        } else {
            // 有缓存授权时直接开录，完全不弹窗
            if (RecordService.startWarmIfPossible(this)) return;
            Intent i = new Intent(this, CaptureRequestActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            try {
                // targetSdk 34 起 Intent 版本会抛 UnsupportedOperationException，统一用 PendingIntent
                startActivityAndCollapse(android.app.PendingIntent.getActivity(this, 31, i,
                        android.app.PendingIntent.FLAG_UPDATE_CURRENT
                                | android.app.PendingIntent.FLAG_IMMUTABLE));
            } catch (Throwable t) {
                startActivity(i);
            }
        }
    }
}
