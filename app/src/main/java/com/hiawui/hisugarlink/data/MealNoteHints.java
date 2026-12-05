package com.hiawui.hisugarlink.data;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** Local diary shortcuts, not an assessment of glucose levels or an observation of a meal. */
public final class MealNoteHints {
    private MealNoteHints() {}

    public static final List<String> OPTIONS = Collections.unmodifiableList(Arrays.asList(
            "早餐前", "早餐后", "午餐前", "午餐后", "晚餐前", "晚餐后", "睡前"));

    /** Input is the meter's local measurement time (including offset) and the stored mg/dL value. */
    public static String suggest(LocalDateTime measuredAt, double mgDl) {
        if (measuredAt == null || !Double.isFinite(mgDl) || mgDl <= 0) return "";
        int minute = measuredAt.getHour() * 60 + measuredAt.getMinute();
        if (minute >= 21 * 60) return OPTIONS.get(6);
        if (minute >= 5 * 60 + 30 && minute < 10 * 60) return meal(minute, 7 * 60 + 30, mgDl, 0);
        if (minute >= 11 * 60 && minute < 15 * 60) return meal(minute, 12 * 60 + 15, mgDl, 2);
        if (minute >= 17 * 60 && minute < 21 * 60) return meal(minute, 18 * 60 + 30, mgDl, 4);
        return ""; // No useful time cue (e.g. overnight, mid-afternoon).
    }

    private static String meal(int minute, int usualMealMinute, double mgDl, int before) {
        if (minute < usualMealMinute - 15) return OPTIONS.get(before);
        if (minute > usualMealMinute + 15) return OPTIONS.get(before + 1);
        // In the ambiguous half-hour only, use the reading as a weak tie-breaker.
        // These are diary heuristics, not clinical cutoffs; abstain when neither cue is strong.
        if (mgDl <= 100) return OPTIONS.get(before);
        if (mgDl >= 140) return OPTIONS.get(before + 1);
        return "";
    }
}
