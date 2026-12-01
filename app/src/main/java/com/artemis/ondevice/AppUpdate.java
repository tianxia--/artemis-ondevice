package com.artemis.ondevice;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.net.Uri;
import android.provider.Settings;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Updates the app from this project's GitHub releases: the latest release's
 * {@code artemis-ondevice-vX.Y.Z.apk} (published by .github/workflows/release.yml) is downloaded
 * with resume, checked against the SHA-256 in the release notes (or the asset's digest), checked to
 * be signed like the installed app, and handed to the system installer, which asks the user.
 * Nothing is installed silently. Over mobile data it only downloads after the user agreed.
 */
final class AppUpdate {

    private static final String LATEST = "https://api.github.com/repos/tianxia--/artemis-ondevice/releases/latest";
    private static final Pattern NOTES_SHA = Pattern.compile("SHA-256:\\s*`?([0-9a-fA-F]{64})`?");
    private static final String PREFS = "artemis_update";
    private static final long DAY_MS = 24 * 60 * 60 * 1000L;

    enum State { IDLE, DOWNLOADING, PAUSED, READY, FAILED }

    static final class Release {
        String tag = "", version = "", notes = "", url = "", sha256 = "";
        long size;
    }

    static volatile State state = State.IDLE;
    static volatile long doneBytes, totalBytes;
    static volatile String error = "";
    private static volatile boolean allowMetered;

    private AppUpdate() {}

    // ------------------------------------------------------------------ checking

    /** The latest published release, from the GitHub API. Network: call off the main thread. */
    static Release latest() throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(LATEST).openConnection();
        c.setConnectTimeout(15_000);
        c.setReadTimeout(20_000);
        c.setRequestProperty("Accept", "application/vnd.github+json");
        c.setRequestProperty("User-Agent", "artemis-ondevice-app");
        try {
            int code = c.getResponseCode();
            if (code != 200) throw new IOException("HTTP " + code);
            String body;
            try (InputStream in = c.getInputStream()) {
                body = new String(readAll(in), StandardCharsets.UTF_8);
            }
            JSONObject o = new JSONObject(body);
            Release r = new Release();
            r.tag = o.optString("tag_name");
            r.version = r.tag.startsWith("v") ? r.tag.substring(1) : r.tag;
            String notes = o.optString("body");
            Matcher m = NOTES_SHA.matcher(notes);
            if (m.find()) r.sha256 = m.group(1).toLowerCase(Locale.ROOT);
            // The install and disclaimer footer is the same every time: show the changes only.
            int footer = notes.indexOf("\n---");
            r.notes = (footer >= 0 ? notes.substring(0, footer) : notes).trim();
            JSONArray assets = o.optJSONArray("assets");
            for (int i = 0; assets != null && i < assets.length(); i++) {
                JSONObject a = assets.getJSONObject(i);
                String name = a.optString("name");
                if (!name.startsWith("artemis-ondevice-") || !name.endsWith(".apk")) continue;
                r.url = a.optString("browser_download_url");
                r.size = a.optLong("size");
                String digest = a.optString("digest");
                if (r.sha256.isEmpty() && digest.startsWith("sha256:")) r.sha256 = digest.substring(7).toLowerCase(Locale.ROOT);
                break;
            }
            return r;
        } catch (org.json.JSONException e) {
            throw new IOException("unreadable release info: " + e.getMessage(), e);
        } finally {
            c.disconnect();
        }
    }

    /** True when {@code version} (like 0.4.1) is later than {@code current} (like 0.4.0). */
    static boolean newer(String version, String current) {
        String[] a = version.split("[.-]"), b = current.split("[.-]");
        for (int i = 0; i < Math.max(a.length, b.length); i++) {
            int x = i < a.length ? num(a[i]) : 0, y = i < b.length ? num(b[i]) : 0;
            if (x != y) return x > y;
        }
        return false;
    }

    private static int num(String s) {
        try {
            return Integer.parseInt(s.replaceAll("\\D.*$", ""));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** At most once a day, on any network: the check is a few KB. */
    static boolean dueForCheck(Context ctx) {
        return System.currentTimeMillis() - prefs(ctx).getLong("checked_at", 0) > DAY_MS;
    }

    static void markChecked(Context ctx) {
        prefs(ctx).edit().putLong("checked_at", System.currentTimeMillis()).apply();
    }

    /** Home mentions a new version once; Settings always shows it. */
    static boolean announced(Context ctx, String tag) {
        return tag.equals(prefs(ctx).getString("announced", ""));
    }

    static void markAnnounced(Context ctx, String tag) {
        prefs(ctx).edit().putString("announced", tag).apply();
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    // ------------------------------------------------------------------ downloading

    static File apk(Context ctx, Release r) {
        return new File(new File(ctx.getCacheDir(), "updates"), "artemis-ondevice-" + r.tag + ".apk");
    }

    static int percent() {
        return totalBytes <= 0 ? 0 : (int) Math.min(100, doneBytes * 100 / totalBytes);
    }

    /**
     * Downloads the release in the background; {@code done} runs on that thread when the file is
     * complete and checked ({@link #state} READY), or after it failed or paused. Without
     * {@code mobileData} it pauses as soon as the network becomes metered.
     */
    static synchronized void download(Context ctx, Release r, boolean mobileData, Runnable done) {
        if (state == State.DOWNLOADING) return;
        state = State.DOWNLOADING;
        allowMetered = mobileData;
        totalBytes = r.size;
        error = "";
        Context app = ctx.getApplicationContext();
        new Thread(() -> {
            run(app, r);
            if (done != null) done.run();
        }, "artemis-update-download").start();
    }

    private static void run(Context ctx, Release r) {
        long t0 = System.currentTimeMillis();
        File out = apk(ctx, r), part = new File(out.getPath() + ".part");
        AppLog.i(AppLog.APP, "update " + r.tag + ": download start, " + r.size / (1 << 20) + " MB");
        try {
            File dir = out.getParentFile();
            if (!dir.isDirectory() && !dir.mkdirs()) throw new IllegalStateException("cannot create the update folder");
            // Older downloads are of no use.
            File[] old = dir.listFiles();
            if (old != null) for (File f : old) if (!f.getName().startsWith(out.getName())) f.delete();
            if (!out.isFile()) {
                fetch(ctx, r.url, part);
                if (!part.renameTo(out)) throw new IllegalStateException("cannot finish the download");
            }
            if (r.sha256.isEmpty()) throw new IllegalStateException("the release publishes no SHA-256 to check it with");
            String sha = SentenceModel.sha256(out);
            if (!sha.equals(r.sha256)) {
                out.delete();
                throw new IllegalStateException("checksum mismatch (download damaged); try again");
            }
            state = State.READY;
            AppLog.i(AppLog.APP, "update " + r.tag + ": downloaded and checked in " + (System.currentTimeMillis() - t0) / 1000 + " s");
        } catch (Exception e) {
            if (e instanceof PausedException || (!allowMetered && e instanceof IOException && SentenceModel.metered(ctx))) {
                state = State.PAUSED;
                AppLog.i(AppLog.APP, "update download paused: left Wi-Fi at " + percent() + "%");
                return;
            }
            error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            state = State.FAILED;
            AppLog.w(AppLog.APP, "update download failed: " + error);
        }
    }

    private static final class PausedException extends IOException {}

    /** Into {@code part}, resuming what is already there; follows GitHub's redirect to its CDN. */
    private static void fetch(Context ctx, String url, File part) throws IOException {
        long have = part.isFile() ? part.length() : 0;
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(15_000);
        c.setReadTimeout(30_000);
        c.setInstanceFollowRedirects(true);
        if (have > 0) c.setRequestProperty("Range", "bytes=" + have + "-");
        try {
            int code = c.getResponseCode();
            if (code == 416) return; // already complete; the checksum decides
            if (code != 200 && code != 206) throw new IOException("HTTP " + code);
            boolean append = code == 206;
            if (!append) have = 0;
            doneBytes = have;
            try (InputStream in = c.getInputStream(); FileOutputStream out = new FileOutputStream(part, append)) {
                byte[] buf = new byte[64 * 1024];
                long checked = have;
                for (int n; (n = in.read(buf)) > 0; ) {
                    out.write(buf, 0, n);
                    have += n;
                    doneBytes = have;
                    if (!allowMetered && have - checked >= 1 << 20) {
                        checked = have;
                        if (SentenceModel.metered(ctx)) throw new PausedException();
                    }
                }
            }
        } finally {
            c.disconnect();
        }
    }

    // ------------------------------------------------------------------ installing

    /**
     * Why the downloaded APK cannot replace this app, or null when it can: Android only installs
     * an update signed with the same key (a development build cannot become a release build).
     */
    static String signatureProblem(Context ctx, File apk) {
        try {
            PackageManager pm = ctx.getPackageManager();
            PackageInfo mine = pm.getPackageInfo(ctx.getPackageName(), PackageManager.GET_SIGNING_CERTIFICATES);
            PackageInfo theirs = pm.getPackageArchiveInfo(apk.getPath(), PackageManager.GET_SIGNING_CERTIFICATES);
            if (theirs == null || theirs.signingInfo == null) return ctx.getString(R.string.update_unreadable);
            if (!ctx.getPackageName().equals(theirs.packageName)) return ctx.getString(R.string.update_unreadable);
            String a = certs(mine.signingInfo.getApkContentsSigners()), b = certs(theirs.signingInfo.getApkContentsSigners());
            return a.equals(b) ? null : ctx.getString(R.string.update_other_key);
        } catch (Exception e) {
            return ctx.getString(R.string.update_unreadable);
        }
    }

    private static String certs(Signature[] signers) throws Exception {
        StringBuilder sb = new StringBuilder();
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        for (Signature s : signers) {
            for (byte b : md.digest(s.toByteArray())) sb.append(String.format(Locale.ROOT, "%02x", b));
            sb.append(';');
        }
        return sb.toString();
    }

    /**
     * Hands the APK to the system installer. The first time, Android asks to allow installs from
     * this app: that settings page opens, and the user taps Install again after allowing.
     */
    static void install(Activity activity, File apk) {
        if (!activity.getPackageManager().canRequestPackageInstalls()) {
            AppLog.i(AppLog.APP, "update: asking to allow installs from this app");
            android.widget.Toast.makeText(activity, R.string.update_allow_installs, android.widget.Toast.LENGTH_LONG).show();
            activity.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + activity.getPackageName())));
            return;
        }
        Uri uri = androidx.core.content.FileProvider.getUriForFile(activity, activity.getPackageName() + ".files", apk);
        AppLog.i(AppLog.APP, "update: opening the system installer");
        activity.startActivity(new Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK));
    }

    private static byte[] readAll(InputStream in) throws IOException {
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[16 * 1024];
        for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
        return out.toByteArray();
    }
}
