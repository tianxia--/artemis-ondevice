package com.artemis.ondevice;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.ArrayAdapter;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.chip.Chip;
import com.google.android.material.chip.ChipGroup;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.progressindicator.CircularProgressIndicatorSpec;
import com.google.android.material.progressindicator.IndeterminateDrawable;
import com.google.android.material.textfield.MaterialAutoCompleteTextView;
import com.google.android.material.textfield.TextInputEditText;
import com.google.android.material.textfield.TextInputLayout;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Add or edit a model service: preset,
 * id, name, base URL, API type, API key (Keystore-encrypted, never shown again) and models.
 */
public class ProviderEditActivity extends AppCompatActivity {

    static final String EXTRA_PROVIDER_ID = "provider_id";

    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private ProviderStore.Provider existing;
    private final List<ProviderStore.ModelSpec> models = new ArrayList<>();

    private TextInputEditText id, name, url, realtimeUrl, key, modelInput, priceIn, priceOut, currency;
    private MaterialAutoCompleteTextView api;
    private ChipGroup modelChips;
    private TextView testResult;
    private MaterialButton fetchButton, testButton;
    /** A fetch or test request is in flight; both buttons stay disabled until it ends. */
    private boolean busy;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        setContentView(R.layout.activity_provider_edit);
        String editId = getIntent().getStringExtra(EXTRA_PROVIDER_ID);
        existing = editId == null ? null : ProviderStore.get(this, editId);

        MaterialToolbar toolbar = findViewById(R.id.toolbar);
        toolbar.setTitle(existing == null ? R.string.provider_add_title : R.string.provider_edit_title);
        toolbar.setNavigationOnClickListener(v -> finish());

        id = findViewById(R.id.provider_id);
        name = findViewById(R.id.provider_name);
        url = findViewById(R.id.base_url);
        realtimeUrl = findViewById(R.id.realtime_url);
        key = findViewById(R.id.api_key);
        api = findViewById(R.id.api_type);
        modelChips = findViewById(R.id.model_chips);
        modelInput = findViewById(R.id.model_input);
        priceIn = findViewById(R.id.price_in);
        priceOut = findViewById(R.id.price_out);
        currency = findViewById(R.id.price_currency);
        currency.setText("$");
        testResult = findViewById(R.id.test_result);
        fetchButton = findViewById(R.id.fetch_models);
        testButton = findViewById(R.id.test);
        api.setSimpleItems(ProviderStore.API_TYPES);
        api.setText(ProviderStore.API_OPENAI, false);

        setupPresets();
        if (existing != null) {
            findViewById(R.id.preset_layout).setVisibility(View.GONE);
            id.setText(existing.id);
            id.setEnabled(false);
            name.setText(existing.name);
            url.setText(existing.baseUrl);
            realtimeUrl.setText(existing.realtimeUrl);
            api.setText(existing.api, false);
            models.addAll(existing.models);
            if (existing.priceIn > 0) priceIn.setText(plain(existing.priceIn));
            if (existing.priceOut > 0) priceOut.setText(plain(existing.priceOut));
            currency.setText(existing.currency);
            if (ProviderStore.hasApiKey(this, existing.id)) {
                ((TextInputLayout) findViewById(R.id.key_layout)).setHint(R.string.api_key_keep);
            }
            View delete = findViewById(R.id.delete);
            delete.setVisibility(View.VISIBLE);
            delete.setOnClickListener(v -> confirmDelete());
        }
        renderModels();
        // A realtime address that was derived from the base URL follows it when the base URL changes.
        url.addTextChangedListener(new android.text.TextWatcher() {
            private String before = "";
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {
                before = String.valueOf(s);
            }
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(android.text.Editable s) {
                String current = String.valueOf(realtimeUrl.getText()).trim();
                String old = ProviderStore.realtimeUrlFor(before);
                boolean derived = !old.isEmpty() && old.equals(current);
                // Deleting the old URL letter by letter passes through "https:/" (no host) and empties
                // the field: refill it while a realtime model needs it, so typing the new URL fills it.
                boolean needed = current.isEmpty() && hasRealtimeModel();
                if (derived || needed) {
                    String next = ProviderStore.realtimeUrlFor(String.valueOf(s));
                    if (derived || !next.isEmpty()) realtimeUrl.setText(next);
                }
            }
        });

