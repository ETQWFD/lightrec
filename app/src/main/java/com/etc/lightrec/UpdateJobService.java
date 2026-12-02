package com.etc.lightrec;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.util.Log;

import java.util.concurrent.TimeUnit;

/**
 * 只在你不用手机的时候干活：设备空闲（息屏静置）+ 正在充电 + 电量不低。
 * 这样检查与下载都不会和你的操作抢资源，也不会突然弹出安装界面。
 */
public class UpdateJobService extends JobService {

    private static final String TAG = "LightRec";
    private static final int JOB_ID = 7301;

    public static void schedule(Context ctx) {
        JobScheduler scheduler = (JobScheduler) ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if (scheduler == null) return;
        try {
            if (scheduler.getPendingJob(JOB_ID) != null) return;
            JobInfo job = new JobInfo.Builder(JOB_ID,
                    new ComponentName(ctx, UpdateJobService.class))
                    .setRequiresDeviceIdle(true)
                    .setRequiresCharging(true)
                    .setRequiresBatteryNotLow(true)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPersisted(true)
                    .setPeriodic(TimeUnit.HOURS.toMillis(6))
                    .build();
            scheduler.schedule(job);
        } catch (Throwable t) {
            Log.w(TAG, "schedule update job failed", t);
        }
    }

    public static void cancel(Context ctx) {
        JobScheduler scheduler = (JobScheduler) ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE);
        if (scheduler != null) {
            scheduler.cancel(JOB_ID);
        }
    }

    @Override
    public boolean onStartJob(JobParameters params) {
        if (!Prefs.autoUpdate(this)) {
            return false;
        }
        UpdateChecker.checkAsync(this, true, (message, hasUpdate) ->
                jobFinished(params, false));
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        return true;
    }
}
