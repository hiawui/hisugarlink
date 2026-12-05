package com.hiawui.hisugarlink;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PointF;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.ScrollView;
import com.hiawui.hisugarlink.data.Reading;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.RandomAccess;
import java.util.concurrent.TimeUnit;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.SQLiteMode;
import static android.view.MotionEvent.*;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
public final class GlucoseChartTest {
    private static final long DAY = 86400L;
    private static final long START = LocalDateTime.parse("2025-01-01T00:00").toEpochSecond(ZoneOffset.UTC);
    private ActivityController<MainActivity> lifecycle;
    private MainActivity a;
    private int w, h;
    private long downTime, eventTime;
    private final List<Long> picked = new ArrayList<>(), live = new ArrayList<>(), commits = new ArrayList<>();

    @Before public void setup() {
        lifecycle = Robolectric.buildActivity(MainActivity.class).setup();
        a = lifecycle.get();
        w = a.ui.dp(600);
        h = a.ui.dp(260);
        eventTime = SystemClock.uptimeMillis();
    }

    @After public void teardown() throws Exception {
        lifecycle.pause().stop().destroy();
        assertTrue(a.database.awaitTermination(10, TimeUnit.SECONDS));
    }

    private Reading reading(long offset) {
        LocalDateTime at = LocalDateTime.ofEpochSecond(START + offset, 0, ZoneOffset.UTC);
        long id = a.store.addManual(at, 100, "");
        return a.store.list().stream().filter(r -> r.id == id).findFirst().get();
    }

    private GlucoseChart chart(int days, long end, long minEnd, long maxEnd, Reading... points) {
        GlucoseChart chart = new GlucoseChart(a, Arrays.asList(points), days, end, minEnd, maxEnd,
                picked::add, (position, done) -> (done ? commits : live).add(position));
        layout(chart, w, h);
        return chart;
    }

    private GlucoseChart chart(int days, Reading... points) {
        return chart(days, START + days * DAY, START - 40 * DAY, START + 40 * DAY, points);
    }

    private void layout(View view, int width, int height) {
        view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
        view.layout(0, 0, width, height);
    }

    // Capture the actual plot edges rather than duplicating its dimensions or assuming a fixed density.
    private static class Plot extends Canvas {
        final List<PointF> points = new ArrayList<>();
        final List<String> dates = new ArrayList<>(), clocks = new ArrayList<>();
        float left, right;
        boolean empty;
        int segments;
        float width() { return right - left; }
        @Override public void drawCircle(float cx, float cy, float radius, Paint paint) {
            points.add(new PointF(cx, cy));
        }
        @Override public void drawLine(float x1, float y1, float x2, float y2, Paint p) {
            if (p.getColor() == Views.GREEN) segments++;
        }
        @Override public void drawText(String text, float x, float y, Paint paint) {
            if (text.contains(":")) {
                if (clocks.isEmpty()) left = x; else right = x;
                clocks.add(text);
            } else if (text.matches("\\d{4}-\\d\\d-\\d\\d")) dates.add(text);
            else if (text.equals("暂无血糖记录")) empty = true;
        }
    }

    private Plot draw(GlucoseChart chart) {
        Plot p = new Plot();
        chart.onDraw(p);
        assertEquals(2, p.clocks.size());
        assertTrue(p.width() > 0);
        return p;
    }

    private void touch(View target, int action, float x, float y) {
        eventTime += 16;
        if (action == ACTION_DOWN) downTime = eventTime;
        MotionEvent event = MotionEvent.obtain(downTime, eventTime, action, x, y, 0);
        try { assertTrue(target.dispatchTouchEvent(event)); }
        finally { event.recycle(); }
    }

    @Test public void absolutePositionsUseFullWindowIncludingEmptyDays() {
        Reading first = reading(DAY + DAY / 4), second = reading(DAY + DAY / 2), third = reading(4 * DAY + 3 * DAY / 4);
        for (int days : new int[]{7, 30}) {
            GlucoseChart chart = chart(days, first, second, third);
            Plot p = draw(chart);
            assertEquals(Arrays.asList("00:00", "24:00"), p.clocks);
            assertEquals(Arrays.asList("2025-01-01", days == 7 ? "2025-01-07" : "2025-01-30"), p.dates);
            assertEquals(3, p.points.size());
            float[] offsets = {1.25f, 1.5f, 4.75f};
            for (int i = 0; i < offsets.length; i++) {
                assertEquals(p.left + p.width() * offsets[i] / days, p.points.get(i).x, .01f);
            }
            PointF tap = p.points.get(1);
            touch(chart, ACTION_DOWN, tap.x, tap.y);
            touch(chart, ACTION_UP, tap.x, tap.y);
        }
        assertEquals(Arrays.asList(second.id, second.id), picked);
        assertTrue(commits.isEmpty());
    }

