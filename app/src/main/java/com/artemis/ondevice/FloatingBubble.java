package com.artemis.ondevice;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.Intent;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * The task status pill at the top of the screen, drawn by the accessibility service
 * (TYPE_ACCESSIBILITY_OVERLAY, so no "draw over other apps" permission). It shows only while a
 * task runs, saying in one line what the agent is doing, with a Stop button; for a few seconds
 * after the end it shows the result. Tapping it opens a card with the last steps in plain words;
 * that does not pause the task. When idle nothing is on screen.
 *
 * It never gets in the agent's way: it is hidden while a screenshot is taken, and moves to the
 * bottom of the screen when the agent taps where it is. All view work happens on the main thread.
 */
final class FloatingBubble implements RunState.Listener {

    private static final long TICK_MS = 1000L;
    /** How long the result stays after a task ends (the card with the whole answer). */
    private static final long RESULT_MS = 10_000L;
    private static final int CARD_STEPS = 4;

    private final AgentAccessibilityService service;
    private final WindowManager wm;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final View pill;
    private final View card;
    private final WindowManager.LayoutParams pillLp;
    private final WindowManager.LayoutParams cardLp;
    private boolean cardShown;
    private boolean suppressed;
    private boolean atBottom;
    /** Until when the finished run's result stays on screen (uptime ms); 0 when none. */
    private long resultUntil;
    private String shownRunId;
    private volatile boolean attached;

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            render();
            if (RunState.isRunning() || resultUntil > 0) main.postDelayed(this, TICK_MS);
        }
    };

    FloatingBubble(AgentAccessibilityService service) {
        this.service = service;
        this.wm = service.getSystemService(WindowManager.class);
        Context themed = new android.view.ContextThemeWrapper(service, R.style.Theme_Artemis);
        LayoutInflater inflater = LayoutInflater.from(themed);
        pill = inflater.inflate(R.layout.overlay_pill, null);
        card = inflater.inflate(R.layout.overlay_pill_card, null);

        Rect screen = wm.getMaximumWindowMetrics().getBounds();
        int maxWidth = Math.min(screen.width() - dp(32), dp(420));
        ((TextView) pill.findViewById(R.id.pill_text)).setMaxWidth(maxWidth - dp(110));

        pillLp = overlayParams();
        pillLp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        cardLp = overlayParams();
        cardLp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        cardLp.width = maxWidth;
        placeAtTop(true);

        wirePill();
        wireCard();
    }

    private static WindowManager.LayoutParams overlayParams() {
        return new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
    }

    // ------------------------------------------------------------------ lifecycle (main thread)

    void show() {
        if (attached) return;
        pill.setVisibility(View.GONE);
        wm.addView(pill, pillLp);
        attached = true;
        RunState.subscribe(this);
        render();
    }

    void remove() {
        if (!attached) return;
        RunState.unsubscribe(this);
        main.removeCallbacks(tick);
        hideCard();
        wm.removeView(pill);
        attached = false;
    }

    @Override
    public void onRunChanged() {
        RunRecord r = RunState.current();
        // A run that just ended: keep its result up for a moment.
        if (r != null && !r.isRunning() && r.id.equals(shownRunId) && resultUntil == 0) {
            resultUntil = android.os.SystemClock.uptimeMillis() + RESULT_MS;
            shownRunId = null; // the result is shown once
            if (!suppressed && !RunRecord.STOPPED.equals(r.status)) main.post(this::showCard);
        }
        if (r != null && r.isRunning() && !r.id.equals(shownRunId)) {
            shownRunId = r.id;
            resultUntil = 0;
            placeAtTop(true);
        }
        render();
        main.removeCallbacks(tick);
        if (RunState.isRunning() || resultUntil > 0) main.postDelayed(tick, TICK_MS);
    }

    /** Hidden while one of our own screens is in front. Main thread (accessibility events). */
    void setSuppressed(boolean value) {
        if (suppressed == value || !attached) return;
        suppressed = value;
        render();
    }

    // ------------------------------------------------------------------ loop thread hooks

    /**
     * Makes the pill and card fully transparent and waits a frame so the next screenshot does
     * not include them. Alpha, not visibility: a tap meant for the pill never falls through to
     * the app being automated.
     */
    void hideForCapture() {
        if (!attached) return;
        final CountDownLatch done = new CountDownLatch(1);
        main.post(() -> {
            pill.setAlpha(0f);
            card.setAlpha(0f);
            pill.postOnAnimation(done::countDown);
        });
        try {
            done.await(200, TimeUnit.MILLISECONDS);
            Thread.sleep(34); // one more frame for the compositor
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    void showAfterCapture() {
        main.post(() -> {
            pill.setAlpha(1f);
            card.setAlpha(1f);
        });
    }

    /**
     * Before a gesture at screen point (x, y): closes the card if the point is under it, and moves
     * the pill to the other end of the screen if the point is under it, so the gesture reaches the
     * app. Called from the loop thread; waits until the windows have moved.
     */
    void clearPoint(final float x, final float y) {
        if (!attached) return;
        final CountDownLatch done = new CountDownLatch(1);
        main.post(() -> {
            boolean changed = false;
            if (cardShown && under(card, x, y)) {
                hideCard();
                changed = true;
            }
            if (pill.getVisibility() == View.VISIBLE && under(pill, x, y)) {
                placeAtTop(atBottom);
                changed = true;
            }
            if (changed) pill.postOnAnimation(done::countDown);
            else done.countDown();
        });
        try {
            done.await(200, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private boolean under(View v, float x, float y) {
        int[] at = new int[2];
        v.getLocationOnScreen(at);
        int pad = dp(12);
        return x >= at[0] - pad && x <= at[0] + v.getWidth() + pad && y >= at[1] - pad && y <= at[1] + v.getHeight() + pad;
    }

    /** Just below the status bar, or above the navigation bar. */
    private void placeAtTop(boolean top) {
        atBottom = !top;
        int edge = top ? statusBarHeight() + dp(6) : dp(72);
        pillLp.gravity = (top ? Gravity.TOP : Gravity.BOTTOM) | Gravity.CENTER_HORIZONTAL;
        pillLp.y = edge;
        cardLp.gravity = pillLp.gravity;
        cardLp.y = edge + dp(52);
        if (attached) wm.updateViewLayout(pill, pillLp);
        if (cardShown) wm.updateViewLayout(card, cardLp);
    }

    private int statusBarHeight() {
        int id = service.getResources().getIdentifier("status_bar_height", "dimen", "android");
        return id > 0 ? service.getResources().getDimensionPixelSize(id) : dp(28);
    }

    // ------------------------------------------------------------------ pill

    @SuppressLint("ClickableViewAccessibility")
    private void wirePill() {
        pill.setOnClickListener(v -> {
            RunRecord r = RunState.current();
            if (r != null && !r.isRunning()) openDetails(r);
            else if (cardShown) hideCard();
            else showCard();
        });
        pill.findViewById(R.id.pill_stop).setOnClickListener(v -> AgentService.stop(service));
    }

    private void render() {
        if (!attached) return;
        RunRecord r = RunState.current();
        boolean running = r != null && r.isRunning();
        if (resultUntil > 0 && android.os.SystemClock.uptimeMillis() > resultUntil) resultUntil = 0;
        boolean visible = !suppressed && r != null && (running || resultUntil > 0);
        pill.setVisibility(visible ? View.VISIBLE : View.GONE);
        if (!visible) {
            hideCard();
            return;
        }
        ProgressBar spinner = pill.findViewById(R.id.pill_spinner);
        ImageView icon = pill.findViewById(R.id.pill_icon);
        TextView text = pill.findViewById(R.id.pill_text);
        TextView step = pill.findViewById(R.id.pill_step);
        View stop = pill.findViewById(R.id.pill_stop);
        if (running) {
            boolean waiting = RunState.phase() == RunState.Phase.WAITING_USER;
            spinner.setVisibility(waiting ? View.GONE : View.VISIBLE);
            icon.setVisibility(waiting ? View.VISIBLE : View.GONE);
            icon.setImageResource(R.drawable.ic_spark);
            icon.setColorFilter(service.getColor(R.color.pill_accent));
            text.setText(currentLine(r, waiting));
            step.setVisibility(View.VISIBLE);
            step.setText(service.getString(R.string.pill_step, r.steps.size() + 1));
            stop.setVisibility(View.VISIBLE);
        } else {
            boolean ok = RunRecord.COMPLETED.equals(r.status);
            spinner.setVisibility(View.GONE);
            icon.setVisibility(View.VISIBLE);
            icon.setImageResource(ok ? R.drawable.ic_check : RunRecord.STOPPED.equals(r.status) ? R.drawable.ic_stop : R.drawable.ic_error);
            icon.setColorFilter(service.getColor(ok ? R.color.pill_success : R.color.pill_danger));
            String answer = r.answer == null ? "" : r.answer.trim();
            text.setText(answer.isEmpty() ? Format.status(service, r.status) : firstLine(answer));
            step.setVisibility(View.GONE);
            stop.setVisibility(View.GONE);
        }
        if (cardShown) renderCard(r);
    }

    /** What the agent is doing now, in one line. */
    private String currentLine(RunRecord r, boolean waiting) {
        if (waiting) {
            UserPrompt.Pending p = UserPrompt.pending();
            return service.getString(p != null && !p.confirm ? R.string.pill_waiting_answer : R.string.pill_waiting_confirm);
        }
        if (RunState.paused()) return service.getString(R.string.pill_paused);
        RunRecord.Step last = r.lastStep();
        String intent = last == null ? "" : intent(last.reasoning);
        return intent.isEmpty() ? service.getString(R.string.pill_starting) : intent;
    }

    /**
     * The step's intention from the model's reasoning, which ends with what it does next ("设置已
     * 打开，我点击「显示」进入显示设置。"): its last sentence, without "I" and filler.
     */
    static String intent(String reasoning) {
        if (reasoning == null) return "";
        String[] parts = reasoning.trim().split("[。！？!?\\n]|(?<=[a-z])\\.\\s");
        for (int i = parts.length - 1; i >= 0; i--) {
            String s = parts[i].trim().replaceAll("[.。!！?？]+$", "");
            if (s.length() < 2) continue;
            // What follows the last "我" (I): "屏幕已打开，因此我先点击…" -> "先点击…".
            int me = s.lastIndexOf('我');
            if (me >= 0 && s.length() - me > 3) s = s.substring(me + 1).trim();
            int i_ = s.lastIndexOf(" I ");
            if (i_ >= 0 && s.length() - i_ > 6) s = s.substring(i_ + 1).trim();
            // The last clause is the action: "设置首页已打开，点击「显示」" -> "点击「显示」".
            int comma = s.lastIndexOf('，');
            if (comma >= 0 && s.length() - comma > 4) s = s.substring(comma + 1).trim();
            s = s.replaceFirst("^(我先|我将|我会|我再|我要|我|现在|接下来|然后|因此|所以|再|先|并|I will |I'll |I )", "").trim();
            if (s.length() >= 2) return Character.toUpperCase(s.charAt(0)) + s.substring(1);
        }
        return "";
    }

    private static String firstLine(String s) {
        int nl = s.indexOf('\n');
        return nl > 0 ? s.substring(0, nl) : s;
    }

    // ------------------------------------------------------------------ card

    @SuppressLint("ClickableViewAccessibility")
    private void wireCard() {
        card.findViewById(R.id.card_stop).setOnClickListener(v -> {
            if (RunState.isRunning()) {
                AgentService.stop(service);
            } else {
                resultUntil = 0;
                render();
            }
        });
        card.findViewById(R.id.card_details).setOnClickListener(v -> {
            RunRecord r = RunState.current();
            if (r != null) openDetails(r);
        });
    }

    private void showCard() {
        if (cardShown || !attached || pill.getVisibility() != View.VISIBLE) return;
        renderCard(RunState.current());
        wm.addView(card, cardLp);
        cardShown = true;
    }

    private void hideCard() {
        if (!cardShown) return;
        wm.removeView(card);
        cardShown = false;
    }

    private void renderCard(RunRecord r) {
        if (r == null) return;
        ((TextView) card.findViewById(R.id.card_task)).setText(r.task);
        LinearLayout steps = card.findViewById(R.id.card_steps);
        steps.removeAllViews();
        // Earlier steps are done; while running, the latest one is what the pill says now.
        List<RunRecord.Step> all = r.steps;
        int done = r.isRunning() ? all.size() - 1 : all.size();
        for (int i = Math.max(0, done - CARD_STEPS + 1); i < done; i++) {
            String line = intent(all.get(i).reasoning);
            if (!line.isEmpty()) steps.addView(stepRow("✓  " + line, R.color.pill_text_dim));
        }
        if (r.isRunning()) {
            steps.addView(stepRow("•  " + currentLine(r, RunState.phase() == RunState.Phase.WAITING_USER), R.color.pill_text));
        } else {
            steps.removeAllViews();
            String answer = r.answer == null || r.answer.trim().isEmpty() ? Format.status(service, r.status) : r.answer.trim();
            TextView a = stepRow(answer, R.color.pill_text);
            a.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            a.setMaxLines(8);
            steps.addView(a);
        }
        TextView stop = card.findViewById(R.id.card_stop);
        stop.setText(r.isRunning() ? R.string.pill_stop : R.string.pill_close);
        stop.setBackgroundResource(r.isRunning() ? R.drawable.task_card_stop_bg : R.drawable.task_card_close_bg);
    }

    private TextView stepRow(String text, int color) {
        TextView t = new TextView(service);
        t.setText(text);
        t.setTextColor(service.getColor(color));
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        t.setMaxLines(2);
        t.setEllipsize(TextUtils.TruncateAt.END);
        t.setPadding(0, dp(3), 0, dp(3));
        return t;
    }

    private void openDetails(RunRecord r) {
        hideCard();
        resultUntil = 0;
        render();
        service.startActivity(new Intent(service, RunDetailActivity.class)
                .putExtra(RunDetailActivity.EXTRA_RUN_ID, r.id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP));
    }

    private int dp(int v) {
        return Math.round(v * service.getResources().getDisplayMetrics().density);
    }
}
