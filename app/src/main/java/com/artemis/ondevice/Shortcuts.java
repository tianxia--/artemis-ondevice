package com.artemis.ondevice;

import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.provider.AlarmClock;
import android.provider.CalendarContract;
import android.provider.ContactsContract;
import android.provider.Settings;

import org.json.JSONObject;

import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.Locale;

/**
 * The {@code shortcut} tool: common jobs through Android's own intents instead of a dozen taps.
 * An alarm or timer is set directly; a new contact or calendar event opens filled in (the model
 * still taps Save, so nothing is saved unseen); a web search or a settings page opens ready to read.
 */
final class Shortcuts {

    static final String TOOL = "shortcut";
    static final String KINDS = "alarm, timer, web_search, new_contact, new_event, settings";
    static final String PAGES = "wifi, bluetooth, display, sound, battery, storage, apps, location, "
            + "date, language, accessibility, about, mobile_data, airplane, developer";

    private Shortcuts() {}

    /** Runs one shortcut; returns the ledger entry ("shortcut(alarm 07:00) ok: …"). */
    static String run(Context ctx, JSONObject a) throws InterruptedException {
        String kind = a.optString("kind").trim();
        try {
            switch (kind) {
                case "alarm": return alarm(ctx, a);
                case "timer": return timer(ctx, a);
                case "web_search": return webSearch(ctx, a);
                case "new_contact": return newContact(ctx, a);
                case "new_event": return newEvent(ctx, a);
                case "settings": return settings(ctx, a);
                default: return TOOL + "(" + kind + ") FAILED: kind must be one of " + KINDS;
            }
        } catch (ActivityNotFoundException e) {
            return TOOL + "(" + kind + ") FAILED: no app on this phone handles it; do it by hand in the app instead";
        }
    }

    private static String alarm(Context ctx, JSONObject a) throws InterruptedException {
        int hour = a.optInt("hour", -1), minute = a.optInt("minute", 0);
        if (hour < 0 || hour > 23 || minute < 0 || minute > 59) {
            return TOOL + "(alarm) FAILED: hour 0-23 and minute 0-59 are needed (24-hour clock)";
        }
        Intent i = new Intent(AlarmClock.ACTION_SET_ALARM)
                .putExtra(AlarmClock.EXTRA_HOUR, hour)
                .putExtra(AlarmClock.EXTRA_MINUTES, minute)
                .putExtra(AlarmClock.EXTRA_SKIP_UI, true);
        String label = a.optString("label").trim();
        if (!label.isEmpty()) i.putExtra(AlarmClock.EXTRA_MESSAGE, label);
        start(ctx, i, 1500);
        return String.format(Locale.ROOT, "%s(alarm %02d:%02d) ok: the clock app set it (next %02d:%02d, today or tomorrow); "
                + "nothing more to tap", TOOL, hour, minute, hour, minute);
    }

    private static String timer(Context ctx, JSONObject a) throws InterruptedException {
        int seconds = a.optInt("seconds", 0);
        if (seconds <= 0 || seconds > 24 * 3600) return TOOL + "(timer) FAILED: seconds 1-86400 are needed";
        Intent i = new Intent(AlarmClock.ACTION_SET_TIMER)
                .putExtra(AlarmClock.EXTRA_LENGTH, seconds)
                .putExtra(AlarmClock.EXTRA_SKIP_UI, true);
        String label = a.optString("label").trim();
        if (!label.isEmpty()) i.putExtra(AlarmClock.EXTRA_MESSAGE, label);
        start(ctx, i, 1500);
        return TOOL + "(timer " + seconds + "s) ok: the clock app started it; nothing more to tap";
    }

    private static String webSearch(Context ctx, JSONObject a) throws InterruptedException {
        String q = a.optString("query").trim();
        if (q.isEmpty()) return TOOL + "(web_search) FAILED: a query is needed";
        // The phone's own search app first (Google, a browser, Petal Search): which engine works depends
        // on where the phone is. Without one, Bing, which answers in mainland China and elsewhere.
        try {
            start(ctx, new Intent(Intent.ACTION_WEB_SEARCH).putExtra(android.app.SearchManager.QUERY, q), 2500);
        } catch (ActivityNotFoundException e) {
            start(ctx, new Intent(Intent.ACTION_VIEW, Uri.parse("https://www.bing.com/search?q=" + Uri.encode(q))), 2500);
        }
        return TOOL + "(web_search '" + FlashLoop.clip(q, 40) + "') ok: the results are opening in the search app or browser; "
                + "read the answer from the screen (wait if it is still loading)";
    }

