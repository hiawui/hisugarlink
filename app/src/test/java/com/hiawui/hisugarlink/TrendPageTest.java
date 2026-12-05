package com.hiawui.hisugarlink;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

import android.app.AlertDialog;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.os.Bundle;
import android.os.Looper;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ListView;
import android.widget.TextView;
import com.hiawui.hisugarlink.data.GlucoseParser;
import com.hiawui.hisugarlink.data.RecordStore;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.SQLiteMode;
import org.robolectric.shadows.ShadowAlertDialog;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
public final class TrendPageTest {
    private ActivityController<MainActivity> controller;
    private MainActivity activity;
    private long first, second;
    private static final LocalDateTime OLDEST = LocalDateTime.parse("2018-12-04T07:05");
    private static final LocalDateTime METER = LocalDateTime.parse("2018-12-25T09:15");
    private static final LocalDateTime YEAR_END = LocalDateTime.parse("2018-12-31T23:59");
    private static final LocalDateTime YEAR_START = LocalDateTime.parse("2019-01-01T00:00");
    private static final LocalDateTime LATEST = LocalDateTime.parse("2019-01-07T23:59");
    private static final LocalDateTime OTHER_LATEST = LocalDateTime.parse("2021-03-02T12:35");
    private static final LocalDateTime FOREIGN = LocalDateTime.parse("2018-12-20T13:00");
    private static final DateTimeFormatter TITLE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm", Locale.ROOT);

    @Before public void setUp() throws Exception {
        try (RecordStore db = new RecordStore(RuntimeEnvironment.getApplication())) {
            first = db.listPeople().get(0).id;
            db.updatePerson(first, "同名", null, "未填写");
            second = db.addPerson("同名", null, "未填写");
            // Out-of-order inserts, including a foreign point in an otherwise empty week.
            db.addManual(LATEST, 140, "", first);
            db.addManual(LATEST.minusHours(1), 138, "", first);
            db.addManual(OTHER_LATEST, 170, "", second);
            db.addManual(OLDEST, 90, "", first);
            db.addManual(FOREIGN, 180, "", second);
            db.addManual(LocalDateTime.parse("2015-04-02T08:00"), 160, "", second); // not first's minimum
            db.addManual(YEAR_END, 128, "", first);
            db.addManual(YEAR_START, 115, "", first);
            byte[] packet = {2, 1, 0, (byte) METER.getYear(), (byte) (METER.getYear() >> 8),
                (byte) METER.getMonthValue(), (byte) METER.getDayOfMonth(), 9, 15, 0, 108, (byte) 0xb0, 0x11};
            assertTrue(db.saveMeter(GlucoseParser.parse(packet, "TEST METER")));
        }
        controller = Robolectric.buildActivity(MainActivity.class).setup();
        activity = controller.get();
        idle();
    }

