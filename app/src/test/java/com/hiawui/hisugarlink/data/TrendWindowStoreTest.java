package com.hiawui.hisugarlink.data;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneOffset;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.SQLiteMode;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
public final class TrendWindowStoreTest {
    private static final long DAY = 86_400L;

    private static long seconds(LocalDateTime time) {
        return time.toEpochSecond(ZoneOffset.UTC);
    }

    private static void assertIds(RecordStore.ChartWindow window, long... ids) {
        assertEquals(ids.length, window.points.size());
        for (int i = 0; i < ids.length; i++) assertEquals(ids[i], window.points.get(i).id);
    }

    @Test public void bothSpansUseTheSelectedPersonsBoundsAndClampAtBothEnds() {
        try (RecordStore store = new RecordStore(RuntimeEnvironment.getApplication())) {
            long owner = store.addPerson("家人", null, "未填写");
            long other = store.addPerson("家人", null, "未填写");
            LocalDate first = LocalDate.of(2023, 12, 1), last = first.plusDays(99);
            long latest = store.addManual(last.atTime(LocalTime.MAX), 130, "", owner);
            long earliest = store.addManual(first.atTime(13, 0), 90, "", owner);
            store.addManual(first.minusYears(1).atStartOfDay(), 120, "", other);
            store.addManual(last.atTime(LocalTime.MAX), 120, "", other);
            store.addManual(last.plusYears(1).atStartOfDay(), 120, "", other);

            long lower = seconds(first.atStartOfDay()), upper = seconds(last.plusDays(1).atStartOfDay());
            for (int days : new int[]{7, 30}) {
                long span = days * DAY;
                RecordStore.ChartWindow newest = store.chartWindow(owner, days, null);
                assertTrue(newest.hasHistory);
                assertEquals(lower + span, newest.minEnd);
                assertEquals(upper, newest.maxEnd);
                assertEquals(upper, newest.end);
                assertEquals(upper - 2 * span, newest.bufferStart);
                assertEquals(upper, newest.bufferEnd);
                assertIds(newest, latest);
                assertEquals(upper, store.chartWindow(owner, days, Long.MAX_VALUE).end);

                RecordStore.ChartWindow oldest = store.chartWindow(owner, days, Long.MIN_VALUE);
                assertEquals(lower + span, oldest.end);
                assertEquals(lower, oldest.bufferStart);
                assertEquals(lower + 2 * span, oldest.bufferEnd);
                assertIds(oldest, earliest);
            }
        }
    }

    @Test public void middleBufferIncludesExactStartAndExcludesExactEndAtDifferentPrecisions() {
        try (RecordStore store = new RecordStore(RuntimeEnvironment.getApplication())) {
            LocalDateTime minute = LocalDate.of(2024, 3, 1).atTime(14, 5);
            for (int sec : new int[]{0, 17}) {
                long owner = store.addPerson("家人", null, "未填写");
                store.addManual(minute.minusDays(50), 100, "", owner);
                store.addManual(minute.plusDays(50), 100, "", owner);
                LocalDateTime end = minute.plusSeconds(sec), startKey = end.minusDays(14), endKey = end.plusDays(7);
                store.addManual(startKey.minusNanos(1), 100, "", owner);
                store.addManual(endKey, 100, "", owner);
                long tail = store.addManual(endKey.minusNanos(1), 100, "", owner);
                long afterStart = store.addManual(startKey.plusNanos(1), 100, "", owner);
                long atStart = store.addManual(startKey, 100, "", owner);
                long tied = store.addManual(startKey, 110, "", owner);
                long visible = store.addManual(end.minusDays(7), 110, "", owner);

                RecordStore.ChartWindow w = store.chartWindow(owner, 7, seconds(end));
                assertEquals(seconds(end), w.end);
                assertEquals(seconds(startKey), w.bufferStart);
                assertEquals(seconds(endKey), w.bufferEnd);
                assertIds(w, atStart, tied, afterStart, visible, tail);
            }
        }
    }

    @Test public void longGapCanContainAnEntireEmptyBufferWithoutSnapping() {
        try (RecordStore store = new RecordStore(RuntimeEnvironment.getApplication())) {
            long owner = store.listPeople().get(0).id;
            LocalDateTime end = LocalDate.of(2024, 2, 1).atTime(12, 34, 56);
            store.addManual(end.minusYears(1), 100, "", owner);
            store.addManual(end.plusYears(1), 100, "", owner);
            RecordStore.ChartWindow w = store.chartWindow(owner, 30, seconds(end));
            assertTrue(w.hasHistory);
            assertEquals(seconds(end), w.end);
            assertEquals(w.end - 60 * DAY, w.bufferStart);
            assertEquals(w.end + 30 * DAY, w.bufferEnd);
            assertIds(w);
        }
    }

    @Test public void noHistoryShowsFullWindowThroughTodayEvenForAHistoricalRequest() {
        try (RecordStore store = new RecordStore(RuntimeEnvironment.getApplication())) {
            store.addManual(LocalDate.of(2000, 2, 3).atStartOfDay(), 100, "");
            long owner = store.addPerson("家人", null, "未填写");
            LocalDate before = LocalDate.now();
            RecordStore.ChartWindow empty = store.chartWindow(owner, 7, 0L);
            assertFalse(empty.hasHistory);
            assertTrue(empty.end == seconds(before.plusDays(1).atStartOfDay())
                    || empty.end == seconds(LocalDate.now().plusDays(1).atStartOfDay()));
            assertEquals(empty.end, empty.minEnd);
            assertEquals(empty.end, empty.maxEnd);
            assertEquals(empty.end - 7 * DAY, empty.bufferStart);
            assertEquals(empty.end, empty.bufferEnd);
            assertIds(empty);
        }
    }

    @Test public void shortHistoryKeepsFullViewportIncludingFinalNanosecondOfYear9999() {
        try (RecordStore store = new RecordStore(RuntimeEnvironment.getApplication())) {
            long owner = store.listPeople().get(0).id;
            LocalDate last = LocalDate.of(9999, 12, 31);
            long latest = store.addManual(last.atTime(LocalTime.MAX), 120, "", owner);
            long first = store.addManual(last.minusDays(2).atStartOfDay(), 120, "", owner);
            RecordStore.ChartWindow w = store.chartWindow(owner, 30, Long.MIN_VALUE);
            assertTrue(w.hasHistory);
            assertEquals(seconds(last.plusDays(1).atStartOfDay()), w.end);
            assertEquals(w.end, w.minEnd);
            assertEquals(w.end, w.maxEnd);
            assertEquals(w.end - 30 * DAY, w.bufferStart);
            assertEquals(w.end, w.bufferEnd);
            assertIds(w, first, latest);
        }
    }
}
