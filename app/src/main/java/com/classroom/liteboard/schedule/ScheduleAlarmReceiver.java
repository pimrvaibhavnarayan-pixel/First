package com.classroom.liteboard.schedule;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.PowerManager;
import com.classroom.liteboard.export.ExportCoordinator;
import com.classroom.liteboard.upload.UploadConfig;

/**
 * Fires silently at each Mon-Fri IST slot (10:35, 11:15, 13:00, 14:30, 15:10, and 16:45 junk sweep).
 * Uses goAsync() + short WakeLock on a worker thread so Android 8.0 never blocks it or lags writing.
 */
public final class ScheduleAlarmReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(final Context context, Intent intent) {
        final Context appCtx = context.getApplicationContext();
        final String label = intent != null && intent.hasExtra(PeriodSchedule.EXTRA_PERIOD_LABEL)
                ? intent.getStringExtra(PeriodSchedule.EXTRA_PERIOD_LABEL)
                : "Scheduled";
        final long slotMs = intent != null
                ? intent.getLongExtra(PeriodSchedule.EXTRA_SLOT_MS, System.currentTimeMillis())
                : System.currentTimeMillis();

        PeriodSchedule.scheduleNextAlarm(appCtx);
        UploadConfig.setLastProcessedSlotMs(appCtx, slotMs);

        final PendingResult pendingResult = goAsync();
        PowerManager.WakeLock wl = null;
        try {
            PowerManager pm = (PowerManager) appCtx.getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LiteBoard:PdfExportLock");
                wl.acquire(15_000L);
            }
        } catch (Throwable ignored) {
        }

        final PowerManager.WakeLock wakeLockRef = wl;
        ExportCoordinator.runExportAsync(appCtx, label, new ExportCoordinator.ExportCallback() {
            @Override
            public void onExportFinished(boolean exported, String message) {
                try {
                    if (wakeLockRef != null && wakeLockRef.isHeld()) {
                        wakeLockRef.release();
                    }
                } catch (Throwable ignored) {
                } finally {
                    try {
                        pendingResult.finish();
                    } catch (Throwable ignored) {
                    }
                }
            }
        });
    }
}
