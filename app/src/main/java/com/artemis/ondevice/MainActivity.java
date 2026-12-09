package com.artemis.ondevice;

import android.Manifest;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.InputMethodManager;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.chip.Chip;
import com.google.android.material.chip.ChipGroup;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.textfield.TextInputEditText;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Home: setup checklist, task composer, live run, overview metrics and recent runs. */
public class MainActivity extends AppCompatActivity implements RunState.Listener {

    private static final int MAX_SKILL_CHIPS = 3;

    static final String EXTRA_FOCUS_TASK = "focus_task";

    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final RunAdapter adapter = new RunAdapter();
    private TextInputEditText taskInput;
    private Chip modelChip;
    private View setupCard, setupA11y, setupModel, setupVoice, setupSentence, composerCard, liveCard, emptyHistory;
    private TextView liveStatus, liveElapsed, liveTask, liveLast;
    private String lastRenderedRunEnd;

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            renderLive();
            if (RunState.isRunning()) main.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        AppLocale.remember(this);
        setContentView(R.layout.activity_main);

        com.google.android.material.appbar.MaterialToolbar toolbar = findViewById(R.id.toolbar);
        toolbar.setOnMenuItemClickListener(item -> {
            startActivity(new Intent(this, SettingsActivity.class));
            return true;
        });

        taskInput = findViewById(R.id.task_input);
        modelChip = findViewById(R.id.model_chip);
        setupCard = findViewById(R.id.setup_card);
        setupA11y = findViewById(R.id.setup_a11y);
        setupModel = findViewById(R.id.setup_model);
        setupVoice = findViewById(R.id.setup_voice);
        setupSentence = findViewById(R.id.setup_sentence);
        composerCard = findViewById(R.id.composer_card);
        liveCard = findViewById(R.id.live_card);
        liveStatus = findViewById(R.id.live_status);
        liveElapsed = findViewById(R.id.live_elapsed);
        liveTask = findViewById(R.id.live_task);
        liveLast = findViewById(R.id.live_last);
        emptyHistory = findViewById(R.id.empty_history);

        modelChip.setOnClickListener(v -> startActivity(SettingsPages.open(this, "model")));
        findViewById(R.id.today_card).setOnClickListener(v -> startActivity(new Intent(this, UsageActivity.class)));
        findViewById(R.id.history_more).setOnClickListener(v -> {
            showAllHistory = !showAllHistory;
            loadHistory();
        });
        findViewById(R.id.setup_a11y_button).setOnClickListener(
                v -> A11yKeeper.openSettings(this));
        // No service yet: add one. A service but no task model chosen ("Later"): pick it in Settings.
        findViewById(R.id.setup_model_button).setOnClickListener(v -> startActivity(ProviderStore.list(this).isEmpty()
                ? new Intent(this, ProviderEditActivity.class) : SettingsPages.open(this, "model")));
        findViewById(R.id.setup_voice_button).setOnClickListener(
                v -> startActivity(SettingsPages.open(this, "voice")));
        // Settings > Voice downloads it, and warns first on mobile data.
        findViewById(R.id.setup_sentence_button).setOnClickListener(
                v -> startActivity(SettingsPages.open(this, "voice")));
        findViewById(R.id.start_button).setOnClickListener(v -> start());
        findViewById(R.id.live_stop).setOnClickListener(v -> AgentService.stop(this));
        findViewById(R.id.live_details).setOnClickListener(v -> {
            RunRecord r = RunState.current();
            if (r != null) openRun(r.id);
        });

        RecyclerView list = findViewById(R.id.history);
        list.setLayoutManager(new LinearLayoutManager(this));
        list.setAdapter(adapter);

