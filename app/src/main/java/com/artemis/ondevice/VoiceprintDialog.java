package com.artemis.ondevice;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.Handler;
import android.os.Looper;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.TextView;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.textfield.TextInputEditText;
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Adds one person's voiceprint. First a name and how to record:
 * <ul>
 *   <li>read: read three sentences on screen (adults);</li>
 *   <li>repeat: the phone says a short sentence, the person says it after it (children who cannot read);</li>
 *   <li>free: say anything for a few seconds, with ideas on screen (counting, a nursery rhyme).</li>
 * </ul>
 * The speaker model only listens to how the voice sounds, not to the words, so all three work.
 * The two ways for children take five recordings, since their voices vary more. Voice wake-up is
 * paused meanwhile (it holds the microphone) and resumed after. The audio stays in memory; only the
 * averaged embedding is saved ({@link Voiceprint}).
 */
final class VoiceprintDialog {

    private static final int MODE_READ = 0, MODE_REPEAT = 1, MODE_FREE = 2;
    private static final int SECONDS = 4;
    /** Below this RMS (of 32768) nothing was said. */
    private static final double MIN_LEVEL = 300;

    private final AppCompatActivity activity;
    private final Runnable done;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final List<float[]> embeddings = new ArrayList<>();
    private String name;
    private int mode;
    private String[] prompts;
    private TextView text;
    private MaterialButton record;
    private AlertDialog dialog;
    private SpeakerEmbeddingExtractor extractor;
    private TextToSpeech tts;
    private volatile boolean ttsReady;
    private volatile boolean closed;

    private VoiceprintDialog(AppCompatActivity activity, Runnable done) {
        this.activity = activity;
        this.done = done;
    }

    /** Shows the dialog; {@code done} runs on the main thread when it closes. Needs RECORD_AUDIO. */
    static void show(AppCompatActivity activity, Runnable done) {
        new VoiceprintDialog(activity, done).ask();
    }

    private int dp(int v) {
        return Math.round(v * activity.getResources().getDisplayMetrics().density);
    }

    /** Who this is and how they will record. */
    private void ask() {
        int pad = dp(20);
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, pad / 2, pad, 0);
        TextInputEditText nameField = new TextInputEditText(activity);
        nameField.setHint(R.string.voiceprint_name_hint);
        nameField.setSingleLine(true);
        int count = Voiceprint.list(activity).size();
        nameField.setText(count == 0 ? activity.getString(R.string.voiceprint_default_name)
                : activity.getString(R.string.voiceprint_person_n, count + 1));
        nameField.selectAll();
        box.addView(nameField);
        RadioGroup modes = new RadioGroup(activity);
        int[] labels = {R.string.voiceprint_mode_read, R.string.voiceprint_mode_repeat, R.string.voiceprint_mode_free};
        for (int i = 0; i < labels.length; i++) {
            RadioButton r = new RadioButton(activity);
            r.setId(i + 1);
            r.setText(labels[i]);
            modes.addView(r);
        }
        modes.check(1);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = pad / 2;
        box.addView(modes, lp);
        new MaterialAlertDialogBuilder(activity)
                .setTitle(R.string.voiceprint_title)
                .setView(box)
                .setPositiveButton(R.string.voiceprint_next, (d, w) -> {
                    String n = String.valueOf(nameField.getText()).trim();
                    name = n.isEmpty() ? activity.getString(R.string.voiceprint_person_n, count + 1) : FlashLoop.clip(n, 20);
                    mode = modes.getCheckedRadioButtonId() - 1;
                    open();
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private void open() {
        prompts = activity.getResources().getStringArray(mode == MODE_READ ? R.array.voiceprint_sentences
                : mode == MODE_REPEAT ? R.array.voiceprint_repeat : R.array.voiceprint_free);
        if (mode == MODE_REPEAT) {
            tts = new TextToSpeech(activity, status -> {
                if (status != TextToSpeech.SUCCESS || tts == null) return;
                // The sentences are in the app's language; say them in it.
                Locale shown = activity.getResources().getConfiguration().getLocales().get(0);
                int r = tts.setLanguage("zh".equals(shown.getLanguage()) ? Locale.CHINA : Locale.US);
                ttsReady = r != TextToSpeech.LANG_MISSING_DATA && r != TextToSpeech.LANG_NOT_SUPPORTED;
                if (!ttsReady) AppLog.w(AppLog.VOICE, "voiceprint: no system voice for the sentences; the child reads along instead");
            });
        }
        int pad = dp(20);
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, pad / 2, pad, 0);
        text = new TextView(activity);
        text.setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyLarge);
        box.addView(text);
        record = new MaterialButton(activity);
        record.setOnClickListener(v -> recordNext());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = pad / 2;
        box.addView(record, lp);
        dialog = new MaterialAlertDialogBuilder(activity)
                .setTitle(activity.getString(R.string.voiceprint_title_for, name))
                .setView(box)
                .setNegativeButton(R.string.cancel, null)
                .setOnDismissListener(d -> close())
                .show();
        VoiceService.stop(activity); // it holds the microphone
        prompt(null);
    }