    private static String newContact(Context ctx, JSONObject a) throws InterruptedException {
        String name = a.optString("name").trim(), phone = a.optString("phone").trim(), email = a.optString("email").trim();
        if (name.isEmpty() && phone.isEmpty()) return TOOL + "(new_contact) FAILED: a name or phone is needed";
        Intent i = new Intent(ContactsContract.Intents.Insert.ACTION).setType(ContactsContract.RawContacts.CONTENT_TYPE);
        if (!name.isEmpty()) i.putExtra(ContactsContract.Intents.Insert.NAME, name);
        if (!phone.isEmpty()) i.putExtra(ContactsContract.Intents.Insert.PHONE, phone);
        if (!email.isEmpty()) i.putExtra(ContactsContract.Intents.Insert.EMAIL, email);
        start(ctx, i, 2000);
        return TOOL + "(new_contact) ok: a new-contact form opened with the details filled in; check them on screen and tap Save";
    }

    private static String newEvent(Context ctx, JSONObject a) throws InterruptedException {
        String title = a.optString("title").trim();
        long begin = time(a.optString("begin")), end = time(a.optString("end"));
        if (title.isEmpty() || begin < 0) {
            return TOOL + "(new_event) FAILED: a title and begin (\"yyyy-MM-dd HH:mm\", local time) are needed";
        }
        if (end <= begin) end = begin + 60 * 60 * 1000L;
        Intent i = new Intent(Intent.ACTION_INSERT, CalendarContract.Events.CONTENT_URI)
                .putExtra(CalendarContract.Events.TITLE, title)
                .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, begin)
                .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, end);
        String location = a.optString("location").trim();
        if (!location.isEmpty()) i.putExtra(CalendarContract.Events.EVENT_LOCATION, location);
        start(ctx, i, 2000);
        return TOOL + "(new_event) ok: a new-event form opened filled in; check it on screen and tap Save "
                + "(if the calendar app asks to sign in first, that account is required: say so)";
    }

    private static String settings(Context ctx, JSONObject a) throws InterruptedException {
        String page = a.optString("page").trim();
        String action = settingsAction(page);
        if (action == null) return TOOL + "(settings) FAILED: page must be one of " + PAGES;
        start(ctx, new Intent(action), 1500);
        return TOOL + "(settings " + page + ") ok: that settings page is opening";
    }

    private static String settingsAction(String page) {
        switch (page) {
            case "wifi": return Settings.ACTION_WIFI_SETTINGS;
            case "bluetooth": return Settings.ACTION_BLUETOOTH_SETTINGS;
            case "display": return Settings.ACTION_DISPLAY_SETTINGS;
            case "sound": return Settings.ACTION_SOUND_SETTINGS;
            case "battery": return Intent.ACTION_POWER_USAGE_SUMMARY;
            case "storage": return Settings.ACTION_INTERNAL_STORAGE_SETTINGS;
            case "apps": return Settings.ACTION_APPLICATION_SETTINGS;
            case "location": return Settings.ACTION_LOCATION_SOURCE_SETTINGS;
            case "date": return Settings.ACTION_DATE_SETTINGS;
            case "language": return Settings.ACTION_LOCALE_SETTINGS;
            case "accessibility": return Settings.ACTION_ACCESSIBILITY_SETTINGS;
            case "about": return Settings.ACTION_DEVICE_INFO_SETTINGS;
            case "mobile_data": return Settings.ACTION_DATA_ROAMING_SETTINGS;
            case "airplane": return Settings.ACTION_AIRPLANE_MODE_SETTINGS;
            case "developer": return Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS;
            default: return null;
        }
    }

    /** "yyyy-MM-dd HH:mm" in the phone's time zone, as epoch ms; -1 when it does not parse. */
    private static long time(String s) {
        if (s == null || s.trim().isEmpty()) return -1;
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT);
        f.setLenient(false);
        try {
            return f.parse(s.trim()).getTime();
        } catch (ParseException e) {
            return -1;
        }
    }

    private static void start(Context ctx, Intent i, long settleMs) throws InterruptedException {
        ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        Thread.sleep(settleMs);
    }
}