        String task = getIntent().getStringExtra(AgentService.EXTRA_TASK);
        if (task != null) taskInput.setText(task);
        requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1);
        handleFocus(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        String task = intent.getStringExtra(AgentService.EXTRA_TASK);
        if (task != null) taskInput.setText(task);
        handleFocus(intent);
    }

    private void handleFocus(Intent intent) {
        // From the "accessibility was turned off" notification: show where the switch is.
        if (intent.getBooleanExtra(A11yKeeper.EXTRA_GUIDE, false)) {
            intent.removeExtra(A11yKeeper.EXTRA_GUIDE);
            if (AgentAccessibilityService.get() == null) A11yKeeper.openSettings(this);
            return;
        }
        if (!intent.getBooleanExtra(EXTRA_FOCUS_TASK, false)) return;
        taskInput.requestFocus();
        taskInput.postDelayed(() -> getSystemService(InputMethodManager.class)
                .showSoftInput(taskInput, InputMethodManager.SHOW_IMPLICIT), 200);
    }

    @Override
    protected void onResume() {
        super.onResume();
        VoiceService.startIfEnabled(this);
        McpService.startIfEnabled(this);
        renderSetup();
        renderSuggestions();
        RunState.subscribe(this);
        loadHistory();
        checkUpdateDaily();
    }

    /** Saved skills first (they replay without model calls), then the built-in examples. */
    private void renderSuggestions() {
        ChipGroup suggestions = findViewById(R.id.suggestions);
        suggestions.removeAllViews();
        List<String> seen = new ArrayList<>();
        int skills = 0;
        for (Skill sk : SkillStore.list(this)) {
            if (!sk.enabled || skills == MAX_SKILL_CHIPS) continue;
            addSuggestion(suggestions, sk.task, true);
            seen.add(Skill.normalize(sk.task));
            skills++;
        }
        for (int res : new int[]{R.string.suggest_battery, R.string.suggest_wifi, R.string.suggest_storage}) {
            String text = getString(res);
            if (!seen.contains(Skill.normalize(text))) addSuggestion(suggestions, text, false);
        }
    }

    private void addSuggestion(ChipGroup group, String text, boolean skill) {
        Chip c = new Chip(this);
        c.setText(text);
        // Colored tiles, one color after another, like a launcher's shortcuts.
        int[][] tones = {
                {R.color.tile_blue_bg, R.color.tile_blue_fg}, {R.color.tile_teal_bg, R.color.tile_teal_fg},
                {R.color.tile_orange_bg, R.color.tile_orange_fg}, {R.color.tile_violet_bg, R.color.tile_violet_fg}};
        int[] tone = tones[group.getChildCount() % tones.length];
        c.setChipBackgroundColorResource(tone[0]);
        c.setTextColor(getColor(tone[1]));
        c.setChipStrokeWidth(0f);
        c.setChipCornerRadius(getResources().getDisplayMetrics().density * 14);
        c.setChipMinHeight(getResources().getDisplayMetrics().density * 40);
        c.setChipIcon(getDrawable(skill ? R.drawable.ic_replay : R.drawable.ic_spark));
        c.setChipIconTintResource(tone[1]);
        c.setOnClickListener(v -> {
            taskInput.setText(text);
            taskInput.setSelection(taskInput.length());
        });
        group.addView(c);
    }

    @Override
    protected void onPause() {
        RunState.unsubscribe(this);
        main.removeCallbacks(tick);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        io.shutdown();
        super.onDestroy();
    }

    @Override
    public void onRunChanged() {
        renderLive();
        main.removeCallbacks(tick);
        if (RunState.isRunning()) main.postDelayed(tick, 1000);
        // Refresh the list once when a run ends.
        RunRecord r = RunState.current();
        if (r != null && !r.isRunning() && !r.id.equals(lastRenderedRunEnd)) {
            lastRenderedRunEnd = r.id;
            loadHistory();
        }
    }

    // ------------------------------------------------------------------ actions

    private void start() {
        String task = taskInput.getText() == null ? "" : taskInput.getText().toString().trim();
        if (task.isEmpty()) {
            Toast.makeText(this, R.string.toast_enter_task, Toast.LENGTH_SHORT).show();
            return;
        }
        if (RunState.isRunning()) {
            Toast.makeText(this, R.string.toast_running, Toast.LENGTH_SHORT).show();
            return;
        }
        if (AgentAccessibilityService.get() == null) {
            A11yKeeper.openSettings(this);
            return;
        }
        if (ProviderStore.getActive(this) == null) {
            startActivity(ProviderStore.list(this).isEmpty()
                    ? new Intent(this, ProviderEditActivity.class) : SettingsPages.open(this, "model"));
            return;
        }
        getSystemService(InputMethodManager.class).hideSoftInputFromWindow(taskInput.getWindowToken(), 0);
        taskInput.setText("");
        AgentService.start(this, task);
        // Step aside: the agent works on the phone, and a run holds while our own screens are in front.
        moveTaskToBack(true);
    }

    private void openRun(String id) {
        startActivity(new Intent(this, RunDetailActivity.class).putExtra(RunDetailActivity.EXTRA_RUN_ID, id));
    }

    // ------------------------------------------------------------------ rendering

    /**
     * Once a day: a newer release on GitHub is mentioned here once, with a button to Settings >
     * General, where it is downloaded and installed.
     */
    private void checkUpdateDaily() {
        if (!AppUpdate.dueForCheck(this) || SentenceModel.offline(this)) return;
        AppUpdate.markChecked(this);
        new Thread(() -> {
            try {
                AppUpdate.Release r = AppUpdate.latest();
                if (!AppUpdate.newer(r.version, LogExport.versionName(this)) || r.url.isEmpty()
                        || AppUpdate.announced(this, r.tag)) return;
                AppLog.i(AppLog.APP, "update available: " + r.tag);
                runOnUiThread(() -> {
                    if (isDestroyed()) return;
                    AppUpdate.markAnnounced(this, r.tag);
                    com.google.android.material.snackbar.Snackbar.make(findViewById(android.R.id.content),
                                    getString(R.string.update_available, r.tag),
                                    com.google.android.material.snackbar.Snackbar.LENGTH_INDEFINITE)
                            .setAction(R.string.update_view, v -> startActivity(SettingsPages.open(this, "general")))
                            .show();
                });
            } catch (Exception e) {
                AppLog.i(AppLog.APP, "daily update check skipped: " + e.getMessage());
            }
        }, "artemis-update-check").start();
    }

    private void renderSetup() {
        boolean a11y = AgentAccessibilityService.get() != null;
        ProviderStore.Active active = ProviderStore.getActive(this);
        // Voice calls are optional: their rows show only once voice wake-up is on.
        boolean voiceOn = AppSettings.voice(this);
        boolean callModel = ProviderStore.getVoice(this) != null;
        SentenceModel.State sentence = SentenceModel.state(this);
        boolean needCallModel = voiceOn && !callModel;
        boolean needSentence = voiceOn && callModel
                && sentence != SentenceModel.State.READY && sentence != SentenceModel.State.DOWNLOADING;
        setupA11y.setVisibility(a11y ? View.GONE : View.VISIBLE);
        setupModel.setVisibility(active != null ? View.GONE : View.VISIBLE);
        if (active == null) {
            boolean anyService = !ProviderStore.list(this).isEmpty();
            ((TextView) ((ViewGroup) setupModel).getChildAt(0)).setText(
                    anyService ? R.string.setup_task_model : R.string.setup_model);
            ((TextView) findViewById(R.id.setup_model_button)).setText(
                    anyService ? R.string.action_choose : R.string.action_add_model);
        }
        setupVoice.setVisibility(needCallModel ? View.VISIBLE : View.GONE);
        setupSentence.setVisibility(needSentence ? View.VISIBLE : View.GONE);
        setupCard.setVisibility(a11y && active != null && !needCallModel && !needSentence ? View.GONE : View.VISIBLE);
        modelChip.setText(active == null ? getString(R.string.model_none) : active.model + " · " + active.provider);
    }

    private void renderLive() {
        RunRecord r = RunState.current();
        boolean running = r != null && r.isRunning();
        liveCard.setVisibility(running ? View.VISIBLE : View.GONE);
        composerCard.setVisibility(running ? View.GONE : View.VISIBLE);
        if (!running) return;
        liveStatus.setText(RunState.paused() ? getString(R.string.status_paused_app, r.steps.size() + 1)
                : getString(R.string.status_progress, r.steps.size() + 1, Format.phase(this, RunState.phase())));
        liveElapsed.setText(Format.duration(r.durationMs()));
        liveTask.setText(r.task);
        RunRecord.Step last = r.lastStep();
        liveLast.setText(last == null ? getString(R.string.bubble_first_step)
                : last.actions.isEmpty() ? FlashLoop.clip(last.reasoning, 200) : TextUtils.join("\n", last.actions));
    }

    private void loadHistory() {
        io.execute(() -> {
            List<RunRecord> runs = RunStore.list(this);
            main.post(() -> {
                if (isDestroyed()) return;
                // The latest few; the rest on request (clearing them is in Settings > General).
                boolean more = runs.size() > RECENT;
                adapter.submit(more && !showAllHistory ? runs.subList(0, RECENT) : runs);
                emptyHistory.setVisibility(runs.isEmpty() ? View.VISIBLE : View.GONE);
                com.google.android.material.button.MaterialButton toggle = findViewById(R.id.history_more);
                toggle.setVisibility(more ? View.VISIBLE : View.GONE);
                toggle.setText(showAllHistory ? getString(R.string.action_show_less)
                        : getString(R.string.action_show_all, runs.size()));
                renderToday(runs);
            });
        });
    }

    /** Recent tasks shown before "Show all". */
    private static final int RECENT = 5;
    private boolean showAllHistory;

    /**
     * Today at a glance: finished tasks, their success rate, tokens and cost. The card opens the
     * usage screen, which has the limits, other periods and the time per step.
     */
    private void renderToday(List<RunRecord> runs) {
        java.util.Calendar c = java.util.Calendar.getInstance();
        c.set(java.util.Calendar.HOUR_OF_DAY, 0);
        c.set(java.util.Calendar.MINUTE, 0);
        c.set(java.util.Calendar.SECOND, 0);
        c.set(java.util.Calendar.MILLISECOND, 0);
        long midnight = c.getTimeInMillis();
        int done = 0, ok = 0;
        for (RunRecord r : runs) {
            if (r.isRunning() || r.startedAt < midnight) continue;
            done++;
            if (RunRecord.COMPLETED.equals(r.status)) ok++;
        }
        List<UsageStore.Row> rows = UsageStore.rows(this, 1);
        long tokens = 0;
        for (UsageStore.Row r : rows) tokens += r.tokens();
        Pricing.Total total = Pricing.total(this, rows);
        String costText = total.priced ? (total.mixed ? "–" : total.text())
                : tokens == 0 ? "–" : getString(R.string.overview_no_price);
        metric(R.id.stat_runs, String.valueOf(done), R.string.today_runs);
        metric(R.id.stat_success, done == 0 ? "–" : Math.round(100f * ok / done) + "%", R.string.overview_success);
        metric(R.id.stat_tokens, tokens == 0 ? "–" : Format.tokens(tokens), R.string.usage_tokens_short);
        metric(R.id.stat_cost, costText, R.string.usage_cost_short);
    }

    private void metric(int id, String value, int label) {
        View v = findViewById(id);
        ((TextView) v.findViewById(R.id.metric_value)).setText(value);
        ((TextView) v.findViewById(R.id.metric_label)).setText(label);
    }

    // ------------------------------------------------------------------ list

    private final class RunAdapter extends RecyclerView.Adapter<RunAdapter.Holder> {
        private final List<RunRecord> items = new ArrayList<>();

        void submit(List<RunRecord> runs) {
            items.clear();
            items.addAll(runs);
            notifyDataSetChanged();
        }

        @NonNull
        @Override
        public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            return new Holder(LayoutInflater.from(parent.getContext()).inflate(R.layout.item_run, parent, false));
        }

        @Override
        public void onBindViewHolder(@NonNull Holder h, int position) {
            RunRecord r = items.get(position);
            h.task.setText(r.task);
            h.answer.setText(r.answer.isEmpty() ? Format.status(MainActivity.this, r.status) : r.answer);
            h.meta.setText(Format.when(MainActivity.this, r.startedAt) + " · " + Format.duration(r.durationMs())
                    + " · " + getString(R.string.n_steps, r.steps.size()));
            Format.badge(h.badge, h.icon, r.status);
            h.itemView.setOnClickListener(v -> openRun(r.id));
        }

        @Override
        public int getItemCount() {
            return items.size();
        }

        final class Holder extends RecyclerView.ViewHolder {
            final TextView task, answer, meta;
            final View badge;
            final ImageView icon;

            Holder(View v) {
                super(v);
                task = v.findViewById(R.id.run_task);
                answer = v.findViewById(R.id.run_answer);
                meta = v.findViewById(R.id.run_meta);
                badge = v.findViewById(R.id.run_badge);
                icon = v.findViewById(R.id.run_icon);
            }
        }
    }
}
