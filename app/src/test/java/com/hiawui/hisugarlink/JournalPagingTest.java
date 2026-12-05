package com.hiawui.hisugarlink;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ListAdapter;
import android.widget.ListView;
import android.widget.TextView;
import com.hiawui.hisugarlink.data.Reading;
import com.hiawui.hisugarlink.data.RecordStore;
import java.time.LocalDateTime;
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

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
public final class JournalPagingTest {
    private ActivityController<MainActivity> controller;
    private MainActivity activity;
    private long first, second;

    @Before public void setUp() throws Exception {
        try (RecordStore db = new RecordStore(RuntimeEnvironment.getApplication())) {
            first = db.listPeople().get(0).id;
            second = db.addPerson("第二人", null, "未填写");
            LocalDateTime when = LocalDateTime.of(2025, 12, 1, 8, 0);
            for (int i = 0; i < 123; i++) {
                // Shared timestamps cross page boundaries; even/odd readings are different users.
                db.addManual(when.plusMinutes(i / 4), 100, "", i % 2 == 0 ? first : second);
            }
        }
        controller = Robolectric.buildActivity(MainActivity.class).setup();
        activity = controller.get();
        settle();
    }

    @After public void tearDown() throws Exception {
        if (controller != null) {
            controller.pause().stop().destroy();
            assertTrue(activity.database.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    @Test public void scrollAppendsOnePageAtATimeWithoutRecreatingTheListOrMovingItsAnchor() throws Exception {
        ListView list = journal();
        ListAdapter adapter = list.getAdapter();
        checkRows(list, 50, 0);
        scrollNearEnd(list);
        int anchor = list.getFirstVisiblePosition();
        assertTrue(anchor > 0);
        dispatchScroll(list); // Android may report the same edge several times during a fling.
        settle();
        assertSame(list, journal());
        assertSame(adapter, list.getAdapter());
        assertEquals(anchor, list.getFirstVisiblePosition());
        checkRows(list, 100, 0);
        scrollNearEnd(list);
        settle();
        checkRows(list, 123, 0);
        assertEquals("已显示全部记录", footer(list).getText());
        scrollNearEnd(list);
        settle();
        checkRows(list, 123, 0);
    }

    @Test public void changingFilterDropsPendingPageAndChartIncludesRecordsBeyondPageOne() throws Exception {
        ListView all = journal();
        scrollNearEnd(all); // query pending, UI result cannot be delivered until settle()
        activity.filter(second);
        settle();
        ListView filtered = journal();
        checkRows(filtered, 50, second);
        assertEquals(0, filtered.getFirstVisiblePosition());
        dispatchScroll(all); // late callback from the detached all-users list
        settle();
        checkRows(filtered, 50, second);
        activity.openTrend(second);
        settle();
        assertNotNull(find(root(), v -> v instanceof TextView && ((TextView) v).getText().toString()
                .startsWith("61 条测量")));
        activity.onBackPressed();
        settle();
        filtered = journal();
        checkRows(filtered, 50, second);
        scrollNearEnd(filtered);
        settle();
        checkRows(filtered, 61, second);
    }

    @Test public void failedPageKeepsExistingRowsAndRetriesOnlyOnClick() throws Exception {
        ListView list = journal();
        activity.store.getWritableDatabase().execSQL("ALTER TABLE readings RENAME TO readings_unavailable");
        scrollNearEnd(list);
        settle();
        checkRows(list, 50, 0);
        activity.store.getWritableDatabase().execSQL("ALTER TABLE readings_unavailable RENAME TO readings");
        scrollNearEnd(list);
        settle();
        checkRows(list, 50, 0);
        TextView retry = footer(list);
        assertEquals("加载失败，点此重试", retry.getText());
        assertTrue(retry.performClick());
        settle();
        checkRows(list, 100, 0);
    }

    private void settle() throws Exception {
        // Flush layout/scroll callbacks, then join their database work before applying UI results.
        shadowOf(Looper.getMainLooper()).idleFor(32, TimeUnit.MILLISECONDS);
        activity.database.submit(() -> {}).get(10, TimeUnit.SECONDS);
        shadowOf(Looper.getMainLooper()).idleFor(32, TimeUnit.MILLISECONDS);
    }

    private static void scrollNearEnd(ListView list) {
        assertTrue("list must be laid out", list.getWidth() > 0 && list.getHeight() > 0);
        list.setSelectionFromTop(list.getCount() - 2, 0);
        list.measure(View.MeasureSpec.makeMeasureSpec(list.getWidth(), View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(list.getHeight(), View.MeasureSpec.EXACTLY));
        list.layout(list.getLeft(), list.getTop(), list.getRight(), list.getBottom());
        dispatchScroll(list);
    }

    private static void dispatchScroll(ListView list) {
        // ShadowAbsListView captures (but doesn't dispatch) the Android scroll listener.
        shadowOf(list).getOnScrollListener().onScroll(list, list.getFirstVisiblePosition(),
                list.getChildCount(), list.getCount());
    }

    private void checkRows(ListView list, int expected, long owner) {
        assertEquals(expected, list.getCount() - list.getHeaderViewsCount() - list.getFooterViewsCount());
        for (int i = 0; i < expected; i++) {
            Reading r = (Reading) list.getItemAtPosition(i + list.getHeaderViewsCount());
            long id = owner == second ? 122 - 2L * i : 123 - i;
            assertEquals(id, r.id); // descending (time, id), no skips/duplicates
            assertEquals(id % 2 == 0 ? second : first, r.personId);
        }
    }

    private View root() { return activity.getWindow().getDecorView(); }

    private ListView journal() {
        ListView list = (ListView) find(root(), v -> v instanceof ListView);
        assertNotNull(list);
        return list;
    }

    private static TextView footer(ListView list) {
        return (TextView) list.getAdapter().getView(list.getCount() - 1, null, list);
    }

    private static View find(View view, Predicate<View> predicate) {
        if (predicate.test(view)) return view;
        if (view instanceof ViewGroup) {
            ViewGroup children = (ViewGroup) view;
            for (int i = 0; i < children.getChildCount(); i++) {
                View match = find(children.getChildAt(i), predicate);
                if (match != null) return match;
            }
        }
        return null;
    }
}
