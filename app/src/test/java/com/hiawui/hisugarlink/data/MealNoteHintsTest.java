package com.hiawui.hisugarlink.data;

import java.time.LocalDateTime;
import java.util.Arrays;
import org.junit.Test;
import static org.junit.Assert.*;

public final class MealNoteHintsTest {
    private String at(String time, double mgDl) {
        return MealNoteHints.suggest(LocalDateTime.parse("2026-01-05T" + time), mgDl);
    }

    @Test public void sevenOptionsAndMealWindows() {
        String[] hours = {"06:45", "09:00", "11:10", "13:00", "17:05", "19:45", "21:00"};
        String[] expected = {"早餐前", "早餐后", "午餐前", "午餐后", "晚餐前", "晚餐后", "睡前"};
        assertEquals(Arrays.asList(expected), MealNoteHints.OPTIONS);
        for (int i = 0; i < hours.length; i++) assertEquals(expected[i], at(hours[i], 120));
    }

    @Test public void valueIsOnlyATieBreakerAndMayGiveNoHint() {
        assertEquals("午餐前", at("12:15", 95));
        assertEquals("午餐后", at("12:15", 145));
        assertEquals("", at("12:15", 120));
        assertEquals("", at("12:30", 120));
        assertEquals("午餐后", at("12:31", 95));
        assertEquals("早餐后", at("09:00", 5.5 * Reading.MG_DL_PER_MMOL_L));
        assertEquals("", at("03:30", 160));
        assertEquals("", at("16:00", 100));
        assertEquals("", at("21:05", Double.NaN));
        assertEquals("", MealNoteHints.suggest(null, 120));
    }
}
