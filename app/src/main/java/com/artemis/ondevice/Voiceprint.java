package com.artemis.ondevice;

import android.content.Context;
import android.content.res.AssetManager;

import com.k2fsa.sherpa.onnx.OnlineStream;
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor;
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * Voiceprints of the people who may talk to the phone (the user, family): one speaker embedding
 * each (3D-Speaker CAM++, assets/voice/spk/) averaged over a few recordings, kept only in the
 * app's private files and never sent anywhere. Voice calls compare each sentence with all of them
 * and ignore everyone else. The model does not care what is said, so a child who cannot read can
 * repeat after the phone or just talk.
 */
final class Voiceprint {

    static final String MODEL = "voice/spk/model.onnx";
    private static final String FILE = "voiceprint.json";
    /**
     * Below this a sentence counts as someone else's (CAM++, cosine of embeddings). 0.45 rejected
     * the user's own 2-3 s sentences on a phone (0.40); other speakers mostly score below 0.25.
     */
    static final float THRESHOLD = 0.30f;
    /** Shorter speech gives an unreliable score: it is not checked. */
    static final float MIN_SECONDS = 1.0f;

    private Voiceprint() {}

    static boolean available(AssetManager am) {
        try {
            am.open(MODEL).close();
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    static SpeakerEmbeddingExtractor extractor(AssetManager am) {
        // The config's model path is final in the Kotlin class: build it with the path.
        return new SpeakerEmbeddingExtractor(am, new SpeakerEmbeddingExtractorConfig(MODEL, 2, false, "cpu"));
    }

    /** The embedding of 16 kHz speech, unit length; null when there is too little audio. */
    static float[] embed(SpeakerEmbeddingExtractor extractor, float[] samples) {
        OnlineStream s = extractor.createStream();
        try {
            s.acceptWaveform(samples, SpeechEngine.SAMPLE_RATE);
            s.inputFinished();
            if (!extractor.isReady(s)) return null;
            return normalize(extractor.compute(s));
        } finally {
            s.release();
        }
    }

    static float cosine(float[] a, float[] b) {
        double dot = 0;
        for (int i = 0; i < Math.min(a.length, b.length); i++) dot += a[i] * b[i];
        return (float) dot; // both are unit length
    }

    /** The average of the recorded embeddings, unit length. */
    static float[] average(java.util.List<float[]> embeddings) {
        float[] sum = new float[embeddings.get(0).length];
        for (float[] e : embeddings) for (int i = 0; i < sum.length; i++) sum[i] += e[i];
        return normalize(sum);
    }

    private static float[] normalize(float[] v) {
        double n = 0;
        for (float x : v) n += x * x;
        n = Math.sqrt(n);
        if (n == 0) return v;
        float[] out = new float[v.length];
        for (int i = 0; i < v.length; i++) out[i] = (float) (v[i] / n);
        return out;
    }

    // ------------------------------------------------------------------ storage

    /** One enrolled person: a name the user gave and their averaged embedding. */
    static final class Person {
        final String id;
        final String name;
        final float[] embedding;
        Person(String id, String name, float[] embedding) {
            this.id = id;
            this.name = name;
            this.embedding = embedding;
        }
    }

    static boolean enrolled(Context ctx) {
        return !list(ctx).isEmpty();
    }

    /**
     * Everyone enrolled, in the order added. The file is {"people":[{id,name,embedding}]}; an older
     * single {"embedding":[...]} reads as one person, saved under a default name on the next change.
     */
    static synchronized java.util.List<Person> list(Context ctx) {
        java.util.List<Person> out = new java.util.ArrayList<>();
        File f = new File(ctx.getFilesDir(), FILE);
        if (!f.exists()) return out;
        try {
            JSONObject o = new JSONObject(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
            JSONArray people = o.optJSONArray("people");
            if (people == null && o.has("embedding")) {
                out.add(new Person("p1", ctx.getString(R.string.voiceprint_default_name), floats(o.getJSONArray("embedding"))));
                return out;
            }
            for (int i = 0; people != null && i < people.length(); i++) {
                JSONObject p = people.getJSONObject(i);
                out.add(new Person(p.optString("id", "p" + (i + 1)), p.optString("name"), floats(p.getJSONArray("embedding"))));
            }
        } catch (Exception e) {
            AppLog.w(AppLog.VOICE, "voiceprint file unreadable: " + e.getMessage());
        }
        return out;
    }

    /** The embeddings to compare a sentence with; empty when nobody is enrolled. */
    static java.util.List<float[]> embeddings(Context ctx) {
        java.util.List<float[]> out = new java.util.ArrayList<>();
        for (Person p : list(ctx)) out.add(p.embedding);
        return out;
    }

    static synchronized void add(Context ctx, String name, float[] embedding) throws Exception {
        java.util.List<Person> people = list(ctx);
        int n = 1;
        for (Person p : people) {
            try {
                n = Math.max(n, Integer.parseInt(p.id.substring(1)) + 1);
            } catch (RuntimeException ignored) {
                // not ours
            }
        }
        people.add(new Person("p" + n, name, embedding));
        write(ctx, people);
    }

    static synchronized void remove(Context ctx, String id) throws Exception {
        java.util.List<Person> people = list(ctx);
        java.util.Iterator<Person> it = people.iterator();
        while (it.hasNext()) if (it.next().id.equals(id)) it.remove();
        if (people.isEmpty()) new File(ctx.getFilesDir(), FILE).delete();
        else write(ctx, people);
    }

    private static void write(Context ctx, java.util.List<Person> people) throws Exception {
        JSONArray arr = new JSONArray();
        for (Person p : people) {
            JSONArray a = new JSONArray();
            for (float x : p.embedding) a.put((double) x);
            arr.put(new JSONObject().put("id", p.id).put("name", p.name).put("embedding", a));
        }
        File tmp = new File(ctx.getFilesDir(), FILE + ".tmp");
        try (FileOutputStream o = new FileOutputStream(tmp)) {
            o.write(new JSONObject().put("people", arr).put("model", "campplus-zh-cn")
                    .toString().getBytes(StandardCharsets.UTF_8));
        }
        if (!tmp.renameTo(new File(ctx.getFilesDir(), FILE))) throw new IOException("Cannot save the voiceprint");
    }

    private static float[] floats(JSONArray a) throws org.json.JSONException {
        float[] v = new float[a.length()];
        for (int i = 0; i < v.length; i++) v[i] = (float) a.getDouble(i);
        return v;
    }
}
