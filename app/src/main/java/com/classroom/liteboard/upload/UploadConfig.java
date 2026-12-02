package com.classroom.liteboard.upload;

import android.content.Context;

/**
 * Stores optional user-configured Apps Script upload bridge settings in private prefs.
 * No credentials or passwords are ever hardcoded in the APK.
 */
public final class UploadConfig {
    private static final String PREFS = "liteboard_upload_prefs";
    private static final String KEY_WEBHOOK_URL = "apps_script_url";
    private static final String KEY_BRIDGE_TOKEN = "apps_script_token";
    private static final String KEY_LAST_SLOT_MS = "last_scheduled_slot_ms";

    private UploadConfig() {}

    public static String getWebhookUrl(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_WEBHOOK_URL, "").trim();
    }

    public static String getBridgeToken(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_BRIDGE_TOKEN, "").trim();
    }

    public static boolean isBridgeConfigured(Context ctx) {
        String url = getWebhookUrl(ctx);
        return url.startsWith("https://");
    }

    public static void saveBridge(Context ctx, String url, String token) {
        ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_WEBHOOK_URL, url == null ? "" : url.trim())
                .putString(KEY_BRIDGE_TOKEN, token == null ? "" : token.trim())
                .apply();
    }

    public static long getLastProcessedSlotMs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getLong(KEY_LAST_SLOT_MS, 0L);
    }

    public static void setLastProcessedSlotMs(Context ctx, long slotMs) {
        ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putLong(KEY_LAST_SLOT_MS, slotMs)
                .apply();
    }
}