    private void prompt(String problem) {
        int i = embeddings.size();
        int fmt = mode == MODE_READ ? R.string.voiceprint_read
                : mode == MODE_REPEAT ? R.string.voiceprint_repeat : R.string.voiceprint_free;
        text.setText((problem == null ? "" : problem + "\n\n") + activity.getString(fmt, i + 1, prompts.length, prompts[i]));
        record.setEnabled(true);
        record.setText(mode == MODE_REPEAT ? R.string.voiceprint_listen_record : R.string.voiceprint_record);
    }

    private void recordNext() {
        record.setEnabled(false);
        if (mode == MODE_REPEAT && ttsReady) {
            // Say the sentence first, then record the child saying it after.
            record.setText(R.string.voiceprint_listening);
            String id = "vp" + embeddings.size();
            tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                @Override public void onStart(String utteranceId) {}
                @Override public void onDone(String utteranceId) { main.postDelayed(VoiceprintDialog.this::startRecording, 300); }
                @Override public void onError(String utteranceId) { main.post(VoiceprintDialog.this::startRecording); }
            });
            tts.speak(prompts[embeddings.size()], TextToSpeech.QUEUE_FLUSH, null, id);
        } else {
            startRecording();
        }
    }

    private void startRecording() {
        if (closed) return;
        record.setText(activity.getString(R.string.voiceprint_recording, SECONDS));
        new Thread(this::recordAndEmbed, "artemis-voiceprint").start();
    }

    @SuppressLint("MissingPermission") // checked by the caller before showing the dialog
    private void recordAndEmbed() {
        String problem = null;
        try {
            if (activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                throw new IllegalStateException("no microphone permission");
            }
            if (extractor == null) extractor = Voiceprint.extractor(activity.getAssets());
            int rate = SpeechEngine.SAMPLE_RATE;
            short[] pcm = new short[rate * SECONDS];
            // The same path as a voice call (communication source, echo canceller, noise suppressor):
            // a voiceprint recorded through another path scored the same voice lower in calls.
            AudioRecord mic = new AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, rate,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, rate);
            android.media.audiofx.AcousticEchoCanceler aec = android.media.audiofx.AcousticEchoCanceler.isAvailable()
                    ? android.media.audiofx.AcousticEchoCanceler.create(mic.getAudioSessionId()) : null;
            android.media.audiofx.NoiseSuppressor ns = android.media.audiofx.NoiseSuppressor.isAvailable()
                    ? android.media.audiofx.NoiseSuppressor.create(mic.getAudioSessionId()) : null;
            if (aec != null) aec.setEnabled(true);
            if (ns != null) ns.setEnabled(true);
            try {
                mic.startRecording();
                for (int at = 0; at < pcm.length && !closed; ) {
                    int n = mic.read(pcm, at, Math.min(rate / 10, pcm.length - at));
                    if (n < 0) throw new IllegalStateException("microphone read error " + n);
                    at += n;
                }
            } finally {
                if (aec != null) aec.release();
                if (ns != null) ns.release();
                mic.release();
            }
            if (closed) return;
            double sum = 0;
            float[] f = new float[pcm.length];
            for (int i = 0; i < pcm.length; i++) {
                sum += (double) pcm[i] * pcm[i];
                f[i] = pcm[i] / 32768f;
            }
            if (Math.sqrt(sum / pcm.length) < MIN_LEVEL) {
                problem = activity.getString(R.string.voiceprint_too_quiet);
            } else {
                float[] e = Voiceprint.embed(extractor, f);
                if (e == null) problem = activity.getString(R.string.voiceprint_too_quiet);
                else embeddings.add(e);
            }
        } catch (Exception e) {
            AppLog.w(AppLog.VOICE, "voiceprint: " + e.getMessage());
            problem = activity.getString(R.string.voiceprint_failed, String.valueOf(e.getMessage()));
        }
        final String p = problem;
        main.post(() -> {
            if (closed) return;
            if (embeddings.size() < prompts.length) {
                prompt(p);
                return;
            }
            finish();
        });
    }

    private void finish() {
        try {
            // How alike the recordings are: low means a noisy room or different voices mixed in.
            float[] avg = Voiceprint.average(embeddings);
            float worst = 1f;
            for (float[] e : embeddings) worst = Math.min(worst, Voiceprint.cosine(avg, e));
            Voiceprint.add(activity, name, avg);
            AppLog.i(AppLog.VOICE, String.format(Locale.ROOT, "voiceprint: added a person from %d recordings (%s), "
                    + "least alike %.2f, %d enrolled", embeddings.size(),
                    mode == MODE_READ ? "read" : mode == MODE_REPEAT ? "repeat" : "free", worst,
                    Voiceprint.list(activity).size()));
            android.widget.Toast.makeText(activity, activity.getString(R.string.voiceprint_saved_for, name),
                    android.widget.Toast.LENGTH_LONG).show();
        } catch (Exception e) {
            android.widget.Toast.makeText(activity, e.getMessage(), android.widget.Toast.LENGTH_LONG).show();
        }
        dialog.dismiss();
    }

    private void close() {
        if (closed) return;
        closed = true;
        if (tts != null) {
            tts.stop();
            tts.shutdown();
            tts = null;
        }
        new Thread(() -> {
            // Let a recording in progress stop before releasing the model it may still use.
            try {
                Thread.sleep(500);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            if (extractor != null) extractor.release();
        }).start();
        VoiceService.startIfEnabled(activity);
        done.run();
    }
}