    @Test public void subDayAxisReportsExactSecondsAndExcludesOuterPointsAndSegments() {
        long offset = DAY / 4 + 17;
        Reading before = reading(offset - 1), atStart = reading(offset), late = reading(offset + DAY - 1),
                excluded = reading(offset + DAY);
        long end = START + offset + DAY;
        GlucoseChart chart = chart(1, end, end - DAY, end + DAY, before, atStart, late, excluded);
        Plot p = draw(chart);
        assertEquals(Arrays.asList("2025-01-01", "2025-01-02"), p.dates);
        assertEquals(Arrays.asList("06:00:17", "06:00:17"), p.clocks);
        assertEquals(2, p.points.size());
        assertEquals(p.left, p.points.get(0).x, .01f);
        assertEquals(1, p.segments);
        touch(chart, ACTION_DOWN, p.right, p.points.get(1).y);
        touch(chart, ACTION_UP, p.right, p.points.get(1).y);
        assertEquals(Collections.singletonList(late.id), picked);
    }

    @Test public void emptyWindowTracksMoveBeforeUpAndLocksOriginAcrossBufferChanges() {
        GlucoseChart chart = chart(7);
        Plot p = draw(chart);
        float x = p.left + p.width() / 4, y = h / 2f;
        assertTrue(p.empty);
        touch(chart, ACTION_DOWN, x, y);
        touch(chart, ACTION_UP, x, y);
        assertTrue(picked.isEmpty());
        touch(chart, ACTION_DOWN, x, y);
        touch(chart, ACTION_MOVE, x + p.width() / 4, y);
        long initial = START + 7 * DAY;
        assertEquals(Collections.singletonList(initial - 7 * DAY / 4), live);
        assertTrue(commits.isEmpty());
        Plot movedPlot = draw(chart);
        assertEquals(Arrays.asList("2024-12-30", "2025-01-06"), movedPlot.dates);
        assertEquals(Arrays.asList("06:00", "06:00"), movedPlot.clocks);
        Reading r = reading(DAY);
        chart.setBuffer(Collections.singletonList(r));
        chart.selectId(r.id);
        assertEquals(4, draw(chart).points.size()); // one dot and the three circles of its highlight
        chart.setBuffer(Arrays.asList(reading(-10 * DAY), r));
        assertEquals(4, draw(chart).points.size());
        float releaseX = x + p.width() * .37123f;
        long release = initial - Math.round(((double) releaseX - x) / p.width() * 7 * DAY);
        touch(chart, ACTION_MOVE, releaseX, y);
        assertEquals(Long.valueOf(release), live.get(1));
        touch(chart, ACTION_UP, releaseX, y);
        assertEquals(Collections.singletonList(release), commits);
        assertTrue(picked.isEmpty());
    }

    @Test public void displacementOnlyUpUsesRatioAndClampsInBothDirections() {
        long end = START + 7 * DAY;
        GlucoseChart chart = chart(7, end, end - DAY, end + DAY / 2);
        Plot p = draw(chart);
        float x = p.left + p.width() / 2, y = h / 2f;
        for (int direction : new int[]{1, -1}) {
            touch(chart, ACTION_DOWN, x, y);
            touch(chart, ACTION_UP, x + direction * p.width() / 2, y);
        }
        assertEquals(Arrays.asList(end - DAY, end + DAY / 2), live);
        assertEquals(live, commits);
        touch(chart, ACTION_DOWN, x, y);
        touch(chart, ACTION_MOVE, x - p.width() / 2, y);
        touch(chart, ACTION_UP, x - p.width() / 2, y);
        assertEquals(2, commits.size()); // The window never moved while pinned against maxEnd.
        assertTrue(picked.isEmpty());
    }

