package com.artemis.ondevice;

import android.content.Context;
import android.text.TextUtils;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * The agent loop, on the phone: observe (screenshot + indexed element list) -> one model
 * call with tools -> execute the tool calls -> repeat until {@code finish}, Stop, or the
 * optional step cap. Element index first, 0-1000 normalized coordinates as the fallback;
 * no step cap by default, and when a cap is set, a final turn that may only call finish.
 *
 * Every step is recorded in a {@link RunRecord} (persisted by {@link RunStore}); logcat
 * only gets timings and action names, never the task, reasoning, answer or typed text.
 */
final class FlashLoop {

    static final int HISTORY_STEPS = 6;
    static final int MAX_ACTIONS_PER_TURN = 3;
    static final int MAX_OUTPUT_TOKENS = 2048;
    private static final String NO_TOOL_NUDGE =
            "You did not call any tools last turn. Please make progress by calling an action tool or 'finish'.";
    private static final String FINAL_TURN_WARNING =
            "[WARNING] This is your final turn; only 'finish' is available.";
    /**
     * No-progress guard (on top of the optional step cap, which is off by default): a
     * (screen, actions) pair seen {@link #REPEAT_WARN} times within the last
     * {@link #REPEAT_WINDOW} steps earns a warning, {@link #REPEAT_STOP} times ends the run
     * as failed. Counting repeats rather than "screen unchanged" also catches loops that
     * alternate between screens (e.g. Create -> Send -> back to Create).
     */
    static final int REPEAT_WINDOW = 20;
    static final int REPEAT_WARN = 3;
    static final int REPEAT_STOP = 4;
    private static final String REPEAT_WARNING =
            "[WARNING] You have now done the same action on the same screen " + REPEAT_WARN + " times without "
                    + "progress. Do not repeat it again: take a different path, or call finish(status=\"failed\") "
                    + "with the blocking reason. One more repeat ends the task.";

    /**
     * Consecutive steps whose actions all failed: a warning at {@link #FAIL_WARN}, the run ends
     * as failed at {@link #FAIL_STOP} (the model keeps hitting errors instead of changing course).
     */
    static final int FAIL_WARN = 3;
    static final int FAIL_STOP = 5;
    private static final String FAIL_WARNING =
            "[WARNING] Every action in your last " + FAIL_WARN + " steps failed. Read the FAILED reasons in the "
                    + "history and change approach (another element, scroll, back, open_app), or call "
                    + "finish(status=\"failed\") with the blocking reason.";

    /** After a failed or skipped action: re-orient against the task memory before going on. */
    private static final String RECOVER_NOTICE =
            "[NOTICE] An action in your last step failed or was skipped. Before acting, re-orient: compare the current "
                    + "screen with TASK MEMORY to see which part of the objective you are on. Do not redo parts listed as "
                    + "completed, and do not trust conclusions you drew in the failed step.";

    private static final String DECLINED_NOTICE =
            "[USER DECLINED] The user declined the last action, so it stays undone. Do not retry it or look for "
                    + "another way to do it (another screen, menu, shortcut or app doing the same thing is the same action). "
                    + "Record it in `completed` as not done because the user declined, never in `dead_ends`. "
                    + "If other parts of the objective remain, do them; otherwise call finish now "
                    + "(status \"completed\" if everything else was done) and say in the answer which part was not done "
                    + "because the user declined it.";
    private static final String MEMORY_ONLY_NUDGE =
            "You only updated the memory last turn. Take the next action, or call finish if nothing is left to do.";

    /** Actions that may move to another screen; x,y targets after them in the same turn are stale. */
    private static final Set<String> NAVIGATING = new HashSet<>(Arrays.asList(
            "tap", "long_press", "swipe", "back", "home", "open_app", Shortcuts.TOOL));
    static final String MEMORY_TOOL = "update_memory";
    static final String ASK_TOOL = "ask_user";
    /** Copies the reading text on the screen into the run's collected text, with its own model call. */
    static final String EXTRACT_TOOL = "extract_text";
    /** Reads many pages in one step: transcribe, turn the page, repeat, without the agent model in between. */
    static final String READ_TOOL = "read_pages";
    private static final int MAX_READ_PAGES = 60;
    private static final int EXTRACT_MAX_TOKENS = 4096;
    /** Beyond this the collected text stops growing (a whole book is not what a task wants). */
    private static final int MAX_EXTRACTED = 200_000;
    private static final String EXTRACT_SYSTEM = "You transcribe text from phone screenshots. Output only the text "
            + "itself, exactly as written, in reading order, keeping paragraph breaks. Leave out the status bar, buttons, "
            + "menus, tabs, ads, page numbers and progress indicators. Do not summarize, translate, comment or add anything.";
    private static final java.util.regex.Pattern USER_DECISION =
            java.util.regex.Pattern.compile("(?i)declin|refus|confirm|拒绝|确认|不允许|commits");

    /** How long replay waits for a recorded target to appear (the screen may still be moving). */
    private static final long REPLAY_FIND_MS = 4000;
    private static final long REPLAY_POLL_MS = 250;


    interface StopSignal {
        boolean stopped();
    }

    private final Context ctx;
    private final ChatClient client;
    private final RunRecord run;
    private final StopSignal stop;
    /** Saved skill to replay before the model takes over, or null. */
    private final Skill skill;
    /** Facts and dead ends from the latest earlier run of the same task, as a prompt section, or "". */
    private String earlierNotes = "";
    /** Installed apps the task names ("label = package"), told to the model so it opens them directly. */
    private List<String> namedApps = new ArrayList<>();
    /** Active principles and patterns, fixed for the run; facts are picked per foreground app. */
    private List<Experience> generalLessons = new ArrayList<>();
    private List<Experience> allLessons = new ArrayList<>();
    private final String uiLanguage = uiLanguage();
    /** The language the user wrote the task in; summaries, questions and the answer use it. */
    private String taskLanguage = "the objective's language";
    private boolean replayComplete;
    /** The user chose "allow for this task" on a confirmation. */
    private boolean allowAllCommits;
    private final Deque<String> history = new ArrayDeque<>();
    private final Deque<RepeatState> recentStates = new ArrayDeque<>();
    /** What the user was asked to confirm and did not answer in time: the run ends. */
    private String unconfirmed;
    /** Text collected with extract_text, in order; attached to the answer at the end. */
    private final StringBuilder extracted = new StringBuilder();
    private int extractParts;
    private String lastExtract = "";
    /** Lines seen at the top of collected pages, to drop running headers. */
    private final java.util.Set<String> topLines = new java.util.HashSet<>();
    /** Openings of every collected page, so a page read again (scrolled back to) is not added twice. */
    private final java.util.Set<String> pageSignatures = new java.util.HashSet<>();
    /** The last collected page's lines (squashed), to drop what the next screen repeats. */
    private List<String> lastLines = new ArrayList<>();
    private static final java.util.regex.Pattern CHAPTER_HEAD = java.util.regex.Pattern.compile(
            "^(第[0-9零〇一二三四五六七八九十百千两]+[章节回卷集部]|Chapter\\s+\\d+)", java.util.regex.Pattern.CASE_INSENSITIVE);

    FlashLoop(Context ctx, ChatClient client, RunRecord run, StopSignal stop, Skill skill) {
        this.ctx = ctx;
        this.client = client;
        this.run = run;
        this.stop = stop;
        this.skill = skill;
    }

