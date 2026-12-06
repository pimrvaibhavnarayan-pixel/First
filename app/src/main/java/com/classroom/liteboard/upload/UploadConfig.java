package com.classroom.liteboard.upload;

import android.content.Context;

public final class UploadConfig {
    private static final String PREFS = "liteboard_upload_prefs";
    private static final String KEY_WEBHOOK_URL = "apps_script_url";
    private static final String KEY_BRIDGE_TOKEN = "apps_script_token";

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
        return getWebhookUrl(ctx).startsWith("https://");
    }

    public static void saveBridge(Context ctx, String url, String token) {
        ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_WEBHOOK_URL, url == null ? "" : url.trim())
                .putString(KEY_BRIDGE_TOKEN, token == null ? "" : token.trim())
                .apply();
    }
}
