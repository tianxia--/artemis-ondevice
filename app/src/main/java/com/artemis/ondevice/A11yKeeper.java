package com.artemis.ondevice;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.provider.Settings;
import android.text.TextUtils;

/**
 * Getting the accessibility service back after the system turned it off (the app was
 * force-stopped, or a phone manager cleaned it up).
 *
 * <p>For everyone: {@link #settingsIntent} opens this app's own entry in accessibility settings,
 * so turning it back on is one switch; the service posts a notification with it when it is
 * turned off ({@link #notifyOff}), and Home shows it while it is off.
 *
 * <p>For development only: with WRITE_SECURE_SETTINGS granted over adb ({@code adb shell pm grant
 * com.artemis.ondevice android.permission.WRITE_SECURE_SETTINGS}, kept across updates, lost on
 * uninstall), {@link #ensure} turns it back on by itself when the app starts. The app never asks
 * users for this. Only this app's own service is written; other enabled services are kept.
 */
final class A11yKeeper {

    private static final String CHANNEL_ID = "artemis_a11y";
    private static final int NOTIFICATION_ID = 41;
    /** On MainActivity's intent: show {@link #openSettings}'s guide (the notification opens it). */
    static final String EXTRA_GUIDE = "a11y_guide";

    private A11yKeeper() {}

    /**
     * The accessibility list, asking it to highlight this app's service. Apps cannot open a
     * service's own page (that needs a system permission), and some phones (Huawei) ignore the
     * highlight, so {@link #openSettings} says where to tap first.
     */
    static Intent settingsIntent(Context ctx) {
        String key = component(ctx);
        Bundle args = new Bundle();
        args.putString(":settings:fragment_args_key", key);
        return new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                .putExtra(":settings:fragment_args_key", key)
                .putExtra(":settings:show_fragment_args", args);
    }

    /** Says where the switch is (it is a few levels down on most phones), then opens the list. */
    static void openSettings(android.app.Activity activity) {
        new com.google.android.material.dialog.MaterialAlertDialogBuilder(activity)
                .setTitle(R.string.a11y_guide_title)
                .setMessage(R.string.a11y_guide_steps)
                .setPositiveButton(R.string.a11y_guide_go, (d, w) -> {
                    try {
                        activity.startActivity(settingsIntent(activity));
                    } catch (RuntimeException e) {
                        AppLog.w(AppLog.APP, "accessibility settings not opened: " + e.getMessage());
                    }
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    /** "Accessibility was turned off, tap to turn it back on": posted when the service goes away. */
    static void notifyOff(Context ctx) {
        NotificationManager nm = ctx.getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL_ID,
                ctx.getString(R.string.channel_a11y), NotificationManager.IMPORTANCE_DEFAULT));
        Intent guide = new Intent(ctx, MainActivity.class).putExtra(EXTRA_GUIDE, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent open = PendingIntent.getActivity(ctx, 41, guide,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        nm.notify(NOTIFICATION_ID, new Notification.Builder(ctx, CHANNEL_ID)
                .setContentTitle(ctx.getString(R.string.a11y_off_title))
                .setContentText(ctx.getString(R.string.a11y_off_text))
                .setStyle(new Notification.BigTextStyle().bigText(ctx.getString(R.string.a11y_off_text)))
                .setSmallIcon(R.drawable.ic_stat_agent)
                .setContentIntent(open)
                .setAutoCancel(true)
                .build());
    }

    /** The service is back: the "turned off" notification is out of date. */
    static void clearOffNotice(Context ctx) {
        ctx.getSystemService(NotificationManager.class).cancel(NOTIFICATION_ID);
    }

    static boolean granted(Context ctx) {
        return ctx.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED;
    }

    private static String component(Context ctx) {
        return new ComponentName(ctx, AgentAccessibilityService.class).flattenToString();
    }

    /** Our service is in the system's list of enabled accessibility services. */
    static boolean enabled(Context ctx) {
        String list = Settings.Secure.getString(ctx.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (TextUtils.isEmpty(list)) return false;
        String me = component(ctx);
        String shortName = new ComponentName(ctx, AgentAccessibilityService.class).flattenToShortString();
        for (String s : list.split(":")) if (s.equalsIgnoreCase(me) || s.equalsIgnoreCase(shortName)) return true;
        return false;
    }

    /**
     * Adds our service to the enabled list when it is missing and the permission is granted.
     * Returns true if it turned the service on.
     */
    static boolean ensure(Context ctx) {
        try {
            if (enabled(ctx) || !granted(ctx)) return false;
            String list = Settings.Secure.getString(ctx.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            String value = TextUtils.isEmpty(list) || "null".equals(list) ? component(ctx) : list + ":" + component(ctx);
            Settings.Secure.putString(ctx.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, value);
            Settings.Secure.putInt(ctx.getContentResolver(), Settings.Secure.ACCESSIBILITY_ENABLED, 1);
            AppLog.i(AppLog.APP, "accessibility service was off: turned it back on");
            return true;
        } catch (Exception e) {
            AppLog.w(AppLog.APP, "accessibility service could not be turned back on: " + e.getMessage());
            return false;
        }
    }
}