    void run() {
        String status = RunRecord.STOPPED;
        String answer = "";
        String nudge = null;
        int failStreak = 0;
        if (MoneyGuard.isBlockedTask(ctx, run.task)) {
            AppLog.w(AppLog.AGENT, "task involves money or a money app; not starting");
            run.answer = ctx.getString(R.string.blocked_app);
            run.endedAt = System.currentTimeMillis();
            run.status = RunRecord.FAILED;
            return;
        }
        long s0 = System.currentTimeMillis();
        earlierNotes = earlierNotes();
        long s1 = System.currentTimeMillis();
        taskLanguage = textLanguage(run.task);
        namedApps = Actions.appsNamedIn(ctx, run.task);
        long s2 = System.currentTimeMillis();
        allLessons = ExperienceStore.list(ctx);
        generalLessons = ExperienceStore.general(ctx);
        for (Experience e : generalLessons) run.lessonIds.add(e.id);
        AppLog.i(AppLog.AGENT, "run " + run.id + " setup: " + (System.currentTimeMillis() - run.startedAt) + " ms after start"
                + " (earlier notes " + (s1 - s0) + " ms, app names " + (s2 - s1) + " ms, lessons "
                + (System.currentTimeMillis() - s2) + " ms)");
        try {
            // "打开番茄阅读": opening one app needs no model call.
            String opened = skill == null ? fastOpen() : null;
            if (opened != null) {
                status = RunRecord.COMPLETED;
                answer = opened;
            }
            if (skill != null) nudge = replay();
            // Replayed steps cost no model call and do not count against the step cap.
            int replayed = run.steps.size();
            for (int turn = 1; opened == null && (run.maxSteps <= 0 || turn <= run.maxSteps); turn++) {
                int step = replayed + turn;
                if (stop.stopped()) break;
                AgentAccessibilityService a11y = AgentAccessibilityService.get();
                if (a11y == null) {
                    status = RunRecord.ERROR;
                    answer = "The accessibility service is off. Turn on Artemis On-Device in Accessibility settings.";
                    break;
                }
                boolean finalTurn = run.maxSteps > 0 && turn == run.maxSteps;
                long held = waitWhilePaused();
                if (held > 0) AppLog.i(AppLog.AGENT, "step " + step + " held " + held + " ms (our screen or the bubble panel in front)");
                long t0 = System.currentTimeMillis();
                RunState.phase(RunState.Phase.OBSERVING);
                Observation obs = Observation.capture(a11y);
                String cannot = cannotSee();
                if (cannot == null && blind(obs)) {
                    // One more look: a screen in the middle of a transition can come back empty.
                    Thread.sleep(1000);
                    obs = Observation.capture(a11y);
                    cannot = cannotSee();
                    if (cannot == null && blind(obs)) {
                        AppLog.w(AppLog.AGENT, "no screenshot and no elements twice; the accessibility service is not working");
                        cannot = ctx.getString(R.string.stopped_a11y_broken);
                    }
                }
                if (cannot != null) {
                    status = RunRecord.FAILED;
                    answer = cannot;
                    break;
                }
                long tObs = System.currentTimeMillis();
                if (MoneyGuard.isBlockedApp(ctx, obs.packageName)) {
                    AppLog.w(AppLog.AGENT, "money app in front; stopping");
                    status = RunRecord.FAILED;
                    answer = ctx.getString(R.string.blocked_app);
                    break;
                }

                long used = (long) run.promptTokens() + run.completionTokens();
                long runLimit = AppSettings.runTokenLimit(ctx);
                if (runLimit > 0 && used >= runLimit) {
                    AppLog.w(AppLog.AGENT, "run token limit reached: " + used + " of " + runLimit);
                    status = RunRecord.FAILED;
                    answer = ctx.getString(R.string.limit_run_reached, Format.tokens(used), Format.tokens(runLimit));
                    break;
                }
                RunState.phase(RunState.Phase.THINKING);
                String prompt = buildUserPrompt(obs, step, finalTurn ? FINAL_TURN_WARNING : nudge);
                ChatClient.Result r = client.complete(run.model, systemPrompt(), prompt,
                        run.screenshot ? obs.jpeg : null, tools(finalTurn), MAX_OUTPUT_TOKENS);
                long tLlm = System.currentTimeMillis();
                if (stop.stopped()) break;

                RunState.phase(RunState.Phase.ACTING);
                RunRecord.Step rec = new RunRecord.Step();
                rec.index = step;
                rec.offsetMs = t0 - run.startedAt;
                rec.app = obs.packageName;
                rec.reasoning = r.text == null ? "" : r.text.trim();
                rec.promptTokens = r.promptTokens;
                rec.completionTokens = r.completionTokens;

                boolean finished = false;
                nudge = r.toolCalls.isEmpty() ? NO_TOOL_NUDGE : null;
                // The memory describes what the current screen confirms, so it is applied before the actions.
                for (ChatClient.ToolCall call : r.toolCalls) {
                    if (!MEMORY_TOOL.equals(call.name)) continue;
                    run.memory.update(call.args);
                    rec.actions.add(MEMORY_TOOL + "() ok");
                }
                int n = 0;
                int okActions = 0;
                long pausedMs = 0;
                boolean navigated = false;
                boolean blocked = false;
                for (ChatClient.ToolCall call : r.toolCalls) {
                    if (MEMORY_TOOL.equals(call.name)) continue;
                    if (READ_TOOL.equals(call.name)) {
                        if (stop.stopped()) break;
                        RunState.phase(RunState.Phase.ACTING);
                        rec.actions.add(readPages(a11y, call.args, rec));
                        navigated = true; // pages were turned
                        continue;
                    }
                    if (EXTRACT_TOOL.equals(call.name)) {
                        // In order with the actions: after a page turn this turn, read the new page, not the old one.
                        if (stop.stopped()) break;
                        Observation page = navigated ? Observation.capture(a11y) : obs;
                        RunState.phase(RunState.Phase.THINKING);
                        rec.actions.add(extract(page, call.args, rec));
                        RunState.phase(RunState.Phase.ACTING);
                        continue;
                    }
                    if (n++ >= MAX_ACTIONS_PER_TURN) break;
                    if (blocked) {
                        rec.actions.add(call.name + " SKIPPED: an earlier action in this turn failed or waited for the user");
                        continue;
                    }
                    if (ASK_TOOL.equals(call.name)) {
                        String outcome = askUser(a11y, call.args);
                        rec.actions.add(outcome);
                        nudge = "[USER ANSWER] " + outcome;
                        // Later actions in this turn were chosen before the answer.
                        blocked = true;
                        continue;
                    }
                    pausedMs += waitWhilePaused();
                    if (stop.stopped()) break;
                    if ("finish".equals(call.name)) {
                        status = "failed".equals(call.args.optString("status")) ? RunRecord.FAILED : RunRecord.COMPLETED;
                        answer = call.args.optString("answer", "").trim();
                        // A reply cut off at the token limit can carry finish with an empty answer.
                        if (answer.isEmpty() && !rec.reasoning.isEmpty()) {
                            AppLog.w(AppLog.AGENT, "finish without answer; using the step's reasoning");
                            answer = rec.reasoning;
                        }
                        rec.actions.add("finish(" + status + ")");
                        finished = true;
                        break;
                    }
                    String outcome;
                    Observation target = obs;
                    ChatClient.ToolCall act = call;
                    if (navigated && !hasIndex(call) && (call.args.has("x") || call.args.has("y"))) {
                        // A point chosen on the old screen; after a screen change it lands somewhere else.
                        outcome = call.name + " SKIPPED: x,y were chosen before an earlier action in this turn may have "
                                + "changed the screen; observe again";
                    } else {
                        if (hasIndex(call)) {
                            // The screen can move while the model thinks or after an earlier action:
                            // act on the same element in a fresh read, found again by its label.
                            target = Observation.capture(a11y, false);
                            act = retarget(obs, target, call);
                        }
                        String declined = act == null ? null : confirm(a11y, target, act);
                        outcome = act == null
                                ? call.name + " SKIPPED: the target is no longer on screen (the screen changed); observe again"
                                : declined != null ? declined
                                : Actions.execute(a11y, target, act);
                    }
                    if (outcome.contains("FAILED") || outcome.contains("SKIPPED")) {
                        rec.failedAction = true;
                        blocked = true;
                    } else {
                        okActions++;
                        JSONObject replayable = Skill.action(target, act, outcome);
                        if (replayable != null) rec.replay.add(replayable);
                    }
                    if (NAVIGATING.contains(call.name)) navigated = true;
                    rec.actions.add(outcome);
                }
                long tAct = System.currentTimeMillis();
                rec.obsMs = tObs - t0;
                rec.llmMs = tLlm - tObs;
                rec.actMs = tAct - tLlm - pausedMs;
                if (obs.jpeg != null) {
                    try {
                        RunStore.saveScreenshot(ctx, run.id, step, obs.jpeg);
                        rec.hasScreenshot = true;
                    } catch (Exception e) {
                        AppLog.w(AppLog.AGENT, "step screenshot not saved: " + e.getMessage());
                    }
                }
                run.steps.add(rec);
                RunState.stepAdded();
                saveProgress();
                AppLog.i(AppLog.AGENT, String.format(Locale.US,
                        "#%d obs %dms llm %dms act %dms | tok %d/%d | %s | output chars: text %d, %s", step, rec.obsMs,
                        rec.llmMs, rec.actMs, rec.promptTokens, rec.completionTokens, actionNames(r.toolCalls),
                        rec.reasoning.length(), argSizes(r.toolCalls)));

                remember(rec);
                if (finished) break;
                if (unconfirmed != null) {
                    AppLog.w(AppLog.AGENT, "confirmation unanswered; stopping");
                    status = RunRecord.FAILED;
                    answer = ctx.getString(R.string.stopped_unconfirmed, unconfirmed);
                    break;
                }
                int repeats = countRepeat(obs, rec);
                if (repeats >= REPEAT_STOP) {
                    AppLog.w(AppLog.AGENT, "no progress: same screen+action " + repeats + "x; stopping");
                    status = RunRecord.FAILED;
                    answer = ctx.getString(R.string.stopped_no_progress, REPEAT_WINDOW, repeats);
                    break;
                }
                if (repeats == REPEAT_WARN && nudge == null) nudge = REPEAT_WARNING;
                failStreak = rec.failedAction && okActions == 0 ? failStreak + 1 : 0;
                if (failStreak >= FAIL_STOP) {
                    AppLog.w(AppLog.AGENT, "all actions failed " + failStreak + " steps in a row; stopping");
                    status = RunRecord.FAILED;
                    answer = ctx.getString(R.string.stopped_failures, failStreak);
                    break;
                }
                if (failStreak == FAIL_WARN && nudge == null) nudge = FAIL_WARNING;
                boolean declined = false, acted = false;
                for (String a : rec.actions) {
                    if (a.contains("SKIPPED: the user declined") || a.contains("never pays")) declined = true;
                    if (!a.startsWith(MEMORY_TOOL)) acted = true;
                }
                if (declined) nudge = DECLINED_NOTICE;
                else if (!acted && !r.toolCalls.isEmpty() && nudge == null) nudge = MEMORY_ONLY_NUDGE;
                if (rec.failedAction && nudge == null) nudge = RECOVER_NOTICE;
                if (finalTurn) {
                    status = RunRecord.FAILED;
                    answer = "Reached the step limit (" + run.maxSteps + ") before the task finished.";
                }
            }
        } catch (InterruptedException e) {
            status = RunRecord.STOPPED;
            Thread.currentThread().interrupt();
        } catch (ChatClient.LimitReached e) {
            status = RunRecord.FAILED;
            answer = ctx.getString(R.string.limit_daily_reached, Format.tokens(UsageStore.todayTokens(ctx)),
                    Format.tokens(AppSettings.dailyTokenLimit(ctx)));
        } catch (Exception e) {
            if (stop.stopped()) {
                status = RunRecord.STOPPED;
            } else {
                status = RunRecord.ERROR;
                String msg = String.valueOf(e.getMessage());
                // Billing refusals read as a raw JSON error; say what to check instead.
                answer = msg.contains("Arrearage") || msg.contains("overdue-payment") || msg.contains("insufficient_quota")
                        ? ctx.getString(R.string.error_billing) + "\n\n" + e.getClass().getSimpleName() + ": " + msg
                        : e.getClass().getSimpleName() + ": " + msg;
            }
        }
        if (RunRecord.STOPPED.equals(status) && answer.isEmpty()) answer = ctx.getString(R.string.stopped_by_you);
        if (skill != null && !RunRecord.STOPPED.equals(status)) {
            SkillStore.recordOutcome(ctx, skill.id, replayComplete && RunRecord.COMPLETED.equals(status));
        }
        if (extracted.length() > 0) {
            // The text itself, not the model's retelling of it; also kept in the run folder (extracted.txt).
            answer = (answer.isEmpty() ? "" : answer + "\n\n")
                    + ctx.getString(R.string.extracted_header, extracted.length()) + "\n" + extracted;
        }
        run.answer = answer;
        run.endedAt = System.currentTimeMillis();
        run.status = status;
        AppLog.i(AppLog.AGENT, String.format(Locale.US, "run %s: %s | %d steps | %.1fs | tokens %d/%d",
                run.id, status, run.steps.size(), run.durationMs() / 1000f, run.promptTokens(), run.completionTokens()));
    }

