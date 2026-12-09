package com.artemis.ondevice;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import org.json.JSONObject;
import org.junit.Test;

/** Which taps ask the user first. */
public class SensitiveTest {

    private static Observation screen(String pkg, Observation.Element... elements) {
        Observation o = new Observation();
        o.packageName = pkg;
        for (Observation.Element e : elements) o.elements.add(e);
        return o;
    }

    private static Observation.Element el(String label, boolean keyboard) {
        return new Observation.Element(0, 0, 100, 100, label, keyboard);
    }

    private static ChatClient.ToolCall tap(int index) throws Exception {
        return new ChatClient.ToolCall("tap", new JSONObject().put("index", index));
    }

    @Test
    public void aSendButtonAsks() throws Exception {
        assertNotNull(Sensitive.check(screen("com.chat", el("Text: 'Send' | clickable", false)), tap(0), ""));
    }

    @Test
    public void theKeyboardsDeleteKeyDoesNotAsk() throws Exception {
        assertNull(Sensitive.check(screen("com.chat", el("Desc: 'Delete' | clickable", true)), tap(0), ""));
    }

    @Test
    public void anAppIconOnTheHomeScreenDoesNotAsk() throws Exception {
        ChatClient.ToolCall t = new ChatClient.ToolCall("tap", new JSONObject().put("index", 0).put("commits", true));
        assertNull(Sensitive.check(screen("launcher", el("Text: 'Novel' | clickable", false)), t, "launcher"));
    }

    @Test
    public void anOrdinarySettingsSwitchDoesNotAsk() throws Exception {
        assertNull(Sensitive.check(screen("com.android.settings",
                el("Text: 'Dark theme' | clickable,unchecked", false)), tap(0), ""));
    }

    @Test
    public void aSecuritySwitchAsks() throws Exception {
        assertNotNull(Sensitive.check(screen("com.android.settings",
                el("Text: 'Use location' | clickable,checked", false)), tap(0), ""));
    }

    @Test
    public void theModelsFlagAsks() throws Exception {
        ChatClient.ToolCall t = new ChatClient.ToolCall("tap", new JSONObject().put("index", 0)
                .put("commits", true).put("summary", "Post the photo"));
        assertNotNull(Sensitive.check(screen("com.social", el("Text: 'Next' | clickable", false)), t, ""));
    }
}