    @After public void tearDown() throws Exception {
        if (controller != null) {
            controller.pause().stop().destroy();
            assertTrue(activity.database.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    @Test public void heldFingerMovesWindowAndUpdatesDetailsWithoutReplacingChartOrSnappingOnRelease() {
        click(label(journalHeader(), "血糖曲线"));
        AlertDialog picker = dialog("选择曲线用户");
        assertEquals(2, picker.getListView().getCount()); // no aggregate "全部用户" curve
        choose(picker, numbered(first));
        assertNotNull(label(root(), "血糖曲线"));

        assertNull(label(root(), "全部"));
        assertNull(label(root(), "近7天"));
        assertNull(label(root(), "近30天"));
        assertNull(label(root(), "上一段"));
        assertNull(label(root(), "下一段"));
        assertEquals(YEAR_START, start(7)); // right edge is Jan 8 00:00, exclusive
        count(3);
        point(LATEST, 140);
        unavailable("下一条");
        press("上一条");
        point(LATEST.minusHours(1), 138);
        press("上一条");
        point(YEAR_START, 115);
        assertTrue(contains("手动记录"));
        unavailable("上一条");

        Finger finger = new Finger(.22f, .5f);
        finger.move(.39f);
        LocalDateTime earlier = start(7);
        assertTrue(earlier.isBefore(YEAR_START) && earlier.isAfter(YEAR_START.minusDays(4)));
        count(2);
        finger.move(.62f);
        LocalDateTime farther = start(7);
        assertTrue(farther.isBefore(earlier));
        finger.move(.48f); // reverse direction before lifting the same finger
        LocalDateTime midway = start(7);
        if (midway.toLocalTime().equals(LocalTime.MIDNIGHT)) {
            finger.move(.51f); // an exact day is possible at a particular screen width
            midway = start(7);
        }
        assertTrue(midway.isAfter(farther) && midway.isBefore(earlier));
        assertNotEquals(LocalTime.MIDNIGHT, midway.toLocalTime());
        finger.lift();
        assertEquals(midway, start(7));
        press("返回记录");
        assertNotNull(label(journalHeader(), activity.getString(R.string.picker_option, "全部用户")));
    }

    @Test public void repeatedDragsCrossEmptyWindowsAndStopAtThisPersonsFirstAndLastDay() {
        activity.openTrend(first);
        idle();
        LocalDateTime minimum = OLDEST.toLocalDate().atStartOfDay();
        LocalDateTime current = start(7);
        boolean sawForeignOnly = false;
        for (int i = 0; i < 18 && !current.equals(minimum); i++) {
            LocalDateTime before = current;
            current = drag(7, .2f, .64f);
            assertTrue(current.isBefore(before) && !current.isBefore(minimum));
            LocalDateTime end = current.plusDays(7);
            if (current.isBefore(FOREIGN) && end.isAfter(FOREIGN) && end.isBefore(METER)) {
                sawForeignOnly = true;
                count(0);
                unavailable("上一条");
                unavailable("下一条");
                assertFalse(contains("手动记录"));
                assertFalse(contains("血糖仪同步"));
            }
        }
        assertTrue("empty windows remain draggable; a foreign point does not fill them", sawForeignOnly);
        assertEquals(minimum, current);
        assertEquals(minimum, drag(7, .2f, .72f));
        count(1);
        point(OLDEST, 90);

        press("30天");
        assertEquals(minimum, drag(30, .2f, .72f));
        count(4); // OLDEST, meter reading and both sides of New Year
        LocalDateTime maximum = YEAR_START.plusDays(7).minusDays(30);
        assertEquals(maximum, drag(30, .72f, .2f));
        count(5);
        assertEquals(maximum, drag(30, .72f, .2f));
    }

    @Test public void lessThanOneWindowOfHistoryCannotBeDraggedInEitherDirection() {
        long id = activity.store.addPerson("单次测量", null, "未填写");
        activity.store.addManual(LATEST, 99, "", id);
        activity.reload();
        idle();
        activity.openTrend(id);
        idle();
        for (int days : new int[]{7, 30}) {
            press(days + "天");
            LocalDateTime expected = YEAR_START.plusDays(7 - days);
            assertEquals(expected, start(days));
            assertEquals(expected, drag(days, .19f, .78f));
            assertEquals(expected, drag(days, .78f, .19f));
        }
        count(1);
        point(LATEST, 99);
    }

    @Test public void filteredJournalOpensDirectlyAndSwitchingPeopleResetsTheEndButNotTheJournalFilter() {
        click(label(journalHeader(), activity.getString(R.string.picker_option, "全部用户")));
        choose(dialog("按用户查看"), numbered(second));
        click(label(journalHeader(), "血糖曲线"));
        AlertDialog latest = ShadowAlertDialog.getLatestAlertDialog();
        assertTrue("already-filtered journal should enter directly", latest == null || !latest.isShowing());
        LocalDateTime secondStart = OTHER_LATEST.toLocalDate().atStartOfDay().minusDays(6);
        assertEquals(secondStart, start(7));
        point(OTHER_LATEST, 170);
        unavailable("上一条");
        unavailable("下一条");
        assertTrue(drag(7, .20f, .72f).isBefore(secondStart));
        count(0);
        click(description("切换曲线用户"));
        choose(dialog("选择曲线用户"), numbered(first));
        assertEquals(YEAR_START, start(7));
        point(LATEST, 140);
        click(description("切换曲线用户"));
        choose(dialog("选择曲线用户"), numbered(second));
        assertEquals(secondStart, start(7));
        point(OTHER_LATEST, 170);
        activity.onBackPressed();
        idle();
        View header = journalHeader();
        assertEquals(second, activity.filterId);
        assertNotNull(label(header, "3 条"));
        assertNotNull(label(header, activity.value(170)));
    }

    @Test public void tappedPointInHistoricalWindowSurvivesUnitChangeAndSavedState() throws Exception {
        activity.openTrend(first);
        idle();
        press("30天");
        assertEquals(YEAR_START.plusDays(7).minusDays(30), start(30));
        LocalDateTime historical = drag(30, .2f, .28f);
        if (historical.toLocalTime().equals(LocalTime.MIDNIGHT)) historical = drag(30, .39f, .35f);
        assertNotEquals(LocalTime.MIDNIGHT, historical.toLocalTime());
        // Meter point is the lowest visible value, isolated by >6 days from the others.
        float fraction = Duration.between(historical, METER).toMinutes() / (30 * 1440f);
        if (contains(Journal.DATE_TIME.format(METER))) press("下一条");
        new Finger(fraction, .84f).lift();
        point(METER, 108);
        assertTrue(contains("血糖仪同步"));
        click(description("显示单位，当前 mmol/L"));
        choose(dialog("血糖显示单位"), "mg/dL");
        assertEquals("mg/dL", activity.unit());
        assertEquals(historical, start(30));
        point(METER, 108);

        Bundle state = new Bundle();
        controller.pause().saveInstanceState(state).stop().destroy();
        controller = null;
        assertTrue(activity.database.awaitTermination(10, TimeUnit.SECONDS));
        controller = Robolectric.buildActivity(MainActivity.class).setup(state);
        activity = controller.get();
        idle(); // restore journal/profiles; its UI callback opens the saved trend page
        idle(); // join the chart query started by that callback
        assertEquals(historical, start(30));
        point(METER, 108);
        press("下一条");
        point(YEAR_END, 128);
    }

    private LocalDateTime start(int days) {
        for (int span : new int[]{7, 30}) {
            View option = label(root(), span + "天");
            assertNotNull(option);
            assertEquals("selected span", days == span, option.isSelected());
        }
        TextView title = (TextView) find(root(), v -> v instanceof TextView &&
                ((TextView) v).getText().toString().contains(" 至 "));
        assertNotNull("missing visible time range", title);
        String[] bounds = title.getText().toString().split(" 至 ");
        assertEquals(2, bounds.length);
        LocalDateTime start = LocalDateTime.parse(bounds[0], TITLE);
        assertEquals(start.plusHours(days * 24L), LocalDateTime.parse(bounds[1], TITLE));
        return start;
    }

    private void count(int expected) {
        assertNotNull("expected " + expected + " measurements", find(root(), v -> v instanceof TextView &&
                ((TextView) v).getText().toString().startsWith(expected + " 条测量")));
    }

    private GlucoseChart chart() {
        GlucoseChart chart = (GlucoseChart) find(root(), v -> v instanceof GlucoseChart);
        assertNotNull("expected a visible chart", chart);
        return chart;
    }

    private LocalDateTime drag(int days, float from, float to) {
        Finger finger = new Finger(from, .5f);
        finger.move(to);
        LocalDateTime held = start(days);
        finger.lift(); // finish gesture, including any asynchronous buffer refill
        assertEquals("lifting must not step or snap the viewport", held, start(days));
        return held;
    }

    /** Dispatch the same DOWN/MOVE.../UP stream Android sends to the chart, not a shift callback. */
    private final class Finger {
        final GlucoseChart target = chart();
        final long down = SystemClock.uptimeMillis();
        final int w, h;
        final float y;
        float x;
        long eventTime = down;

        Finger(float x, float y) {
            this.x = x;
            this.y = y;
            w = target.getWidth() > 0 ? target.getWidth() : activity.ui.dp(600);
            h = target.getHeight() > 0 ? target.getHeight() : activity.ui.dp(224);
            target.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY));
            target.layout(target.getLeft(), target.getTop(), target.getLeft() + w, target.getTop() + h);
            Bitmap bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            target.draw(new Canvas(bitmap));
            bitmap.recycle();
            dispatch(MotionEvent.ACTION_DOWN);
        }

        void move(float fraction) {
            x = fraction;
            dispatch(MotionEvent.ACTION_MOVE);
            idle();
            assertSame("chart must keep handling the same touch stream", target, chart());
        }

        void lift() {
            dispatch(MotionEvent.ACTION_UP);
            idle();
        }

        private void dispatch(int action) {
            MotionEvent event = MotionEvent.obtain(down, eventTime, action, w * x, h * y, 0);
            try { assertTrue(target.dispatchTouchEvent(event)); }
            finally { event.recycle(); }
            eventTime += 16;
        }
    }

    private void idle() {
        try { activity.database.submit(() -> {}).get(10, TimeUnit.SECONDS); }
        catch (Exception error) { throw new AssertionError(error); }
        shadowOf(Looper.getMainLooper()).idle();
    }

    private View root() { return activity.getWindow().getDecorView(); }

    private View journalHeader() {
        ListView list = (ListView) find(root(), v -> v instanceof ListView);
        assertNotNull("expected journal list", list);
        return list.getAdapter().getView(0, null, list);
    }

    private static View find(View v, Predicate<View> predicate) {
        if (v.getVisibility() != View.VISIBLE) return null;
        if (predicate.test(v)) return v;
        if (v instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) v;
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = find(group.getChildAt(i), predicate);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static View label(View root, String text) {
        return find(root, v -> v instanceof TextView && text.contentEquals(((TextView) v).getText()));
    }

    private View description(String desc) {
        return find(root(), v -> desc.equals(v.getContentDescription()));
    }

    private boolean contains(String text) {
        return find(root(), v -> v instanceof TextView && ((TextView) v).getText().toString().contains(text)) != null;
    }

    private void point(LocalDateTime when, double mgDl) {
        String date = Journal.DATE_TIME.format(when), value = activity.value(mgDl) + " " + activity.unit();
        assertTrue("missing point date: " + date, contains(date));
        assertTrue("missing point value: " + value, contains(value));
    }

    private void click(View target) {
        assertNotNull("missing control", target);
        assertTrue(target.isEnabled());
        assertTrue(target.performClick());
        idle();
    }

    private void press(String text) { click(label(root(), text)); }

    private void unavailable(String text) {
        View control = label(root(), text);
        assertTrue(text + " should be unavailable", control == null || !control.isEnabled());
    }

    private static String numbered(long id) { return "同名（编号 " + id + "）"; }

    private static AlertDialog dialog(String title) {
        AlertDialog dialog = ShadowAlertDialog.getLatestAlertDialog();
        assertNotNull(dialog);
        assertTrue(dialog.isShowing());
        assertNotNull("dialog title: " + title, label(dialog.getWindow().getDecorView(), title));
        return dialog;
    }

    private void choose(AlertDialog dialog, String option) {
        ListView list = dialog.getListView();
        for (int i = 0; i < list.getCount(); i++) {
            if (!list.getItemAtPosition(i).toString().startsWith(option)) continue;
            View row = list.getAdapter().getView(i, null, list);
            assertTrue(list.performItemClick(row, i, list.getItemIdAtPosition(i)));
            idle();
            assertFalse(dialog.isShowing());
            return;
        }
        fail("missing dialog option: " + option);
    }
}