    // ------------------------------------------------------------------ the user's say

    /**
     * Asks the user before a sensitive action (see {@link Sensitive}). Returns null to go ahead,
     * or the ledger entry of the declined action.
     */
    private String confirm(AgentAccessibilityService a11y, Observation obs, ChatClient.ToolCall call)
            throws InterruptedException {
        // Money is never moved, whatever the confirmation setting or earlier answers say.
        if (MoneyGuard.isMoneyAction(obs, call)) {
            AppLog.w(AppLog.AGENT, call.name + ": money action refused");
            return call.name + " SKIPPED: Artemis never pays, transfers money or buys. Do not try another way; "
                    + "record it as not done and tell the user to do this step themselves.";
        }
        if (allowAllCommits || !AppSettings.confirmSensitive(ctx)) return null;
        String what = Sensitive.check(obs, call, homePackage());
        if (what == null) return null;
        RunState.Phase before = RunState.phase();
        RunState.phase(RunState.Phase.WAITING_USER);
        int pick = UserPrompt.ask(a11y, ctx.getString(R.string.confirm_title), what, java.util.Arrays.asList(
                ctx.getString(R.string.confirm_allow), ctx.getString(R.string.confirm_allow_all),
                ctx.getString(R.string.confirm_deny)), true, stop);
        RunState.phase(before);
        AppLog.i(AppLog.AGENT, call.name + ": confirmation " + (pick == 0 ? "allowed" : pick == 1 ? "allowed for the task"
                : pick == 2 ? "declined" : "unanswered"));
        if (pick == 0) return null;
        if (pick == 1) {
            allowAllCommits = true;
            return null;
        }
        if (pick != 2 && !stop.stopped()) {
            // Nobody is looking at the phone: going on would only pile up more questions.
            unconfirmed = what;
            return call.name + " SKIPPED: nobody answered the confirmation for " + what + "; the task ends here.";
        }
        return call.name + " SKIPPED: the user declined " + what + ". Do not do it, retry it or reach the same result another way; record it in "
                + "update_memory `completed` as not done (declined by the user), not in `dead_ends`; go on with the "
                + "other parts, and say so in the answer.";
    }

    private static String what(String declinedEntry) {
        int at = declinedEntry.indexOf(". Do not");
        return at > 0 ? declinedEntry.substring(0, at) : declinedEntry;
    }

    /** Shows the agent's question with its options; returns the ledger entry with the user's choice. */
    private String askUser(AgentAccessibilityService a11y, JSONObject args) throws InterruptedException {
        String question = args.optString("question").trim();
        List<String> options = new ArrayList<>();
        JSONArray o = args.optJSONArray("options");
        for (int i = 0; o != null && i < o.length() && options.size() < 4; i++) {
            String opt = o.optString(i).trim();
            if (!opt.isEmpty()) options.add(clip(opt, 60));
        }
        String head = "ask_user('" + clip(question, 80) + "') -> ";
        if (question.isEmpty() || options.size() < 2) return head + "FAILED: give a question and 2-4 options";
        List<String> shown = new ArrayList<>(options);
        shown.add(ctx.getString(R.string.ask_stop));
        RunState.Phase before = RunState.phase();
        RunState.phase(RunState.Phase.WAITING_USER);
        int pick = UserPrompt.ask(a11y, ctx.getString(R.string.ask_title), question, shown, false, stop);
        RunState.phase(before);
        if (pick == options.size()) {
            AgentService.stop(ctx);
            return head + "the user chose to stop the task";
        }
        if (pick == UserPrompt.NO_ANSWER) {
            return head + "no answer from the user; do not guess: finish(status=\"failed\") explaining what you needed";
        }
        return head + "the user chose '" + options.get(pick) + "'";
    }

    // ------------------------------------------------------------------ skill replay

    /**
     * Replays the skill's actions without model calls, each one recorded as a step. Stops at the
     * first action whose app or target is not on screen, or that fails; the model then carries on
     * from there. Returns the notice for the model's first turn.
     */
    private String replay() throws InterruptedException {
        run.skillId = skill.id;
        int total = skill.actions.size();
        for (int i = 0; i < total; i++) {
            if (stop.stopped()) return null;
            waitWhilePaused();
            AgentAccessibilityService a11y = AgentAccessibilityService.get();
            if (a11y == null) return null;
            JSONObject act = skill.actions.get(i);
            long t0 = System.currentTimeMillis();
            RunState.phase(RunState.Phase.OBSERVING);
            Observation obs;
            int index;
            boolean appOk;
            long deadline = t0 + REPLAY_FIND_MS;
            while (true) {
                obs = Observation.capture(a11y, false);
                index = Skill.find(obs, act);
                appOk = !Skill.needsApp(act) || act.optString("app").equals(obs.packageName);
                if ((appOk && index != Skill.NOT_FOUND) || System.currentTimeMillis() > deadline) break;
                Thread.sleep(REPLAY_POLL_MS);
            }
            if (MoneyGuard.isBlockedApp(ctx, obs.packageName)) return null;
            if (!appOk || index == Skill.NOT_FOUND) {
                AppLog.i(AppLog.AGENT, "replay: step " + (i + 1) + "/" + total + " target not on screen; model takes over");
                return replayNotice(i, total, !appOk
                        ? "the screen is in " + obs.packageName + ", the recorded step expected " + act.optString("app")
                        : "the recorded target '" + clip(act.optString("key"), 60) + "' is not on screen");
            }
            long tObs = System.currentTimeMillis();
            RunState.phase(RunState.Phase.ACTING);
            ChatClient.ToolCall call;
            try {
                call = Skill.toCall(act, index);
            } catch (Exception e) {
                return replayNotice(i, total, "the recorded step is unreadable");
            }
            String declined = confirm(a11y, obs, call);
            String outcome = declined != null ? declined : Actions.execute(a11y, obs, call);
            RunRecord.Step rec = new RunRecord.Step();
            rec.index = run.steps.size() + 1;
            rec.offsetMs = t0 - run.startedAt;
            rec.app = obs.packageName;
            rec.replayed = true;
            rec.obsMs = tObs - t0;
            rec.actMs = System.currentTimeMillis() - tObs;
            rec.actions.add(outcome);
            boolean failed = outcome.contains("FAILED") || outcome.contains("SKIPPED");
            if (failed) {
                rec.failedAction = true;
            } else {
                JSONObject again = Skill.action(obs, call, outcome);
                if (again != null) rec.replay.add(again);
            }
            run.steps.add(rec);
            RunState.stepAdded();
            saveProgress();
            remember(rec);
            AppLog.i(AppLog.AGENT, String.format(Locale.US, "#%d replay obs %dms act %dms | %s",
                    rec.index, rec.obsMs, rec.actMs, call.name));
            if (failed) return replayNotice(i + 1, total, declined != null ? "the user declined a step: " + what(declined)
                    : "the replayed action failed");
        }
        replayComplete = true;
        return "[REPLAY] Steps 1-" + total + " replayed a saved skill for this objective, without model calls. "
                + "Check the current screen: if it shows the objective is achieved, call finish with the answer; "
                + "otherwise continue the task from here.";
    }

    private static String replayNotice(int done, int total, String reason) {
        return "[REPLAY] " + (done == 0 ? "No step" : "Steps 1-" + done) + " of a saved " + total
                + "-step skill for this objective could be replayed (" + reason + "). "
                + "Continue the task from the current screen.";
    }

    /**
     * The user opened the bubble panel: hold here until it is closed or the run is stopped, so
     * the screen stays still while they look and Stop is never raced by the next action.
     * Time spent paused is not attributed to any step phase.
     */
    private long waitWhilePaused() throws InterruptedException {
        long t0 = System.currentTimeMillis();
        while (RunState.paused() && !stop.stopped()) Thread.sleep(100);
        return System.currentTimeMillis() - t0;
    }

    /** Keeps the record on disk current, so a run cut short (process killed) keeps its steps. */
    private void saveProgress() {
        try {
            RunStore.save(ctx, run);
        } catch (Exception e) {
            AppLog.w(AppLog.AGENT, "run progress not saved: " + e.getMessage());
        }
    }

    private static String actionNames(List<ChatClient.ToolCall> calls) {
        if (calls.isEmpty()) return "(no tool call)";
        List<String> names = new ArrayList<>();
        for (ChatClient.ToolCall c : calls) names.add(c.name);
        return TextUtils.join(",", names);
    }

    // ------------------------------------------------------------------ prompt

