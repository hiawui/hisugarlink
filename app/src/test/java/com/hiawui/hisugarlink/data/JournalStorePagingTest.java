package com.hiawui.hisugarlink.data;

import android.content.Context;
import android.database.DatabaseUtils;
import android.database.sqlite.SQLiteDatabase;
import java.time.LocalDateTime;
import java.util.List;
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
public final class JournalStorePagingTest {
    private final Context ctx = RuntimeEnvironment.getApplication();

    @Test public void followsTiedTimestampsAcrossBoundariesEvenWhenBoundaryDeleted() {
        try (RecordStore store = new RecordStore(ctx)) {
            long who = store.listPeople().get(0).id;
            long other = store.addPerson("同住家人", null, "未填写");
            assertTrue(store.listPage(0, null, 50).isEmpty());
            LocalDateTime when = LocalDateTime.of(2026, 1, 2, 9, 30);
            for (int i = 0; i < 120; i++) store.addManual(when, 100 + i, "", i % 2 == 0 ? who : other);
            // Old rows can use an equivalent ISO representation which toString() would normalize.
            store.getWritableDatabase().execSQL("UPDATE readings SET measured_at='2026-01-02T09:30:00.000'");
            List<Reading> expected = store.listForPerson(other);
            assertEquals(60, expected.size());
            assertEquals(120, store.listPage(0, null, 121).size());
            List<Reading> first = store.listPage(other, null, 50);
            for (int i = 0; i < 50; i++) assertEquals(expected.get(i).id, first.get(i).id);
            Reading boundary = first.get(49);
            store.deleteManual(boundary.id);
            // A newly inserted reading above the cursor must not shift the second page.
            store.addManual(when.plusDays(1), 90, "", other);
            List<Reading> rest = store.listPage(other, boundary, 50);
            assertEquals(10, rest.size());
            for (int i = 0; i < 10; i++) assertEquals(expected.get(50+i).id, rest.get(i).id);
            assertTrue(store.listPage(other, rest.get(9), 50).isEmpty());
        }
    }

    @Test public void upgradeFromV5ChangesIndexWithoutRewritingRowsOrMeterProgress() {
        long id, who;
        byte[] anchor = {3,0,(byte)0xea,7,1,2,9,30,0};
        try (RecordStore store = new RecordStore(ctx)) {
            who = store.addPerson("家人", null, "未填写");
            id = store.addManual(LocalDateTime.of(2026,1,2,9,30), 106, "早餐后", who);
            store.setMeterAnchor("METER", anchor);
            SQLiteDatabase db = store.getWritableDatabase();
            db.execSQL("DROP INDEX readings_by_person_time");
            db.execSQL("CREATE INDEX readings_by_person ON readings(person_id)");
            db.setVersion(5);
        }
        try (RecordStore store = new RecordStore(ctx)) {
            SQLiteDatabase db = store.getReadableDatabase();
            assertEquals(6, db.getVersion());
            assertEquals(1, DatabaseUtils.longForQuery(db, "SELECT count(*) FROM sqlite_master WHERE type='index' AND name='readings_by_person_time'", null));
            assertArrayEquals(anchor, store.getMeterAnchor("METER"));
            Reading r = store.listPage(who, null, 1).get(0);
            assertEquals(id, r.id);
            assertEquals(who, r.personId);
            assertEquals("早餐后", r.note);
            assertEquals(106, r.mgDl, 0);
        }
    }

    @Test public void exactPageSizeLookaheadDoesNotInventAnotherPage() {
        try (RecordStore store = new RecordStore(ctx)) {
            long who = store.listPeople().get(0).id;
            LocalDateTime when = LocalDateTime.of(2026, 1, 2, 8, 0);
            for (int i = 0; i < 50; i++) store.addManual(when, 100, "", who);
            assertEquals(50, store.listPage(who, null, 51).size());
            for (int i = 0; i < 50; i++) store.addManual(when.plusHours(1), 101, "", who);
            List<Reading> withLookahead = store.listPage(who, null, 51);
            assertEquals(51, withLookahead.size());
            List<Reading> rest = store.listPage(who, withLookahead.get(49), 51);
            assertEquals(50, rest.size());
            assertEquals(withLookahead.get(50).id, rest.get(0).id);
        }
    }
}
