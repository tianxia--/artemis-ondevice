package com.artemis.ondevice;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

import org.junit.Test;

/** The no-progress guard: what counts as the same action on the same screen. */
public class RepeatStateTest {

    private static Set<String> screen(String... labels) {
        return new HashSet<>(Arrays.asList(labels));
    }

    private static Set<String> numbered(String prefix, int n) {
        Set<String> s = new HashSet<>();
        for (int i = 0; i < n; i++) s.add(prefix + (char) ('a' + i));
        return s;
    }

    @Test
    public void mostlyTheSameScreenCounts() {
        // A form with ten fields; the keyboard added one element: still the same screen.
        Set<String> a = numbered("field ", 10);
        Set<String> b = new HashSet<>(a);
        b.add("key: Delete");
        assertTrue(new FlashLoop.RepeatState(a, "tap(flag)", null).sameAs(new FlashLoop.RepeatState(b, "tap(flag)", null)));
    }

    @Test
    public void differentActionsDoNotCount() {
        Set<String> a = numbered("field ", 10);
        assertFalse(new FlashLoop.RepeatState(a, "tap(flag)", null).sameAs(new FlashLoop.RepeatState(a, "swipe(up)", null)));
    }

    @Test
    public void aDifferentScreenDoesNotCount() {
        assertFalse(new FlashLoop.RepeatState(numbered("a ", 10), "back()", null)
                .sameAs(new FlashLoop.RepeatState(numbered("b ", 10), "back()", null)));
    }

    @Test
    public void identicalListsWithDifferentPagesDoNotCount() {
        // A book reader: the same element list on every page, the screenshot tells them apart.
        Set<String> list = screen("app:reader", "Menu");
        byte[] page1 = new byte[100], page2 = new byte[100];
        for (int i = 0; i < 100; i++) page2[i] = (byte) (i % 2 == 0 ? 200 : 0);
        assertFalse(new FlashLoop.RepeatState(list, "swipe(left)", page1).sameAs(new FlashLoop.RepeatState(list, "swipe(left)", page2)));
        assertTrue(new FlashLoop.RepeatState(list, "swipe(left)", page1).sameAs(new FlashLoop.RepeatState(list, "swipe(left)", page1.clone())));
    }
}
