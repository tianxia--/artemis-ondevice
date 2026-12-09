package com.artemis.ondevice;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** The voiceprint checked every 1.5 s: only the user's parts are kept. */
public class SentenceAudioTest {

    private static final int RATE = 1000; // samples per second, small for the test
    /** The user's audio is +1, someone else's -1; the score is the mean. */
    private static final SentenceAudio.Scorer MEAN = s -> {
        float t = 0;
        for (float v : s) t += v;
        return t / s.length;
    };

    /** u = 0.1 s of the user, o = 0.1 s of someone else. */
    private static SentenceAudio feed(SentenceAudio a, String pattern) {
        for (char c : pattern.toCharArray()) {
            float[] chunk = new float[RATE / 10];
            java.util.Arrays.fill(chunk, c == 'u' ? 1f : -1f);
            a.add(chunk);
        }
        return a;
    }

    private static int users(float[] x) {
        int n = 0;
        for (float v : x) if (v > 0) n++;
        return n;
    }

    private static final String U = "u".repeat(15), O = "o".repeat(15);

    @Test
    public void keepsOnlyTheUsersWindows() {
        SentenceAudio s = feed(new SentenceAudio(RATE, MEAN), U + O + O + U);
        assertTrue(s.latestIsUser());
        s.finish();
        assertEquals(0.5f, s.userShare(), 0.001f);
        float[] audio = s.userAudio();
        assertEquals(3000, users(audio));
        assertEquals(3000 + 200, audio.length); // a short silence where the other voice was cut out
    }

    @Test
    public void someoneElseOnlyIsNotTheUser() {
        SentenceAudio s = feed(new SentenceAudio(RATE, MEAN), O + O);
        assertFalse(s.latestIsUser());
        s.finish();
        assertFalse(s.anyUser());
    }

    @Test
    public void shortSpeechCountsAsTheUser() {
        SentenceAudio s = feed(new SentenceAudio(RATE, MEAN), "uuuuu");
        assertFalse(s.latestIsUser()); // too early to cut off a reply
        s.finish();
        assertTrue(s.anyUser());
        assertEquals(500, s.userAudio().length);
    }

    @Test
    public void aShortTailGoesWithTheWindowBefore() {
        SentenceAudio s = feed(new SentenceAudio(RATE, MEAN), U + "ooooo");
        s.finish();
        assertEquals(1f, s.userShare(), 0.001f);
        assertEquals(2000, s.userAudio().length);
    }

    @Test
    public void withoutAVoiceprintEveryoneIsHeard() {
        SentenceAudio s = feed(new SentenceAudio(RATE, null), O + O);
        assertTrue(s.latestIsUser());
        s.finish();
        assertTrue(s.anyUser());
        assertEquals(3000, s.userAudio().length);
    }
}
