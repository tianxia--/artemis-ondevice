package com.artemis.ondevice;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/** The status pill's one line, taken from the model's reasoning. */
public class PillTextTest {

    @Test
    public void keepsWhatFollowsI() {
        assertEquals("点击“Display & touch”进入显示设置",
                FloatingBubble.intent("设置已打开，我点击“Display & touch”进入显示设置。"));
    }

    @Test
    public void dropsFillerBeforeTheAction() {
        assertEquals("打开设置应用", FloatingBubble.intent("任务要求实际进入设置查看，因此我先打开设置应用。"));
    }

    @Test
    public void takesTheLastClauseWithoutI() {
        assertEquals("点击“Display & touch”进入显示设置",
                FloatingBubble.intent("设置首页已打开，点击“Display & touch”进入显示设置"));
    }

    @Test
    public void takesTheLastSentence() {
        assertEquals("进入显示设置调整亮度", FloatingBubble.intent("屏幕显示桌面。我打开系统设置，进入显示设置调整亮度。"));
    }

    @Test
    public void englishReasoning() {
        assertEquals("Tap Save to keep the contact",
                FloatingBubble.intent("The form is filled in. I will tap Save to keep the contact."));
    }

    @Test
    public void emptyReasoningGivesNothing() {
        assertEquals("", FloatingBubble.intent(""));
        assertEquals("", FloatingBubble.intent(null));
    }
}
