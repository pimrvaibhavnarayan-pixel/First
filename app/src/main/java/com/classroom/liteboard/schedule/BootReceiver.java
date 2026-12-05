package com.classroom.liteboard.schedule;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import com.classroom.liteboard.upload.UploadQueueManager;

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
