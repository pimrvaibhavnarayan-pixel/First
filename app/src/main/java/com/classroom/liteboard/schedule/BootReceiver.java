package com.classroom.liteboard.schedule;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import com.classroom.liteboard.upload.UploadQueueManager;

/**
 * Restores Mon-Fri IST export alarms after board reboot or timezone changes,
 * sweeps any prior-day/after-3:10 PM slides into otherTeacherJunk, and retries pending uploads.
 */
public final class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null || intent.getAction() == null) return;
        try {
            PeriodSchedule.scheduleNextAlarm(context);
            PeriodSchedule.catchUpMissedSlotIfNeeded(context);
            UploadQueueManager.tryUploadPendingAsync(context);
        } catch (Throwable ignored) {
        }
    }
}