        // Some keyboards (Gboard) hide clipboard paste in password fields; read the clipboard directly.
        findViewById(R.id.paste_key).setOnClickListener(v -> {
            ClipData clip = getSystemService(ClipboardManager.class).getPrimaryClip();
            CharSequence text = clip != null && clip.getItemCount() > 0 ? clip.getItemAt(0).coerceToText(this) : null;
            if (text == null || text.toString().trim().isEmpty()) {
                Toast.makeText(this, R.string.clipboard_empty, Toast.LENGTH_SHORT).show();
                return;
            }
            key.setText(text.toString().trim());
            key.setSelection(key.length());
        });
        modelInput.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId != EditorInfo.IME_ACTION_DONE) return false;
            addModel(String.valueOf(modelInput.getText()));
            modelInput.setText("");
            return true;
        });
        fetchButton.setOnClickListener(v -> fetchModels());
        testButton.setOnClickListener(v -> test());
        findViewById(R.id.save).setOnClickListener(v -> save());
    }

    @Override
    protected void onDestroy() {
        io.shutdown();
        super.onDestroy();
    }

    private void setupPresets() {
        final Map<String, ProviderStore.Provider> presets = new LinkedHashMap<>();
        presets.put(getString(R.string.preset_custom), null);
        presets.putAll(ProviderStore.presets());
        MaterialAutoCompleteTextView preset = findViewById(R.id.preset);
        preset.setSimpleItems(presets.keySet().toArray(new String[0]));
        preset.setText(getString(R.string.preset_custom), false);
        preset.setOnItemClickListener((parent, view, position, rowId) -> {
            ProviderStore.Provider p = presets.get(String.valueOf(parent.getItemAtPosition(position)));
            if (p == null) return;
            id.setText(p.id);
            name.setText(p.name);
            url.setText(p.baseUrl);
            realtimeUrl.setText(p.realtimeUrl);
            api.setText(p.api, false);
            models.clear();
            models.addAll(p.models);
            renderModels();
        });
    }

    // ------------------------------------------------------------------ models

    private void addModel(String raw) {
        if (putModel(raw)) renderModels();
    }

    /** Adds the model without redrawing; true if it was new. */
    private boolean putModel(String raw) {
        String m = raw.trim();
        if (m.isEmpty()) return false;
        for (ProviderStore.ModelSpec s : models) if (s.id.equals(m)) return false;
        ProviderStore.ModelSpec spec = new ProviderStore.ModelSpec(m);
        spec.kind = ProviderStore.ModelSpec.guessKind(m);
        models.add(spec);
        return true;
    }

    /** Which models the bundled price table knows; a price typed above overrides it. */
    private void renderPriceMatches() {
        List<String> found = new ArrayList<>(), missing = new ArrayList<>();
        for (ProviderStore.ModelSpec m : models) {
            double[] p = Pricing.lookup(this, m.id);
            if (p == null) missing.add(m.id);
            else found.add(m.id + " $" + Pricing.money("", p[0]).replaceAll("0+$", "").replaceAll("\\.$", "")
                    + " / $" + Pricing.money("", p[1]).replaceAll("0+$", "").replaceAll("\\.$", "")
                    + " · " + Pricing.tableSource(this, m.id));
        }
        StringBuilder sb = new StringBuilder();
        if (!found.isEmpty()) sb.append(getString(R.string.price_table_found, Pricing.tableDate(this), String.join("; ", found)));
        if (!missing.isEmpty()) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(getString(R.string.price_table_missing, String.join(", ", missing)));
        }
        ((TextView) findViewById(R.id.price_matches)).setText(sb.toString());
    }

    private void renderModels() {
        renderPriceMatches();
        fillRealtimeUrl();
        modelChips.removeAllViews();
        for (final ProviderStore.ModelSpec m : models) {
            Chip c = new Chip(this);
            c.setText(m.realtime() ? getString(R.string.model_kind_realtime_chip, m.id)
                    : m.screenshot ? m.id : getString(R.string.model_text_only_chip, m.id));
            c.setCloseIconVisible(true);
            // Tap: a task model with screenshots, a text-only task model, or a realtime voice model.
            c.setOnClickListener(v -> new MaterialAlertDialogBuilder(this)
                    .setTitle(m.id)
                    .setSingleChoiceItems(new CharSequence[]{getString(R.string.model_kind_chat),
                                    getString(R.string.model_kind_text_only), getString(R.string.model_kind_realtime)},
                            m.realtime() ? 2 : m.screenshot ? 0 : 1, (d, which) -> {
                        m.kind = which == 2 ? ProviderStore.ModelSpec.KIND_REALTIME : ProviderStore.ModelSpec.KIND_CHAT;
                        if (which != 2) m.screenshot = which == 0;
                        d.dismiss();
                        renderModels();
                    })
                    .show());
            c.setOnCloseIconClickListener(v -> {
                models.remove(m);
                renderModels();
            });
            modelChips.addView(c);
        }
    }

    /**
     * With a realtime voice model and no realtime address yet, use the base URL's host: the key is
     * issued for one host, and a different one is refused with 401.
     */
    private boolean hasRealtimeModel() {
        for (ProviderStore.ModelSpec m : models) if (m.realtime()) return true;
        return false;
    }

    private void fillRealtimeUrl() {
        if (!hasRealtimeModel() || !String.valueOf(realtimeUrl.getText()).trim().isEmpty()) return;
        String derived = ProviderStore.realtimeUrlFor(String.valueOf(url.getText()));
        if (!derived.isEmpty()) realtimeUrl.setText(derived);
    }

    // ------------------------------------------------------------------ form

    /** The provider described by the form; throws IllegalArgumentException with a user-facing message. */
    private ProviderStore.Provider fromForm() {
        ProviderStore.Provider p = new ProviderStore.Provider();
        p.id = ProviderStore.normalizeId(String.valueOf(id.getText()));
        p.name = String.valueOf(name.getText()).trim();
        p.baseUrl = ProviderStore.normalizeBaseUrl(String.valueOf(url.getText()));
        p.realtimeUrl = ProviderStore.normalizeRealtimeUrl(String.valueOf(realtimeUrl.getText()));
        p.api = String.valueOf(api.getText());
        p.models = new ArrayList<>(models);
        p.priceIn = number(priceIn);
        p.priceOut = number(priceOut);
        String cur = String.valueOf(currency.getText()).trim();
        p.currency = cur.isEmpty() ? "$" : FlashLoop.clip(cur, 4);
        return p;
    }

    private static double number(TextInputEditText f) {
        try {
            return Math.max(0, Double.parseDouble(String.valueOf(f.getText()).trim()));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static String plain(double v) {
        return java.math.BigDecimal.valueOf(v).stripTrailingZeros().toPlainString();
    }

    /** Typed key, else the stored one for an existing provider. */
    private String keyFor(ProviderStore.Provider p) throws Exception {
        String typed = String.valueOf(key.getText()).trim();
        if (!typed.isEmpty()) return typed;
        return existing != null ? ProviderStore.apiKey(this, existing.id) : null;
    }

    private void save() {
        try {
            ProviderStore.Provider p = fromForm();
            if (p.models.isEmpty()) {
                Toast.makeText(this, R.string.need_model, Toast.LENGTH_SHORT).show();
                return;
            }
            if (!p.models(true).isEmpty() && p.realtimeUrl.isEmpty()) {
                Toast.makeText(this, R.string.need_realtime_url, Toast.LENGTH_LONG).show();
                return;
            }
            ProviderStore.upsert(this, p, String.valueOf(key.getText()));
            // A task or voice model of this service that was removed or changed kind is unset.
            final List<ProviderStore.ModelSpec> chat = p.models(false);
            ProviderStore.Active a = ProviderStore.getActive(this);
            if (a != null && a.provider.equals(p.id) && !chat.contains(p.model(a.model))) {
                ProviderStore.setActive(this, null, null);
                a = null;
            }
            final List<ProviderStore.ModelSpec> voice = p.models(true);
            ProviderStore.Active v = ProviderStore.getVoice(this);
            if (v != null && v.provider.equals(p.id) && !voice.contains(p.model(v.model))) {
                ProviderStore.setVoice(this, null, null);
                v = null;
            }
            // Then ask for whichever is still missing, rather than quietly taking the first model.
            final boolean askTask = a == null && !chat.isEmpty();
            final boolean askVoice = v == null && !voice.isEmpty();
            final String pid = p.id;
            Runnable voiceStep = () -> {
                if (askVoice) chooseModel(pid, voice, true, this::finish);
                else finish();
            };
            if (askTask) chooseModel(pid, chat, false, voiceStep);
            else voiceStep.run();
        } catch (Exception e) {
            Toast.makeText(this, e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    /** One candidate is taken (and said); several are offered, with "Later" leaving it unset. */
    private void chooseModel(String providerId, List<ProviderStore.ModelSpec> candidates, boolean voice, Runnable then) {
        if (candidates.size() == 1) {
            setModel(providerId, candidates.get(0).id, voice);
            then.run();
            return;
        }
        CharSequence[] labels = new CharSequence[candidates.size()];
        for (int i = 0; i < labels.length; i++) labels[i] = candidates.get(i).id;
        new MaterialAlertDialogBuilder(this)
                .setTitle(voice ? R.string.choose_voice_model_title : R.string.choose_task_model_title)
                .setItems(labels, (d, which) -> {
                    setModel(providerId, candidates.get(which).id, voice);
                    then.run();
                })
                .setNegativeButton(R.string.choose_later, (d, w) -> then.run())
                .setCancelable(false)
                .show();
    }

    private void setModel(String providerId, String model, boolean voice) {
        try {
            if (voice) {
                ProviderStore.setVoice(this, providerId, model);
                SentenceModel.downloadIfUnmetered(this); // calls need it; mobile data waits for Settings
            } else {
                ProviderStore.setActive(this, providerId, model);
            }
            Toast.makeText(this, getString(voice ? R.string.voice_model_set : R.string.task_model_set, model),
                    Toast.LENGTH_SHORT).show();
        } catch (Exception e) {
            Toast.makeText(this, e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void confirmDelete() {
        new MaterialAlertDialogBuilder(this)
                .setMessage(getString(R.string.confirm_delete_provider, existing.id))
                .setPositiveButton(R.string.delete, (d, w) -> {
                    try {
                        ProviderStore.remove(this, existing.id);
                    } catch (Exception e) {
                        Toast.makeText(this, e.getMessage(), Toast.LENGTH_LONG).show();
                    }
                    finish();
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    /** Disables both network buttons and swaps the clicked one's icon for a spinner; null re-enables them. */
    private void setBusy(MaterialButton active) {
        busy = active != null;
        fetchButton.setEnabled(!busy);
        testButton.setEnabled(!busy);
        fetchButton.setIcon(getDrawable(R.drawable.ic_refresh));
        testButton.setIcon(null);
        if (active == null) return;
        CircularProgressIndicatorSpec spec = new CircularProgressIndicatorSpec(this, null, 0,
                com.google.android.material.R.style.Widget_Material3_CircularProgressIndicator_ExtraSmall);
        Drawable spinner = IndeterminateDrawable.createCircularDrawable(this, spec);
        active.setIcon(spinner);
    }

    private void fetchModels() {
        if (busy) return;
        final ProviderStore.Provider p;
        try {
            p = fromForm();
        } catch (IllegalArgumentException e) {
            Toast.makeText(this, e.getMessage(), Toast.LENGTH_LONG).show();
            return;
        }
        setBusy(fetchButton);
        fetchButton.setText(R.string.fetching);
        io.execute(() -> {
            String msg;
            List<String> ids = null;
            try {
                ids = new ChatClient(p, keyFor(p)).fetchModels();
                msg = getString(R.string.fetched_models, ids.size());
            } catch (Exception e) {
                // Some services (subscription plans among them) have no model list: say how to go on.
                msg = getString(R.string.fetch_models_failed, e.getMessage());
            }
            final List<String> got = ids;
            final String out = msg;
            main.post(() -> {
                if (isDestroyed()) return;
                setBusy(null);
                fetchButton.setText(R.string.fetch_models);
                if (got != null) pickModels(got);
                else Toast.makeText(this, out, Toast.LENGTH_LONG).show();
            });
        });
    }

    /**
     * The service's models, minus those already listed and those that can neither run tasks nor
     * hold a call; nothing is ticked, so only what the user picks is added.
     */
    private void pickModels(List<String> fetched) {
        final List<String> ids = new ArrayList<>();
        int hidden = 0;
        for (String raw : fetched) {
            String m = raw.trim();
            if (m.isEmpty() || ids.contains(m)) continue;
            boolean listed = false;
            for (ProviderStore.ModelSpec s : models) listed |= s.id.equals(m);
            if (listed) continue;
            if (!ProviderStore.ModelSpec.usable(m)) {
                hidden++;
                continue;
            }
            ids.add(m);
        }
        if (ids.isEmpty()) {
            Toast.makeText(this, R.string.pick_models_none_new, Toast.LENGTH_LONG).show();
            return;
        }
        final Set<String> picked = new LinkedHashSet<>();
        final List<String> shown = new ArrayList<>(ids);
        final ArrayAdapter<String> adapter = new ArrayAdapter<>(this,
                android.R.layout.simple_list_item_multiple_choice, new ArrayList<String>());
        final ListView list = new ListView(this);
        list.setChoiceMode(ListView.CHOICE_MODE_MULTIPLE);
        list.setAdapter(adapter);
        final Runnable refill = () -> {
            adapter.clear();
            for (String m : shown) {
                adapter.add(ProviderStore.ModelSpec.KIND_REALTIME.equals(ProviderStore.ModelSpec.guessKind(m))
                        ? getString(R.string.model_kind_realtime_chip, m) : m);
            }
            for (int i = 0; i < shown.size(); i++) list.setItemChecked(i, picked.contains(shown.get(i)));
        };
        list.setOnItemClickListener((parent, view, position, rowId) -> {
            String m = shown.get(position);
            if (list.isItemChecked(position)) picked.add(m);
            else picked.remove(m);
        });

        int pad = (int) (20 * getResources().getDisplayMetrics().density);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad, pad / 2, pad, 0);
        TextInputEditText filter = new TextInputEditText(this);
        filter.setHint(R.string.pick_models_filter);
        filter.setSingleLine(true);
        filter.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(android.text.Editable s) {
                String q = s.toString().trim().toLowerCase(java.util.Locale.ROOT);
                shown.clear();
                for (String m : ids) if (q.isEmpty() || m.toLowerCase(java.util.Locale.ROOT).contains(q)) shown.add(m);
                refill.run();
            }
        });
        box.addView(filter);
        if (hidden > 0) {
            TextView note = new TextView(this);
            note.setText(getString(R.string.pick_models_hidden, hidden));
            note.setTextColor(getColor(R.color.text_secondary));
            note.setPadding(0, pad / 4, 0, pad / 4);
            box.addView(note);
        }
        box.addView(list, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT,
                (int) (360 * getResources().getDisplayMetrics().density)));
        refill.run();

        new MaterialAlertDialogBuilder(this)
                .setTitle(getString(R.string.pick_models_title) + " (" + ids.size() + ")")
                .setView(box)
                .setPositiveButton(R.string.pick_models_add, (d, w) -> {
                    boolean added = false;
                    for (String m : ids) if (picked.contains(m)) added |= putModel(m);
                    if (added) renderModels();
                })
                .setNegativeButton(R.string.cancel, null)
                .show();
    }

    private void test() {
        if (busy) return;
        final ProviderStore.Provider p;
        try {
            p = fromForm();
        } catch (IllegalArgumentException e) {
            Toast.makeText(this, e.getMessage(), Toast.LENGTH_LONG).show();
            return;
        }
        if (p.models.isEmpty()) {
            Toast.makeText(this, R.string.need_model, Toast.LENGTH_SHORT).show();
            return;
        }
        // A task model if there is one; otherwise check the realtime voice connection.
        List<ProviderStore.ModelSpec> chat = p.models(false);
        final boolean realtime = chat.isEmpty();
        final String model = realtime ? p.models.get(0).id : chat.get(0).id;
        if (realtime && p.realtimeUrl.isEmpty()) {
            Toast.makeText(this, R.string.need_realtime_url, Toast.LENGTH_LONG).show();
            return;
        }
        testResult.setVisibility(View.VISIBLE);
        testResult.setTextColor(getColor(R.color.text_secondary));
        testResult.setText(R.string.testing);
        setBusy(testButton);
        io.execute(() -> {
            String msg;
            boolean ok;
            try {
                if (realtime) {
                    msg = getString(R.string.test_realtime_ok, model, (int) VoiceCall.probe(p, model, keyFor(p)));
                } else {
                    ChatClient.Result r = new ChatClient(p, keyFor(p)).countAs(this, UsageStore.TEST).complete(model,
                            "You are a connectivity probe.", "Reply with the single word: pong", null, null, 64);
                    msg = getString(R.string.test_ok, model, (int) r.latencyMs);
                }
                ok = true;
            } catch (Exception e) {
                msg = getString(R.string.test_failed, e.getMessage());
                ok = false;
            }
            final String out = msg;
            final boolean success = ok;
            main.post(() -> {
                if (isDestroyed()) return;
                setBusy(null);
                testResult.setText(out);
                testResult.setTextColor(getColor(success ? R.color.success : R.color.danger));
            });
        });
    }
}