    private String systemPrompt() {
        return "# ROLE & OBJECTIVE\n"
                + "You are an autonomous and highly efficient Android Device Execution Agent running on the phone itself. "
                + "Your goal is to accomplish the user's objective on the device.\n\n"
                + "**Objective: " + run.task + "**\n\n"
                + "# 1. COGNITIVE PROTOCOL\n"
                + "In every turn, think through observation, planning and action in that order. Before calling a tool, "
                + "write one or two short sentences covering those three phases (what the screen shows, what you do next "
                + "and why); they are kept in the execution history. Keep them short: every word costs the user time.\n"
                + "- Turn 1 only: briefly decompose the objective into its parts and record them with `update_memory` "
                + "(the first part under `next`), and in the same turn already take the first action (e.g. `open_app`) "
                + "or `finish`: a turn with only `update_memory` wastes a round trip.\n\n"
                + "# 1b. ANSWER DIRECTLY WHEN YOU CAN\n"
                + "Each turn shows PHONE STATUS, read straight from the system: time, date, weekday, battery, network, "
                + "Wi-Fi/Bluetooth/airplane on or off, ringer, do not disturb, volume, brightness, screen timeout, storage, "
                + "device model and Android version. If the objective only asks for something PHONE STATUS answers (or "
                + "plain knowledge or arithmetic), call `finish` at once with the answer and do not open any app. Only use "
                + "the phone's apps when the objective needs something done in an app, needs information only an app shows, "
                + "or explicitly asks to open or use an app (e.g. \"打开时钟看看几点\"): then do it in that app. "
                + "PHONE STATUS is read from the system and is exact: do not double-check it in an app, even if a lesson "
                + "below says where an app shows that value. Give such an answer through `finish`, never as plain text: "
                + "a turn without a tool call wastes a round trip.\n"
                + "Every word you output costs the user time: no `update_memory` in the turn that calls `finish` (the "
                + "task ends), and leave out optional arguments you do not need.\n\n"
                + "# 2. DYNAMIC ENVIRONMENT\n"
                + "The device keeps changing while you think (1-5 s turn latency). If the screen progressed further than "
                + "expected, adapt instead of treating it as an error. For loading spinners or transitions, use `wait`.\n\n"
                + "# 3. HISTORY AND TASK MEMORY\n"
                + "You see a short text log of your last " + HISTORY_STEPS + " steps (`Step N [T+mm:ss]`) and only the latest "
                + "screenshot; older steps are dropped. TASK MEMORY is kept for the whole task and is your source of truth "
                + "about progress. Call `update_memory` (next to your action, in the same turn) whenever:\n"
                + "- the current screen confirms a part of the objective is done (add it to `completed`);\n"
                + "- you find something you will need later: where a feature is, a search term that works, a value to "
                + "report (add it to `facts`);\n"
                + "- a path proved useless: no results, feature not there, repeated no-change (add it to `dead_ends`, "
                + "and do not try it again);\n"
                + "- the plan changes (`next`).\n"
                + "Each list you pass replaces the old one, so pass the full list. Before concluding that something is "
                + "impossible or missing, check `facts` and `completed`: you may have found or done it already.\n\n"
                + "# 4. STAGNATION\n"
                + "If the same action on the same target twice produced no substantial change, stop retrying it and choose "
                + "another path (a different gesture such as long_press, scroll, back, a different element, reopen the app).\n\n"
                + "# 5. ACTION RULES\n"
                + "1. Prefer the element index. The `--- Visible UI Elements ---` list numbers every element (`[3] Text: 'Wi-Fi' | Bounds: ...`). "
                + "When the target is listed, pass `index`. Indices belong to the current observation only; never reuse an index from an earlier turn. "
                + "Within one turn every index refers to the current list; if an earlier action changes the screen, later "
                + "actions whose target is gone (and any x,y action after a tap, swipe, back, home or open_app) are skipped, "
                + "so only chain actions on the same screen (e.g. type_text then tap Send).\n"
                + "2. Otherwise use normalized coordinates `x`,`y` on a 0-1000 scale (of screen width / height) and give `target_description`. "
                + "Element bounds in the list use the same 0-1000 scale. The list can also contain elements of a page that is "
                + "covered by the page on top; trust the screenshot for what is actually visible.\n"
                + "3. Hold-to-act controls (\"hold to talk\", \"hold to record\", press-and-hold menus) need `long_press` with a "
                + "`duration_ms` long enough for the action (e.g. 3000 ms to record a short voice message; the finger lifts at the end, which "
                + "usually sends). A plain `tap` on them does nothing useful.\n"
                + "4. To start an app, call `open_app` with its label or package name; it finds any installed app and opens "
                + "it on its start screen. Never swipe through home screen pages or the app drawer to look for an icon. "
                + (namedApps.isEmpty() ? "" : "Installed apps named in the objective: " + TextUtils.join("; ", namedApps)
                        + ". If the first part happens in one of them, open it with `open_app` in your first turn. ")
                + "If `open_app` says the app is not in front yet, a dialog is usually asking to allow it: handle the "
                + "dialog instead of launching again.\n"
                + "4b. To read or collect longer content of any kind (an article, a document, a chat history, a list, "
                + "chapters of a book): once its start is on screen, call `read_pages` with how this content moves on "
                + "(`swipe_up` when it scrolls, `swipe_left` or `tap_right` when it turns by pages), a page cap, and `stop_at`: "
                + "text that begins the part after the wanted one (the next heading, chapter, date or name; e.g. \"第4章\" "
                + "for the first three chapters), or leave stop_at out to read to the end or the cap. It reads and moves on "
                + "by itself, so one call covers many screens. Use `extract_text` for a single screen. The text is collected "
                + "and given to the user with your answer automatically: never copy it into memory or into finish. Check the "
                + "result of read_pages, then continue or finish.\n"
                + "4b. For an alarm, a timer, a web search, a new contact, a new calendar event or opening a settings "
                + "page, call `shortcut` first: one call instead of many taps. After an alarm or timer says ok, call "
                + "`finish`; a contact or event form opens filled in, so check it and tap Save; a search or settings "
                + "page opens ready to read or change. Only if it FAILED, do it by hand in the app.\n"
                + "5. You may call up to " + MAX_ACTIONS_PER_TURN + " action tools per turn (update_memory and extract_text do not count); "
                + "they run in order, and the rest of the turn stops at the first failed or skipped action.\n"
                + "6. If `type_text` reports no editable field, it has put your text on the clipboard: long-press the input "
                + "field and tap Paste (粘贴) instead of typing letter by letter on the keyboard. Never tap Paste at any other "
                + "time: the clipboard may hold the user's private data.\n"
                + "7. Language of searches and labels, in this order: (a) the language the current screen shows (each turn "
                + "says which script dominates the screen text; check the screenshot too); (b) the phone's system language ("
                + uiLanguage + ") when the screen has too little text to tell; (c) only if both fail, the objective's "
                + "language, synonyms and other paths. Translate the objective's terms into that language before searching "
                + "or looking for a menu item (e.g. 定时开关机 is 'Scheduled power on/off' on an English screen, and stays "
                + "定时开关机 on a Chinese one). Answer the user in " + taskLanguage + ".\n"
                + "8. Set `commits: true` and a `summary` of what will happen, in " + taskLanguage + " (e.g. \"Send 'see you "
                + "tomorrow' to Alex\" for an English objective), before a tap that: reaches other people (sends, posts, "
                + "shares, calls, invites); spends or moves money; deletes, erases, uninstalls, resets or cannot be undone; "
                + "changes security or privacy (passwords, lock screen, permissions, accounts, location, sync); or does "
                + "something the objective did not ask for. The user is asked to confirm; if they decline, do not do it. "
                + "Do not set it for what the objective explicitly asks that only affects the user and can be undone: "
                + "turning a setting on or off (dark mode, brightness, Wi-Fi, Bluetooth, volume, Do Not Disturb), saving "
                + "the user's own item (a contact, alarm, event, note), opening, searching or playing.\n"
                + "9. When you genuinely cannot tell what the user wants (two contacts with the same name, which account, "
                + "a choice the objective leaves open), call `ask_user` alone in a turn with a short question and 2-4 "
                + "options, in " + taskLanguage + ". Do not ask about things the screen can answer.\n"
                + "\n"
                + lessonsSection()
                + "# 6. TERMINATION (`finish`)\n"
                + "- A part that involves another person (a call, a meeting invite, a friend request, a message) is done once "
                + "you have performed it. If they reject, decline, are busy or do not answer, that is still done: record it in "
                + "`completed` with the outcome (e.g. \"called Alex: he rejected the call\"), move on, and never place, send "
                + "or invite again. Mention the outcome in `answer`.\n"
                + "- Call `finish(status=\"completed\", answer=...)` once every part of the objective is done: parts listed "
                + "in TASK MEMORY as completed count as done and need not be visible again (never go back to re-check them); "
                + "the last part must be visible on the current screen. Put the requested information in `answer`, in "
                + taskLanguage + ".\n"
                + "- Call `finish(status=\"failed\", answer=...)` with the exact blocking reason if the task is impossible.\n"
                + "- Sign-in walls: never sign in, create an account, or enter a password or verification code for the user. "
                + "A sign-in prompt with Skip / Not now / 跳过 / 以后再说 may be dismissed once; if a sign-in screen comes back "
                + "(after Skip, Back or reopening the app), or the app cannot be used without an account (e.g. \"no "
                + "calendars synced\"), it is required: stop at once with `finish(status=\"failed\")` and say which app needs "
                + "which account (e.g. \"日历需要先登录 Google 账号\"). Do not reopen the app or look for another way in.";
    }

    private String buildUserPrompt(Observation obs, int step, String notice) {
        StringBuilder sb = new StringBuilder(earlierNotes).append(appFacts(obs.packageName))
                .append(run.memory.render()).append('\n');
        if (!history.isEmpty()) {
            sb.append("# EXECUTION HISTORY (last ").append(history.size()).append(" steps)\n");
            for (String h : history) sb.append(h).append('\n');
            sb.append('\n');
        }
        if (notice != null) sb.append(notice).append("\n\n");
        sb.append("# PHONE STATUS\n").append(PhoneStatus.line(ctx)).append("\n\n");
        sb.append("# CURRENT OBSERVATION [").append(clock(System.currentTimeMillis())).append("] (step ").append(step);
        if (run.maxSteps > 0) sb.append(" of max ").append(run.maxSteps);
        sb.append(")\n");
        sb.append("Foreground app: ").append(obs.packageName.isEmpty() ? "unknown" : obs.packageName)
                .append(" | Screen text: ").append(screenScript(obs))
                .append(" | Phone language: ").append(uiLanguage).append('\n');
        if (!run.screenshot) sb.append("No screenshot is attached (text-only mode); rely on the element list.\n");
        else if (obs.jpeg == null) sb.append("Screenshot unavailable (").append(obs.screenshotError).append("); rely on the element list.\n");
        sb.append("--- Visible UI Elements ---\n").append(obs.elementsText());
        return sb.toString();
    }