    @Test public void cancellationCommitsOnlyAlreadyDisplayedMovement() {
        GlucoseChart chart = chart(7, reading(DAY));
        Plot p = draw(chart);
        float x = p.left + p.width() / 2, y = h / 2f;
        touch(chart, ACTION_DOWN, x, y);
        touch(chart, ACTION_CANCEL, x, y);
        assertTrue(commits.isEmpty());
        touch(chart, ACTION_DOWN, x, y);
        touch(chart, ACTION_MOVE, x - p.width() / 4, y);
        touch(chart, ACTION_CANCEL, x, y);
        assertEquals(Collections.singletonList(START + 7 * DAY + 7 * DAY / 4), commits);
        assertEquals(live, commits);
        assertTrue(picked.isEmpty());
    }

    @Test public void secondFingerCommitsOnceAndIgnoresRemainingEvents() {
        GlucoseChart chart = chart(7, reading(DAY));
        touch(chart, ACTION_DOWN, w / 2f, h / 2f);
        touch(chart, ACTION_MOVE, w / 4f, h / 2f);
        PointerProperties[] fingers = {new PointerProperties(), new PointerProperties()};
        PointerCoords[] coords = {new PointerCoords(), new PointerCoords()};
        for (int i = 0; i < 2; i++) {
            fingers[i].id = i;
            fingers[i].toolType = TOOL_TYPE_FINGER;
            coords[i].x = w / 4f + i * w / 8f;
            coords[i].y = h / 2f;
        }
        for (int action : new int[]{ACTION_POINTER_DOWN, ACTION_POINTER_UP}) {
            MotionEvent e = MotionEvent.obtain(downTime, eventTime += 16, action | (1 << ACTION_POINTER_INDEX_SHIFT),
                    2, fingers, coords, 0, 0, 1, 1, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
            try { assertTrue(chart.dispatchTouchEvent(e)); }
            finally { e.recycle(); }
        }
        touch(chart, ACTION_MOVE, w / 2f, h / 2f);
        touch(chart, ACTION_UP, w / 2f, h / 2f);
        assertEquals(1, commits.size());
        assertEquals(live, commits);
        assertTrue(picked.isEmpty());
    }

    @Test public void verticalDragScrollsParentWithoutSelectingOrChangingWindow() {
        ScrollView parent = new ScrollView(a);
        GlucoseChart chart = chart(7, reading(DAY));
        parent.addView(chart);
        layout(parent, w, a.ui.dp(140));
        assertTrue(parent.canScrollVertically(1));
        touch(parent, ACTION_DOWN, w / 2f, a.ui.dp(120));
        touch(parent, ACTION_MOVE, w / 2f, a.ui.dp(95));
        touch(parent, ACTION_MOVE, w / 2f, a.ui.dp(65));
        touch(parent, ACTION_MOVE, w / 2f, a.ui.dp(25));
        touch(parent, ACTION_UP, w / 2f, a.ui.dp(20));
        assertTrue(parent.getScrollY() > 0);
        assertTrue(picked.isEmpty());
        assertTrue(live.isEmpty());
        assertTrue(commits.isEmpty());
    }

    @Test public void accessibleTimeStepsAndPointSelectionWorkWithoutButtons() {
        Reading r = reading(DAY);
        GlucoseChart chart = chart(7, r);
        assertTrue(chart.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD, null));
        int right = KeyEvent.KEYCODE_DPAD_RIGHT;
        assertTrue(chart.onKeyDown(right, new KeyEvent(KeyEvent.ACTION_DOWN, right)));
        assertEquals(Arrays.asList(START + 6 * DAY, START + 7 * DAY), commits);
        assertTrue(chart.performAccessibilityAction(AccessibilityNodeInfo.ACTION_SELECT, null));
        assertEquals(Collections.singletonList(r.id), picked);
    }

    @Test public void drawingAndPanningSearchBoundsWithoutWalkingOlderHistory() {
        Reading old = reading(-20 * DAY), visible = reading(3 * DAY);
        class Counted extends AbstractList<Reading> implements RandomAccess {
            int reads;
            @Override public int size() { return 100001; }
            @Override public Reading get(int i) { reads++; return i < size() - 1 ? old : visible; }
        }
        Counted history = new Counted();
        GlucoseChart chart = chart(7);
        chart.setBuffer(history);
        Plot p = draw(chart);
        touch(chart, ACTION_DOWN, p.left, h / 2f);
        touch(chart, ACTION_MOVE, p.left + p.width() / 4, h / 2f);
        touch(chart, ACTION_UP, p.left + p.width() / 4, h / 2f);
        assertEquals(1, draw(chart).points.size());
        assertTrue("read " + history.reads + " rows", history.reads < 100);
    }
}
