package com.artemis.ondevice;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.IBinder;
import android.os.PowerManager;

/**
 * Foreground service that owns one run at a time. It builds the {@link RunRecord}, runs
 * {@link FlashLoop} on a worker thread, publishes progress through {@link RunState} and
 * saves the record to {@link RunStore} at the start and the end.
 */
public class AgentService extends Service implements RunState.Listener {

    /** Notifications, overlays and spoken texts in the language picked in Settings. */
    @Override
    protected void attachBaseContext(android.content.Context base) {
        super.attachBaseContext(AppLocale.wrap(base));
    }

    static final String TAG = "ArtemisAgent";
    static final String ACTION_START = "com.artemis.ondevice.START";
    static final String ACTION_STOP = "com.artemis.ondevice.STOP";
    static final String EXTRA_TASK = "task";
    static final String EXTRA_RUN_ID = "run_id";
    static final String EXTRA_SHOW_RESULT = "show_result";

    private static final String CHANNEL_ID = "artemis_agent_run";
    private static final String DONE_CHANNEL_ID = "artemis_agent_done";
    private static final int NOTIFICATION_ID = 18890;
    private static final int DONE_NOTIFICATION_ID = 18891;
    private static final long START_SETTLE_MS = 600L;
    /** Reviews stop once this share of the daily token limit is used. */
    private static final double REVIEW_BUDGET_SHARE = 0.8;

    private volatile boolean stopRequested;
    private volatile boolean showResult = true;
    private volatile ChatClient client;
    private Thread worker;

    /** Starts a run of the task and returns its id (ignored if a run is already going). */
    static String start(Context ctx, String task) {
        return start(ctx, task, true);
    }

    /**
     * Starts a run; {@code showResult} false leaves the phone on the screen where the task ended
     * instead of opening the run details (voice calls speak the result).
     */
    static String start(Context ctx, String task, boolean showResult) {
        String id = RunRecord.newId();
        ctx.startForegroundService(new Intent(ctx, AgentService.class).setAction(ACTION_START)
                .putExtra(EXTRA_TASK, task).putExtra(EXTRA_RUN_ID, id).putExtra(EXTRA_SHOW_RESULT, showResult));
        return id;
    }

    static void stop(Context ctx) {
        ctx.startService(new Intent(ctx, AgentService.class).setAction(ACTION_STOP));
    }