    private void remember(RunRecord.Step s) {
        String thought = s.replayed ? "(replayed from a saved skill)"
                : s.failedAction ? "(this step failed; its reading of the screen may be wrong) " + clip(s.reasoning, 200)
                : clip(s.reasoning, 300);
        history.addLast("Step " + s.index + " [" + clock(run.startedAt + s.offsetMs) + "] (" + s.app + "): "
                + thought + " -> "
                + (s.actions.isEmpty() ? "(no tool call)" : TextUtils.join(" ; ", s.actions)));
        while (history.size() > HISTORY_STEPS) history.removeFirst();
    }

    /**
     * Which writing system dominates the screen's own text (quoted label text only, not the list's
     * English field names): a hint for the language to search and look for labels in.
     */
    static String screenScript(Observation obs) {
        java.util.Map<String, Integer> counts = new java.util.HashMap<>();
        int total = 0;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?:Text|Desc|Hint): '([^']*)'").matcher("");
        for (Observation.Element e : obs.elements) {
            m.reset(e.label);
            while (m.find()) {
                String text = m.group(1);
                for (int i = 0; i < text.length(); ) {
                    int cp = text.codePointAt(i);
                    i += Character.charCount(cp);
                    if (!Character.isLetter(cp)) continue;
                    String script = scriptName(Character.UnicodeScript.of(cp));
                    counts.put(script, counts.getOrDefault(script, 0) + 1);
                    total++;
                }
            }
        }
        if (total < 10) return "too little text to tell";
        String top = null;
        for (java.util.Map.Entry<String, Integer> c : counts.entrySet()) {
            if (top == null || c.getValue() > counts.get(top)) top = c.getKey();
        }
        int pct = Math.round(100f * counts.get(top) / total);
        return pct >= 60 ? "mostly " + top + " (" + pct + "%)" : "mixed, largest " + top + " (" + pct + "%)";
    }

    private static String scriptName(Character.UnicodeScript s) {
        switch (s) {
            case HAN: return "Chinese characters";
            case LATIN: return "Latin script (e.g. English)";
            case HIRAGANA: case KATAKANA: return "Japanese kana";
            case HANGUL: return "Korean";
            case CYRILLIC: return "Cyrillic (e.g. Russian)";
            case ARABIC: return "Arabic";
            case THAI: return "Thai";
            case DEVANAGARI: return "Devanagari (e.g. Hindi)";
            default: return s.name();
        }
    }

    /** Principles and patterns learned from earlier tasks, as a system-prompt section, or "". */
    private String lessonsSection() {
        if (generalLessons.isEmpty()) return "";
        StringBuilder sb = new StringBuilder("# LESSONS FROM EARLIER TASKS ON THIS PHONE\n"
                + "Advice distilled from earlier runs; apply it where it fits, and trust the current screen when it disagrees.\n");
        for (Experience e : generalLessons) sb.append("- ").append(e.promptLine()).append('\n');
        return sb.append('\n').toString();
    }

    /** Facts learned earlier about the app in front, as a prompt section, or "". */
    private String appFacts(String pkg) {
        if (pkg == null || pkg.isEmpty()) return "";
        List<Experience> facts = ExperienceStore.facts(allLessons, pkg);
        if (facts.isEmpty()) return "";
        StringBuilder sb = new StringBuilder("# LEARNED EARLIER ABOUT ").append(pkg).append('\n');
        for (Experience e : facts) {
            sb.append("- ").append(e.promptLine()).append('\n');
            if (!run.lessonIds.contains(e.id)) run.lessonIds.add(e.id);
        }
        return sb.append('\n').toString();
    }

    /**
     * The language a text is written in, for the prompt: Chinese, Japanese, Korean, English (Latin
     * script) and a few others by script; falls back to "the objective's language".
     */
    static String textLanguage(String text) {
        int han = 0, kana = 0, hangul = 0, latin = 0, cyrillic = 0, arabic = 0;
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            if (!Character.isLetter(cp)) continue;
            switch (Character.UnicodeScript.of(cp)) {
                case HAN: han++; break;
                case HIRAGANA: case KATAKANA: kana++; break;
                case HANGUL: hangul++; break;
                case LATIN: latin++; break;
                case CYRILLIC: cyrillic++; break;
                case ARABIC: arabic++; break;
                default: break;
            }
        }
        if (kana > 0) return "Japanese (the objective's language)";
        if (hangul > 0) return "Korean (the objective's language)";
        if (han > 0) return "Chinese (the objective's language)";
        if (cyrillic > latin && cyrillic > arabic) return "the objective's language (Cyrillic script)";
        if (arabic > latin) return "Arabic (the objective's language)";
        if (latin > 0) return "English, or whatever language the objective is written in";
        return "the objective's language";
    }

    /** The phone's own language (not this app's in-app language choice). */
    private static String uiLanguage() {
        java.util.Locale l = android.content.res.Resources.getSystem().getConfiguration().getLocales().get(0);
        return l.getDisplayName(java.util.Locale.ENGLISH) + " (" + l.toLanguageTag() + ")";
    }

    /**
     * What the latest earlier run of the same task (case, spaces and punctuation ignored) found
     * and ruled out, so a second run does not repeat the first one's detours.
     */
    private String earlierNotes() {
        String task = Skill.normalize(run.task);
        for (RunRecord r : RunStore.list(ctx)) {
            if (r.id.equals(run.id) || !Skill.normalize(r.task).equals(task)) continue;
            if (r.memory.facts.isEmpty() && r.memory.deadEnds.isEmpty()) continue;
            StringBuilder sb = new StringBuilder("# NOTES FROM AN EARLIER RUN OF THIS SAME TASK (it ended: ")
                    .append(r.status).append(")\n");
            // The user's earlier decisions (declined confirmations) are not carried over: a new run of
            // the task is a new request, and a "declined" note would send the agent around the decline.
            for (String f : r.memory.facts) if (!USER_DECISION.matcher(f).find()) sb.append("- found: ").append(f).append('\n');
            for (String d : r.memory.deadEnds) {
                if (!USER_DECISION.matcher(d).find()) sb.append("- dead end, skip it: ").append(d).append('\n');
            }
            return sb.append("Start from what was found and skip the dead ends; the screen may differ, so check it.\n\n")
                    .toString();
        }
        return "";
    }

    private static boolean hasIndex(ChatClient.ToolCall call) {
        return call.args.has("index") && !call.args.isNull("index");
    }

    /**
     * The call aimed at the same element in a fresh read of the screen: same label, nearest to
     * where it was. Null when it is gone; the call unchanged when its index was invalid anyway
     * (the action then reports that).
     */
    private static ChatClient.ToolCall retarget(Observation old, Observation fresh, ChatClient.ToolCall call) {
        int i = call.args.optInt("index", -1);
        if (i < 0 || i >= old.elements.size()) return call;
        Observation.Element e = old.elements.get(i);
        int j = Skill.find(fresh, Skill.key(e.label), old.nx(e.cx()), old.ny(e.cy()));
        if (j == Skill.NOT_FOUND) {
            AppLog.i(AppLog.AGENT, call.name + ": target " + i + " gone after the screen changed; skipped");
            return null;
        }
        if (j != i) AppLog.i(AppLog.AGENT, call.name + ": target moved " + i + " -> " + j);
        try {
            return new ChatClient.ToolCall(call.name, new JSONObject(call.args.toString()).put("index", j));
        } catch (Exception ex) {
            return call;
        }
    }

    /**
     * Records this step's (screen, actions) state and returns how often it occurs in the last
     * {@link #REPEAT_WINDOW} steps: the same actions on a screen that is mostly the same. A loop
     * rarely meets exactly the same screen again (a keyboard comes and goes, a field fills in),
     * so screens sharing {@link #SAME_SCREEN} of their elements count as one. Digits are dropped
     * so clocks, timers and shifting element indices do not make a state look new, and memory
     * updates are left out: they change every turn without moving anything.
     */
    private int countRepeat(Observation obs, RunRecord.Step rec) {
        Set<String> screen = new HashSet<>();
        screen.add("app:" + obs.packageName);
        for (Observation.Element e : obs.elements) screen.add(e.label.replaceAll("\\d", ""));
        List<String> acts = new ArrayList<>();
        for (String a : rec.actions) if (!a.startsWith(MEMORY_TOOL)) acts.add(a);
        // A book reader draws its text, so every page has the same element list: the screenshot tells pages apart.
        byte[] thumb = thumbnail(run.screenshot ? obs.jpeg : null);
        RepeatState state = new RepeatState(screen, TextUtils.join(";", acts).replaceAll("\\d", ""), thumb);
        recentStates.addLast(state);
        while (recentStates.size() > REPEAT_WINDOW) recentStates.removeFirst();
        int count = 0;
        for (RepeatState st : recentStates) if (st.sameAs(state)) count++;
        return count;
    }

    private static final int THUMB_W = 72, THUMB_H = 160;

    /** The screenshot as THUMB_W x THUMB_H greyscale, status bar left out; null without one. */
    static byte[] thumbnail(byte[] jpeg) {
        if (jpeg == null) return null;
        try {
            android.graphics.BitmapFactory.Options o = new android.graphics.BitmapFactory.Options();
            o.inSampleSize = 2;
            android.graphics.Bitmap full = android.graphics.BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, o);
            if (full == null) return null;
            int top = full.getHeight() * 6 / 100; // status bar: the clock changes every minute
            android.graphics.Bitmap crop = android.graphics.Bitmap.createBitmap(full, 0, top, full.getWidth(), full.getHeight() - top);
            android.graphics.Bitmap small = android.graphics.Bitmap.createScaledBitmap(crop, THUMB_W, THUMB_H, true);
            int[] px = new int[THUMB_W * THUMB_H];
            small.getPixels(px, 0, THUMB_W, 0, 0, THUMB_W, THUMB_H);
            byte[] out = new byte[px.length];
            for (int i = 0; i < px.length; i++) {
                int c = px[i];
                out[i] = (byte) ((((c >> 16) & 0xff) * 30 + ((c >> 8) & 0xff) * 59 + (c & 0xff) * 11) / 100);
            }
            return out;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * The same screen by its pixels: under 1% of them changed clearly. Without screenshots to
     * compare, the element list alone decides (as before).
     */
    static boolean sameScreen(byte[] a, byte[] b) {
        if (a == null || b == null || a.length == 0 || b.length != a.length) return true;
        int changed = 0, limit = a.length / 100;
        for (int i = 0; i < a.length; i++) {
            if (Math.abs((a[i] & 0xff) - (b[i] & 0xff)) > 24 && ++changed > limit) return false;
        }
        return true;
    }

    /**
     * The same page transcribed twice: two readings of one screenshot rarely match exactly, so the
     * openings (first 40 letters, spaces and punctuation left out) decide.
     */
    static boolean samePage(String a, String b) {
        String x = a.replaceAll("[\\s\\p{Punct}，。！？、；：“”‘’（）《》…—]+", ""),
                y = b.replaceAll("[\\s\\p{Punct}，。！？、；：“”‘’（）《》…—]+", "");
        if (x.isEmpty() || y.isEmpty()) return false;
        int n = Math.min(40, Math.min(x.length(), y.length()));
        return x.substring(0, n).equals(y.substring(0, n));
    }

    /**
     * extract_text: transcribes the reading text on the current screen into the run's collected
     * text; the model only learns how much and where it ended.
     */
    private String extract(Observation obs, JSONObject args, RunRecord.Step rec) throws Exception {
        if (extracted.length() >= MAX_EXTRACTED) {
            return EXTRACT_TOOL + ": not added, " + MAX_EXTRACTED + " characters are already collected; finish now";
        }
        String text = transcribe(obs, args.optString("what").trim(), rec);
        if (text == null) {
            return EXTRACT_TOOL + " FAILED: no screenshot to read (text-only model or a secure screen) and no text in the element list";
        }
        if (text.isEmpty()) return EXTRACT_TOOL + ": no reading text on this screen";
        if (!collect(text)) {
            return EXTRACT_TOOL + ": not added, it is the same text as the last extraction (the page did not change); turn the page first";
        }
        return EXTRACT_TOOL + " ok: " + text.length() + " characters from this screen (collected " + extracted.length()
                + " in " + extractParts + " parts; kept for the answer, do not copy them). This page ends with: \""
                + ending(text) + "\"";
    }

    /** Pages transcribed at the same time by read_pages; the rest waits in page order. */
    private static final int READ_PARALLEL = 3;

    /**
     * read_pages: reads page after page without a model step in between, and without waiting for
     * each page's transcription: the screenshot goes to a reader thread (up to {@link #READ_PARALLEL}
     * at once) and the page is turned right away; results are added in page order. Stops at the
     * stop text (kept out), when the screen stops changing after a turn (the end, or the turn does
     * nothing), at the page cap, or on a stop. Pages read past a stop are discarded.
     */
    private String readPages(AgentAccessibilityService a11y, JSONObject args, RunRecord.Step rec) throws Exception {
        int cap = Math.max(1, Math.min(MAX_READ_PAGES, args.optInt("pages", 20)));
        String turn = args.optString("turn", "swipe_left");
        String stopAt = args.optString("stop_at").trim();
        String what = args.optString("what").trim();
        ReadState st = new ReadState(cap);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(READ_PARALLEL);
        final java.util.List<ChatClient> readers = java.util.Collections.synchronizedList(new ArrayList<>());
        final ThreadLocal<ChatClient> reader = ThreadLocal.withInitial(() -> {
            ChatClient c = client.copy().noThinking(true);
            readers.add(c);
            return c;
        });
        java.util.ArrayDeque<java.util.concurrent.Future<Transcript>> inFlight = new java.util.ArrayDeque<>();
        byte[] prevThumb = null;
        int still = 0;
        try {
            for (int i = 0; i < cap && !st.done; i++) {
                if (stop.stopped()) {
                    st.stopWith("stopped by the user");
                    break;
                }
                waitWhilePaused();
                if (extracted.length() >= MAX_EXTRACTED) {
                    st.stopWith(MAX_EXTRACTED + " characters are collected (the most kept)");
                    break;
                }
                Observation page = Observation.capture(a11y);
                if (MoneyGuard.isBlockedApp(ctx, page.packageName)) {
                    st.stopWith("a money app is in front");
                    break;
                }
                // The turn did nothing (the end of the content, or this way does not turn pages here):
                // no need to have the same screen read again.
                byte[] thumb = thumbnail(page.jpeg);
                if (prevThumb != null && thumb != null && sameScreen(prevThumb, thumb)) {
                    if (++still >= 2) {
                        st.stopWith("the page stopped changing (the end, or turning the page does nothing here)");
                        break;
                    }
                } else {
                    still = 0;
                    final Observation p = page;
                    inFlight.add(pool.submit(() -> transcribeWith(reader.get(), p, what)));
                }
                if (thumb != null) prevThumb = thumb;
                // Add what is ready, in order; wait for the oldest when all readers are busy.
                while (!inFlight.isEmpty() && !st.discard && (inFlight.size() >= READ_PARALLEL || inFlight.peek().isDone())) {
                    take(inFlight.poll(), st, stopAt, rec);
                }
                if (st.done) break;
                String turned = turnPage(a11y, page, turn);
                if (turned.contains("FAILED")) {
                    st.stopWith("turning the page failed: " + turned);
                    break;
                }
                RunState.stepAdded(); // keeps the bubble's progress moving
            }
            while (!inFlight.isEmpty() && !st.discard && !stop.stopped()) take(inFlight.poll(), st, stopAt, rec);
            if (st.failed != null) return st.failed;
        } finally {
            for (java.util.concurrent.Future<Transcript> f : inFlight) f.cancel(true);
            synchronized (readers) {
                for (ChatClient c : readers) c.cancel();
            }
            pool.shutdownNow();
        }
        saveProgress();
        return READ_TOOL + " ok: " + st.pages + " pages, " + st.chars + " characters added (collected " + extracted.length()
                + " in all; kept for the answer, do not copy them). Stopped because: " + st.why + "."
                + (st.lastText.isEmpty() ? "" : " The last page read ends with: \"" + ending(st.lastText) + "\"");
    }

    /** Progress of one read_pages call, updated on the loop's thread only. */
    private static final class ReadState {
        int pages, chars, unchanged;
        /** Stop turning pages; pages already being read are still added (the end was reached). */
        boolean done;
        /** Drop pages still being read too (they come after the stop text, or reading failed). */
        boolean discard;
        String why, lastText = "", failed;
        ReadState(int cap) { why = "read " + cap + " pages (the cap)"; }
        void stopWith(String reason) {
            done = true;
            why = reason;
        }
    }

    /** One page's transcription and what it cost. */
    private static final class Transcript {
        final String text; // null: nothing to read from
        final int in, out;
        Transcript(String text, int in, int out) { this.text = text; this.in = in; this.out = out; }
    }

    /** Adds one transcribed page (the oldest in flight) to the collected text. */
    private void take(java.util.concurrent.Future<Transcript> f, ReadState st, String stopAt, RunRecord.Step rec) throws Exception {
        Transcript t;
        try {
            t = f.get();
        } catch (java.util.concurrent.ExecutionException e) {
            Throwable c = e.getCause();
            throw c instanceof Exception ? (Exception) c : new IllegalStateException(c);
        }
        rec.promptTokens += t.in;
        rec.completionTokens += t.out;
        if (t.text == null) {
            st.failed = READ_TOOL + " FAILED: no screenshot to read (text-only model or a secure screen)";
            st.done = st.discard = true;
            return;
        }
        String text = t.text;
        boolean last = false;
        if (!stopAt.isEmpty()) {
            int at = text.indexOf(stopAt);
            if (at >= 0) {
                // The page where the next part begins: keep what comes before its heading.
                text = text.substring(0, at).trim();
                last = true;
            }
        }
        if (!text.isEmpty()) {
            int before = extracted.length();
            if (collect(text)) {
                st.pages++;
                st.chars += extracted.length() - before;
                st.unchanged = 0;
                st.lastText = text;
                AppLog.i(AppLog.AGENT, "read_pages: page " + st.pages + ", " + text.length() + " chars, " + extracted.length() + " collected");
            } else if (!last && ++st.unchanged >= 2) {
                st.stopWith("the page stopped changing (the end, or turning the page does nothing here)");
            }
        }
        if (last) {
            st.stopWith("reached \"" + clip(stopAt, 40) + "\"");
            st.discard = true; // pages read past it belong to the next part
        }
    }

    private String turnPage(AgentAccessibilityService a11y, Observation page, String how) throws Exception {
        JSONObject a = new JSONObject();
        String name;
        if ("tap_right".equals(how)) {
            name = "tap";
            a.put("x", 920).put("y", 500).put("target_description", "right edge of the page");
        } else if ("swipe_up".equals(how)) {
            // Scrolling content: half a screen without a fling, so nothing is skipped; what stays in view
            // is merged away by collect().
            float x = page.screenW / 2f;
            boolean ok = Gestures.scroll(a11y, x, page.screenH * 0.78f, x, page.screenH * 0.28f, 3000);
            Thread.sleep(400);
            return "scroll(up) " + (ok ? "ok" : "FAILED");
        } else {
            name = "swipe";
            a.put("direction", "left").put("distance", "medium");
        }
        return Actions.execute(a11y, page, new ChatClient.ToolCall(name, a));
    }

    /**
     * The reading text on the screen, by one model call without reasoning; "" when there is none,
     * null when there is nothing to read from (no screenshot and no listed text).
     */
    private String transcribe(Observation obs, String what, RunRecord.Step rec) throws Exception {
        boolean thinking = client.noThinking();
        try {
            Transcript t = transcribeWith(client.noThinking(true), obs, what);
            rec.promptTokens += t.in;
            rec.completionTokens += t.out;
            return t.text;
        } finally {
            client.noThinking(thinking);
        }
    }

    /**
     * transcribe with a given client (read_pages runs several at once, one client each); the
     * client should have thinking switched off, and is switched back on if the service rejects it.
     */
    private Transcript transcribeWith(ChatClient c, Observation obs, String what) throws Exception {
        StringBuilder listed = new StringBuilder();
        for (Observation.Element e : obs.elements) {
            String t = Sensitive.buttonText(e.label);
            if (t.length() > 1) listed.append(t).append('\n');
        }
        boolean image = run.screenshot && obs.jpeg != null;
        if (!image && listed.length() == 0) return new Transcript(null, 0, 0);
        String user = "Transcribe the reading text on this phone screen" + (what.isEmpty() ? "" : " (wanted: " + clip(what, 120) + ")")
                + ". If there is no reading text, output exactly: (none)"
                + (listed.length() == 0 ? "" : "\n\nText the screen reports through accessibility (may be partial or "
                + "include buttons):\n" + clip(listed.toString(), 6000));
        // Copying text needs no reasoning, and reasoning took most of the time and tokens (up to 3,000 per page).
        ChatClient.Result r;
        try {
            r = c.complete(run.model, EXTRACT_SYSTEM, user, image ? obs.jpeg : null, null, EXTRACT_MAX_TOKENS);
        } catch (ChatClient.HttpError e) {
            if (e.code != 400 || !c.noThinking()) throw e;
            AppLog.i(AppLog.AGENT, "transcribe: the service rejects the no-thinking switch, retrying without it");
            c.noThinking(false);
            r = c.complete(run.model, EXTRACT_SYSTEM, user, image ? obs.jpeg : null, null, EXTRACT_MAX_TOKENS);
        }
        String text = r.text == null ? "" : r.text.trim();
        return new Transcript(text.startsWith("(none)") ? "" : text, r.promptTokens, r.completionTokens);
    }

    /**
     * Adds a page to the collected text; false when nothing new is on it (the page did not move).
     * Works for any content, not one app: a line repeated at the top of every page (a running
     * header: a book or chapter title, an app's title bar, a chat name) is kept only the first
     * time, and lines that repeat the end of the previous page (scrolling keeps part of the last
     * screen in view) are left out.
     */
    private boolean collect(String text) {
        // Any page collected before, not only the last: scrolling back up must not add the top again.
        String sig = pageSignature(text);
        if (samePage(text, lastExtract) || (!sig.isEmpty() && !pageSignatures.add(sig))) return false;
        lastExtract = text;
        List<String> lines = new ArrayList<>();
        for (String l : text.split("\n")) if (!l.trim().isEmpty()) lines.add(l);
        // Running headers: short lines among a page's first two seen at the top of an earlier page.
        for (int i = 0, checked = 0; i < lines.size() && checked < 2; checked++) {
            String line = lines.get(i).trim(), key = squash(line);
            boolean shortLine = line.length() <= 40 && (key.length() >= 4 || CHAPTER_HEAD.matcher(line).find());
            if (shortLine && !topLines.add(key)) lines.remove(i);
            else i++;
        }
        if (lines.isEmpty()) return true; // only a repeated header: the page counts as read
        // Scrolling: drop the lines this page shares with the end of the last one.
        List<String> keys = new ArrayList<>();
        for (String l : lines) keys.add(squash(l));
        int skip = overlap(lastLines, keys);
        lastLines = keys;
        if (skip >= lines.size()) return false;
        String part = TextUtils.join("\n", lines.subList(skip, lines.size())).trim();
        extractParts++;
        if (extracted.length() > 0) extracted.append("\n\n");
        extracted.append(part);
        try {
            RunStore.saveExtracted(ctx, run.id, extracted.toString());
        } catch (Exception e) {
            AppLog.w(AppLog.AGENT, "collected text not saved: " + e.getMessage());
        }
        AppLog.i(AppLog.AGENT, "collected: " + part.length() + " chars" + (skip > 0 ? " (" + skip + " overlapping lines left out)" : "")
                + ", " + extracted.length() + " in " + extractParts + " parts");
        return true;
    }

    /** A page's opening, spaces and punctuation left out: two readings of one screen share it. */
    private static String pageSignature(String text) {
        String x = squash(text);
        return x.length() < 20 ? "" : x.substring(0, Math.min(60, x.length()));
    }

    /** A line without spaces and punctuation, for comparing two readings of it. */
    private static String squash(String line) {
        return line.replaceAll("[\\s\\p{Punct}，。！？、；：“”‘’（）《》【】…—·]+", "");
    }

    /**
     * How many of the page's first lines repeat the end of the previous page. Both edges can be
     * fuzzy (the item cut off at the bottom of one screen and at the top of the next is read
     * differently, or not at all), so this is the longest run of equal lines that starts among the
     * page's first few lines and ends among the previous page's last few; a run needs two lines, or
     * one long line, to count.
     */
    static int overlap(List<String> prev, List<String> cur) {
        final int edge = 4;
        int best = 0;
        for (int a = 0; a < Math.min(edge, cur.size()); a++) {
            for (int b = 0; b < prev.size(); b++) {
                if (prev.get(b).isEmpty() || !prev.get(b).equals(cur.get(a))) continue;
                int n = 0;
                while (a + n < cur.size() && b + n < prev.size() && prev.get(b + n).equals(cur.get(a + n))) n++;
                boolean reachesEnd = b + n >= prev.size() - edge + 1;
                // One short line counts only right at both edges (a list row cut in half by the scroll),
                // and only if it is mostly letters: "194 MB" on two screens is no proof of overlap.
                boolean cutRow = n == 1 && a <= 1 && b >= prev.size() - 2 && wordy(cur.get(a));
                if (reachesEnd && (n >= 2 || cur.get(a).length() >= 12 || cutRow) && a + n > best) best = a + n;
            }
        }
        return best;
    }

    /** At least four letters or characters and few digits: a name or phrase rather than a number. */
    private static boolean wordy(String squashed) {
        int letters = 0, digits = 0;
        for (int i = 0; i < squashed.length(); i++) {
            char c = squashed.charAt(i);
            if (Character.isDigit(c)) digits++;
            else if (Character.isLetter(c)) letters++;
        }
        return letters >= 4 && digits * 3 <= letters;
    }

    private static String ending(String text) {
        return (text.length() > 60 ? text.substring(text.length() - 60) : text).replace('\n', ' ');
    }

    /** Nothing to see: no screenshot and no element list (a service that only looks connected). */
    private static boolean blind(Observation obs) {
        return obs.jpeg == null && obs.elements.isEmpty();
    }

    /** Why the agent cannot work on the screen now, or null: a lock screen with a PIN or password. */
    private String cannotSee() {
        android.app.KeyguardManager km = ctx.getSystemService(android.app.KeyguardManager.class);
        if (km != null && km.isKeyguardLocked() && km.isDeviceSecure()) {
            AppLog.w(AppLog.AGENT, "the phone is locked; stopping");
            return ctx.getString(R.string.stopped_locked);
        }
        return null;
    }

    /** Share of elements two screens must have in common to count as the same screen. */
    static final float SAME_SCREEN = 0.8f;

    /** One step for the no-progress guard: the screen's element labels and what was done on it. */
    static final class RepeatState {
        final Set<String> screen;
        final String actions;
        /** The screenshot, small and grey; null without one. */
        final byte[] thumb;

        RepeatState(Set<String> screen, String actions, byte[] thumb) {
            this.screen = screen;
            this.actions = actions;
            this.thumb = thumb;
        }

        /**
         * The same actions on the same screen. Identical element lists can still be different
         * pages (a book reader draws its text), so then the screenshots decide; lists that only
         * mostly match (a keyboard came or went, a field filled in) count as the same screen.
         */
        boolean sameAs(RepeatState o) {
            if (!actions.equals(o.actions)) return false;
            if (screen.equals(o.screen)) return sameScreen(thumb, o.thumb);
            int common = 0;
            for (String s : screen) if (o.screen.contains(s)) common++;
            int all = screen.size() + o.screen.size() - common;
            return all == 0 || common >= SAME_SCREEN * all;
        }
    }

    /** "update_memory 212, tap 64": how much of the output each tool call's arguments took (characters). */
    private static String argSizes(List<ChatClient.ToolCall> calls) {
        StringBuilder sb = new StringBuilder();
        for (ChatClient.ToolCall c : calls) {
            if (sb.length() > 0) sb.append(", ");
            sb.append(c.name).append(' ').append(c.args.toString().length());
        }
        return sb.length() == 0 ? "no tools" : sb.toString();
    }

    // ------------------------------------------------------------------ tools

    static JSONArray tools(boolean finishOnly) {
        try {
            JSONObject idx = prop("integer", "Index of the element in the current Visible UI Elements list.");
            JSONObject x = prop("integer", "Normalized x (0-1000), used when the target is not listed.");
            JSONObject y = prop("integer", "Normalized y (0-1000), used when the target is not listed.");
            JSONObject desc = prop("string", "Short name of what you aim at. Only with x,y; leave it out when you give index.");
            JSONObject finish = tool("finish", "End the task. Turn-ending.",
                    new JSONObject()
                            .put("status", new JSONObject().put("type", "string")
                                    .put("enum", new JSONArray().put("completed").put("failed")))
                            .put("answer", prop("string", "Final answer or failure reason.")),
                    new String[]{"status", "answer"});
            if (finishOnly) return new JSONArray().put(finish);
            JSONObject readTool = tool(READ_TOOL, "Read many pages in one go, starting with the one on screen: each "
                            + "page's reading text is copied into the collected text, then the page is turned, until stop_at "
                            + "appears, the page stops changing, or the cap. No model turn per page.",
                    new JSONObject()
                            .put("turn", new JSONObject().put("type", "string")
                                    .put("enum", new JSONArray().put("swipe_left").put("swipe_up").put("tap_right"))
                                    .put("description", "How the next page comes: swipe_left (book readers, default), "
                                            + "swipe_up (articles, chats), tap_right (readers that turn on a tap)."))
                            .put("pages", prop("integer", "Most pages to read, 1-" + MAX_READ_PAGES + " (default 20)."))
                            .put("stop_at", prop("string", "Text that starts the part after the wanted one, e.g. \"第4章\"; "
                                    + "the page where it appears is kept up to it, then reading stops."))
                            .put("what", prop("string", "What you are collecting, e.g. \"chapters 1-3\".")),
                    new String[]{});
            JSONObject extractTool = tool(EXTRACT_TOOL, "Copy the reading text on the current screen (an article, "
                            + "messages, a book page) into the text collected for the user; it is read from the screenshot, "
                            + "so it works where the element list has no text. Call once per page, then turn the page.",
                    new JSONObject().put("what", prop("string", "What you are collecting, e.g. \"chapter 2 text\".")),
                    new String[]{});
            JSONObject list = new JSONObject().put("type", "array").put("items", new JSONObject().put("type", "string"));
            JSONObject memory = tool(MEMORY_TOOL, "Replace the task memory (kept for the whole task, shown at the top of "
                            + "every turn). Call it next to your action whenever progress, facts, dead ends or the plan change. "
                            + "Each list given replaces the old list; lists left out are kept.",
                    new JSONObject()
                            .put("completed", new JSONObject(list.toString()).put("description",
                                    "Parts of the objective the screen has confirmed done, e.g. \"message sent to Alex\"."))
                            .put("facts", new JSONObject(list.toString()).put("description",
                                    "Things found that later steps need: where a feature is, a working search term, values to report."))
                            .put("dead_ends", new JSONObject(list.toString()).put("description",
                                    "Paths that proved useless on the phone, e.g. \"Settings search for 关机: no results\". "
                                    + "Never the user's decisions: a declined confirmation goes to completed as not done."))
                            .put("next", prop("string", "The next part to do.")),
                    new String[0]);
            return new JSONArray()
                    .put(tool("tap", "Tap an element (by index) or a point (x,y on 0-1000 scale).",
                            new JSONObject().put("index", idx).put("x", x).put("y", y).put("target_description", desc)
                                    .put("commits", commits()).put("summary", summary()),
                            new String[0]))
                    .put(tool("long_press", "Press and hold an element or point, then lift. Use for hold-to-talk / hold-to-record buttons and long-press menus.",
                            new JSONObject().put("index", idx).put("x", x).put("y", y).put("target_description", desc)
                                    .put("duration_ms", prop("integer", "How long to hold, 500-10000 ms (default 1000)."))
                                    .put("commits", commits()).put("summary", summary()),
                            new String[0]))
                    .put(tool(ASK_TOOL, "Ask the user to choose when you cannot tell what they want. Call it alone in a turn.",
                            new JSONObject().put("question", prop("string", "Short question, in the objective's language."))
                                    .put("options", new JSONObject().put("type", "array")
                                            .put("items", new JSONObject().put("type", "string"))
                                            .put("description", "2-4 answers to pick from.")),
                            new String[]{"question", "options"}))
                    .put(tool("type_text", "Replace the text of an input field. If index is given, the field is tapped first to focus it; otherwise the focused field is used.",
                            new JSONObject().put("text", prop("string", "Text to enter.")).put("index", idx),
                            new String[]{"text"}))
                    .put(tool("swipe", "Swipe the finger in a direction ('up' moves content up to reveal what is below). Starts from the element at index, or from the screen center.",
                            new JSONObject()
                                    .put("direction", new JSONObject().put("type", "string")
                                            .put("enum", new JSONArray().put("up").put("down").put("left").put("right")))
                                    .put("distance", new JSONObject().put("type", "string")
                                            .put("enum", new JSONArray().put("short").put("medium").put("long"))
                                            .put("description", "short = 15%, medium = 30% (default), long = 60% of the screen."))
                                    .put("index", idx),
                            new String[]{"direction"}))
                    .put(tool("back", "Press the system Back button.", new JSONObject(), new String[0]))
                    .put(tool("home", "Go to the home screen.", new JSONObject(), new String[0]))
                    .put(tool("open_app", "Launch an app on its start screen, by package name (e.g. com.android.settings) or launcher label.",
                            new JSONObject().put("app", prop("string", "Package name or app label.")),
                            new String[]{"app"}))
                    .put(tool(Shortcuts.TOOL, "Do a common job in one call through Android's own shortcuts instead of tapping "
                            + "through an app: alarm (sets it), timer (starts it), web_search (opens the results page), "
                            + "new_contact / new_event (open a form filled in; then tap Save), settings (opens a settings page).",
                            new JSONObject()
                                    .put("kind", prop("string", "One of: " + Shortcuts.KINDS + "."))
                                    .put("hour", prop("integer", "alarm: hour, 0-23."))
                                    .put("minute", prop("integer", "alarm: minute, 0-59."))
                                    .put("seconds", prop("integer", "timer: length in seconds."))
                                    .put("label", prop("string", "alarm / timer: optional label."))
                                    .put("query", prop("string", "web_search: what to search for."))
                                    .put("name", prop("string", "new_contact: full name."))
                                    .put("phone", prop("string", "new_contact: phone number as the user said it."))
                                    .put("email", prop("string", "new_contact: optional email."))
                                    .put("title", prop("string", "new_event: title."))
                                    .put("begin", prop("string", "new_event: start, \"yyyy-MM-dd HH:mm\" local time."))
                                    .put("end", prop("string", "new_event: optional end, same format (default: one hour)."))
                                    .put("location", prop("string", "new_event: optional place."))
                                    .put("page", prop("string", "settings: one of " + Shortcuts.PAGES + ".")),
                            new String[]{"kind"}))
                    .put(tool("wait", "Wait for the UI to settle.",
                            new JSONObject().put("ms", prop("integer", "Milliseconds, 200-10000.")),
                            new String[]{"ms"}))
                    .put(memory)
                    .put(extractTool)
                    .put(readTool)
                    .put(finish);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static JSONObject commits() throws Exception {
        return prop("boolean", "True when this action reaches other people (sends, posts, calls, invites), spends "
                + "money, deletes or cannot be undone, changes security or privacy, or was not asked for. The user is "
                + "asked first. Leave it out for a reversible setting or the user's own item the objective asked for.");
    }

    private static JSONObject summary() throws Exception {
        return prop("string", "Only with commits=true: what will happen, in the objective's language.");
    }

    private static JSONObject prop(String type, String description) throws Exception {
        return new JSONObject().put("type", type).put("description", description);
    }

    private static JSONObject tool(String name, String description, JSONObject props, String[] required) throws Exception {
        JSONArray req = new JSONArray();
        for (String r : required) req.put(r);
        return new JSONObject().put("type", "function").put("function", new JSONObject()
                .put("name", name).put("description", description)
                .put("parameters", new JSONObject().put("type", "object").put("properties", props).put("required", req)));
    }

    private String clock(long now) {
        long sec = Math.max(0, (now - run.startedAt) / 1000);
        return String.format(Locale.US, "T+%02d:%02d", sec / 60, sec % 60);
    }

    static String clip(String s, int max) {
        if (s == null) return "";
        s = s.replace('\n', ' ');
        return s.length() > max ? s.substring(0, max) + "…" : s;
    }

    /** The launcher's package, looked up once per run ("" when unknown). */
    private String homePackage() {
        if (home == null) home = Actions.homePackage(ctx);
        return home;
    }
    private String home;

    /**
     * When the whole objective is opening one app ("打开番茄阅读", "open Settings") and the name
     * resolves to an installed app, opens it with open_app and finishes: no model call, a few
     * seconds instead of several model turns. Returns the answer, or null to run the model as usual
     * (the launch, if tried, stays recorded as step 1).
     */
    private String fastOpen() throws InterruptedException {
        String name = Actions.openOnlyTarget(run.task);
        if (name == null) return null;
        AgentAccessibilityService a11y = AgentAccessibilityService.get();
        if (a11y == null) return null;
        String[] app = Actions.resolveApp(ctx, name);
        if (app == null || MoneyGuard.isBlockedApp(ctx, app[1])) return null;
        long t0 = System.currentTimeMillis();
        RunState.phase(RunState.Phase.OBSERVING);
        Observation obs = Observation.capture(a11y);
        long tObs = System.currentTimeMillis();
        RunState.phase(RunState.Phase.ACTING);
        String outcome;
        try {
            outcome = Actions.execute(a11y, obs, new ChatClient.ToolCall("open_app", new JSONObject().put("app", app[1])));
        } catch (org.json.JSONException e) {
            return null;
        }
        RunRecord.Step rec = new RunRecord.Step();
        rec.index = run.steps.size() + 1;
        rec.offsetMs = t0 - run.startedAt;
        rec.app = obs.packageName;
        rec.obsMs = tObs - t0;
        rec.actMs = System.currentTimeMillis() - tObs;
        rec.reasoning = "Open-only objective: opened directly, without a model call.";
        rec.actions.add(outcome);
        boolean ok = outcome.contains(") ok") && app[1].equals(a11y.currentPackage());
        rec.failedAction = !ok;
        run.steps.add(rec);
        RunState.stepAdded();
        saveProgress();
        AppLog.i(AppLog.AGENT, String.format(Locale.US, "#%d open-only objective: open_app %s, %d ms, no model call",
                rec.index, ok ? "ok" : "not in front", rec.actMs));
        return ok ? ctx.getString(R.string.fast_open_done, app[0]) : null;
    }
}