    @Override
    public void onCreate() {
        super.onCreate();
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL_ID, getString(R.string.channel_running),
                NotificationManager.IMPORTANCE_LOW));
        nm.createNotificationChannel(new NotificationChannel(DONE_CHANNEL_ID, getString(R.string.channel_done),
                NotificationManager.IMPORTANCE_DEFAULT));
        RunState.subscribe(this);
    }

    @Override
    public void onDestroy() {
        RunState.unsubscribe(this);
        super.onDestroy();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        startForeground(NOTIFICATION_ID, progressNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        String action = intent == null ? null : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            AppLog.i(AppLog.AGENT, "stop requested" + (worker != null && worker.isAlive() ? "" : " (no run)"));
            stopRequested = true;
            ChatClient c = client;
            if (c != null) c.cancel();
            if (worker != null) worker.interrupt();
            if (worker == null || !worker.isAlive()) finish();
            return START_NOT_STICKY;
        }
        if (ACTION_START.equals(action)) {
            if (worker != null && worker.isAlive()) {
                AppLog.w(AppLog.AGENT, "start ignored: a run is already going");
                return START_NOT_STICKY;
            }
            String id = intent.getStringExtra(EXTRA_RUN_ID);
            showResult = intent.getBooleanExtra(EXTRA_SHOW_RESULT, true);
            begin(intent.getStringExtra(EXTRA_TASK), id == null ? RunRecord.newId() : id);
        }
        return START_NOT_STICKY;
    }

    private void begin(final String task, String runId) {
        stopRequested = false;
        final Context ctx = this;
        ProviderStore.Active active = ProviderStore.getActive(ctx);
        final ProviderStore.Provider provider = active == null ? null : ProviderStore.get(ctx, active.provider);
        // Screenshots: on in Settings and the task model takes images (text-only models get the element list).
        ProviderStore.ModelSpec spec = provider == null ? null : provider.model(active.model);
        final RunRecord run = RunRecord.start(runId, task, provider == null ? "" : provider.id,
                active == null ? "" : active.model, AppSettings.maxSteps(ctx),
                AppSettings.screenshot(ctx) && (spec == null || spec.screenshot));
        RunState.begin(run);
        AppLog.i(AppLog.AGENT, "run " + run.id + " start: task " + (task == null ? 0 : task.length()) + " chars, model "
                + (provider == null ? "none" : provider.id + " / " + run.model) + ", max steps " + run.maxSteps
                + ", screenshots " + run.screenshot);
        worker = new Thread(new Runnable() {
            @Override
            public void run() {
                PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                PowerManager.WakeLock lock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "artemis:agent");
                lock.acquire(2 * 60 * 60 * 1000L);
                // Keep the screen on while the agent works: its gestures do not count as user activity,
                // so the screen timeout would turn it off mid-task (and screenshots of a dark screen help
                // nobody). Deprecated, but the only way without a window of our own in front; the screen
                // stays on a few seconds after the run (ON_AFTER_RELEASE).
                @SuppressWarnings("deprecation")
                PowerManager.WakeLock screen = pm.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK
                        | PowerManager.ON_AFTER_RELEASE, "artemis:agent-screen");
                screen.acquire(2 * 60 * 60 * 1000L);
                try {
                    save(run);
                    if (provider == null) {
                        AppLog.w(AppLog.AGENT, "run " + run.id + ": no model configured");
                        run.status = RunRecord.ERROR;
                        run.answer = getString(R.string.error_no_model);
                        run.endedAt = System.currentTimeMillis();
                        return;
                    }
                    String key = ProviderStore.apiKey(ctx, provider.id);
                    // The screen that started the run is still animating away; don't capture it. Not needed
                    // when the run started elsewhere (a voice call, MCP) and none of our screens is in front.
                    AgentAccessibilityService a11y = AgentAccessibilityService.get();
                    if (a11y == null || getPackageName().equals(a11y.currentPackage())) Thread.sleep(START_SETTLE_MS);
                    long limit = AppSettings.dailyTokenLimit(ctx);
                    long today = UsageStore.todayTokens(ctx);
                    if (limit > 0 && today >= limit) {
                        AppLog.w(AppLog.USAGE, "run " + run.id + " refused: daily token limit reached (" + today + " of " + limit + ")");
                        run.status = RunRecord.FAILED;
                        run.answer = getString(R.string.limit_daily_reached, Format.tokens(today), Format.tokens(limit));
                        run.endedAt = System.currentTimeMillis();
                        return;
                    }
                    client = new ChatClient(provider, key).countAs(ctx, UsageStore.TASK);
                    new FlashLoop(ctx, client, run, new FlashLoop.StopSignal() {
                        @Override public boolean stopped() { return stopRequested; }
                    }, SkillStore.find(ctx, task)).run();
                } catch (InterruptedException e) {
                    AppLog.i(AppLog.AGENT, "run " + run.id + " interrupted (stopped)");
                    run.status = RunRecord.STOPPED;
                    run.answer = getString(R.string.stopped_by_you);
                    run.endedAt = System.currentTimeMillis();
                } catch (Exception e) {
                    AppLog.e(AppLog.AGENT, "run " + run.id + " error", e);
                    run.status = RunRecord.ERROR;
                    run.answer = e.getClass().getSimpleName() + ": " + e.getMessage();
                    run.endedAt = System.currentTimeMillis();
                } finally {
                    ChatClient used = client;
                    client = null;
                    save(run);
                    RunStore.prune(ctx);
                    lock.release();
                    if (screen.isHeld()) screen.release();
                    RunState.end(run);
                    AppLog.i(AppLog.AGENT, "run " + run.id + " end: " + run.status + ", " + run.steps.size() + " steps, "
                            + run.durationMs() + " ms, tokens " + run.promptTokens() + "/" + run.completionTokens());
                    notifyDone(run);
                    if (showResult) returnToApp(run);
                    else AppLog.i(AppLog.AGENT, "run " + run.id + ": staying on the last screen (started by voice)");
                    afterRun(run, used);
                    finish();
                }
            }
        }, "artemis-flash");
        worker.start();
    }

    /**
     * Learning from the run, off the run's thread so the summary shows at once: how the lessons
     * it used fared, then (if on) a review that distills new lessons. Stopped and errored runs say
     * nothing about the lessons and are left out.
     */
    private void afterRun(final RunRecord run, final ChatClient used) {
        final Context ctx = getApplicationContext();
        final boolean ended = RunRecord.COMPLETED.equals(run.status) || RunRecord.FAILED.equals(run.status);
        if (!ended) return;
        new Thread(() -> {
            ExperienceStore.recordUse(ctx, run.lessonIds, RunRecord.COMPLETED.equals(run.status), run.steps.size());
            long limit = AppSettings.dailyTokenLimit(ctx);
            if (used == null || !AppSettings.reflect(ctx) || !Reflector.worthReviewing(run)) {
                run.reflection = "skipped";
            } else if (limit > 0 && UsageStore.todayTokens(ctx) >= limit * REVIEW_BUDGET_SHARE) {
                // The rest of the day's tokens are kept for tasks.
                run.reflection = "skipped: daily token limit nearly used";
            } else {
                try {
                    run.reflection = Reflector.review(ctx, used.countAs(ctx, UsageStore.REVIEW), run);
                } catch (Exception e) {
                    run.reflection = "failed: " + e.getClass().getSimpleName();
                }
            }
            AppLog.i(AppLog.AGENT, "reflection: " + run.reflection);
            save(run);
        }, "artemis-reflect").start();
    }

    private void save(RunRecord run) {
        try {
            RunStore.save(this, run);
        } catch (Exception e) {
            AppLog.w(AppLog.AGENT, "run not saved: " + e.getMessage());
        }
    }

    private void finish() {
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    @Override
    public void onRunChanged() {
        if (RunState.isRunning()) {
            getSystemService(NotificationManager.class).notify(NOTIFICATION_ID, progressNotification());
        }
    }

    private Notification progressNotification() {
        RunRecord r = RunState.current();
        String text = r == null ? getString(R.string.status_starting)
                : getString(R.string.status_progress, r.steps.size() + 1, Format.phase(this, RunState.phase()));
        PendingIntent stop = PendingIntent.getService(this, 1,
                new Intent(this, AgentService.class).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle(r == null ? getString(R.string.app_name) : FlashLoop.clip(r.task, 60))
                .setContentText(text)
                .setSmallIcon(R.drawable.ic_stat_agent)
                .setContentIntent(openRun(r == null ? null : r.id))
                .addAction(new Notification.Action.Builder(null, getString(R.string.action_stop), stop).build())
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .build();
    }

    private void notifyDone(RunRecord r) {
        Notification n = new Notification.Builder(this, DONE_CHANNEL_ID)
                .setContentTitle(Format.status(this, r.status) + " · " + Format.duration(r.durationMs())
                        + " · " + getString(R.string.n_steps, r.steps.size()))
                .setContentText(r.answer.isEmpty() ? FlashLoop.clip(r.task, 80) : FlashLoop.clip(r.answer, 120))
                .setStyle(new Notification.BigTextStyle().bigText(r.answer.isEmpty() ? r.task : r.answer))
                .setSmallIcon(R.drawable.ic_stat_agent)
                .setContentIntent(openRun(r.id))
                .setAutoCancel(true)
                .build();
        getSystemService(NotificationManager.class).notify(DONE_NOTIFICATION_ID, n);
    }

    /**
     * When the run ended on its own (not by the user's Stop), bring its summary to the front so
     * the user lands back in the app. Started from the accessibility service's context: a bound
     * accessibility service may start activities from the background, a foreground service may not.
     */
    private void returnToApp(RunRecord r) {
        if (RunRecord.STOPPED.equals(r.status)) return;
        // The status bar shows the result where the user is; no need to take them away from it.
        AgentAccessibilityService a11y = AgentAccessibilityService.get();
        if (a11y != null && a11y.bubble() != null) return;
        Context from = a11y;
        if (from == null) from = this;
        try {
            from.startActivity(new Intent(from, RunDetailActivity.class)
                    .putExtra(RunDetailActivity.EXTRA_RUN_ID, r.id)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP));
        } catch (RuntimeException e) {
            AppLog.w(AppLog.AGENT, "could not bring the run summary to front: " + e.getMessage());
        }
    }

    private PendingIntent openRun(String runId) {
        Intent i = runId == null ? new Intent(this, MainActivity.class)
                : new Intent(this, RunDetailActivity.class).putExtra(RunDetailActivity.EXTRA_RUN_ID, runId);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        return PendingIntent.getActivity(this, runId == null ? 0 : runId.hashCode(), i,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
