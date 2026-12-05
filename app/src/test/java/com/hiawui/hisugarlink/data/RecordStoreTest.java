package com.hiawui.hisugarlink.data;

import android.content.Context;
import android.database.sqlite.SQLiteConstraintException;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteException;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.SQLiteMode;

import java.time.LocalDateTime;
import java.util.List;
import java.util.TimeZone;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
public final class RecordStoreTest {
    @Test public void importAddListDeleteAndReopen() {
        Context context = RuntimeEnvironment.getApplication();
        byte[] packet = { 6, 0, 0, (byte) 0xe8, 7, 3, 1, 0, 15, 7, 0x37, (byte) 0xc0, 0x11 };
        Reading first = GlucoseParser.parse(packet, "meter1");
        long manualId;
        LocalDateTime manualTime = first.measuredAt.plusDays(4).plusNanos(123456789);
        String note = "饭后 · test's note";
        try (RecordStore store = new RecordStore(context)) {
            assertTrue(store.list().isEmpty());
            assertTrue(store.saveMeter(first));
            assertFalse("repeat insert", store.saveMeter(first));
            assertTrue("different device", store.saveMeter(GlucoseParser.parse(packet, "meter2")));
            packet[1] = packet[2] = (byte) 0xff;
            assertTrue("sequence 65535", store.saveMeter(GlucoseParser.parse(packet, "meter1")));
            packet[1] = packet[2] = 0;
            packet[6] = 2;
            assertTrue("reused sequence", store.saveMeter(GlucoseParser.parse(packet, "meter1")));
            manualId = store.addManual(manualTime, first.mgDl, note);
            long sameTimeId = store.addManual(manualTime, first.mgDl, null);
            assertTrue("two entries at the same local time", sameTimeId > manualId);
            List<Reading> rows = store.list();
            assertEquals(6, rows.size());
            assertEquals(sameTimeId, rows.get(0).id);
            assertEquals(manualId, rows.get(1).id);
            assertEquals("", rows.get(0).note);
            assertEquals(0, rows.get(2).sequenceNumber);
            assertEquals(2, rows.get(2).measuredAt.getDayOfMonth());
            assertFalse("protect meter record", store.deleteManual(rows.get(2).id));
            assertTrue(store.deleteManual(sameTimeId));
            assertFalse(store.deleteManual(sameTimeId));
        }
        TimeZone originalZone = TimeZone.getDefault();
        try (RecordStore reopened = new RecordStore(context)) {
            TimeZone.setDefault(TimeZone.getTimeZone("Pacific/Honolulu"));
            List<Reading> rows = reopened.list();
            Reading manual = rows.get(0);
            assertEquals(5, rows.size());
            assertEquals(manualId, manual.id);
            assertTrue(manual.manual);
            assertEquals(note, manual.note);
            assertEquals(manualTime, manual.measuredAt);
            assertEquals(first.mgDl, manual.mgDl, 0);
            assertEquals(first.mgDl, rows.get(1).mgDl, 0);
            assertFalse("deduplication after reopen", reopened.saveMeter(first));
        } finally {
            TimeZone.setDefault(originalZone);
        }
    }

    @Test public void editedAndExplicitlyEmptyMeterNotesSurviveReimportAndReopenForDifferentOwners() {
        Context ctx = RuntimeEnvironment.getApplication();
        LocalDateTime base = LocalDateTime.of(2024, 3, 1, 0, 15, 7);
        Reading first = new Reading(0, base.plusHours(2), 101, "", "GLS", 1, base);
        Reading second = new Reading(0, base.plusMinutes(1), 125, "", "GLS", 2, base.plusMinutes(1));
        String custom = "  饭后 2 小时 · 走路  ";
        long firstId, secondId, family;
        try (RecordStore store = new RecordStore(ctx)) {
            assertTrue(store.saveMeter(first));
            Reading unedited = store.list().get(0);
            firstId = unedited.id;
            assertEquals("", unedited.note);
            assertFalse(unedited.noteReviewed);
            store.setMeterNote(firstId, custom);
            family = store.addPerson("家人", null, "未填写");
            store.setDefaultPerson(family);
            assertTrue(store.saveMeter(second));
            secondId = store.list().get(1).id;
            store.setMeterNote(secondId, ""); // Empty even before saving, but explicitly reviewed now.
        }
        try (RecordStore store = new RecordStore(ctx)) {
            assertFalse(store.saveMeter(first));
            assertFalse(store.saveMeter(second));
            List<Reading> rows = store.list();
            assertEquals(2, rows.size());
            Reading old = rows.get(0), next = rows.get(1);
            assertEquals(firstId, old.id);
            assertEquals(custom, old.note);
            assertTrue(old.noteReviewed);
            assertEquals(1, old.personId);
            assertEquals(first.baseTime, old.baseTime);
            assertEquals(first.measuredAt, old.measuredAt);
            assertEquals(first.mgDl, old.mgDl, 0);
            assertEquals(secondId, next.id);
            assertEquals("", next.note);
            assertTrue(next.noteReviewed);
            assertEquals(family, next.personId);
        }
    }

    @Test public void meterNotesRejectInvalidTargetsOverlongTextAndFailedWrites() {
        LocalDateTime base = LocalDateTime.of(2024, 3, 1, 0, 15, 7);
        try (RecordStore store = new RecordStore(RuntimeEnvironment.getApplication())) {
            long manualId = store.addManual(base.minusDays(1), 99, "手动记录");
            assertThrows(IllegalArgumentException.class, () -> store.setMeterNote(manualId, "替换"));
            assertThrows(IllegalArgumentException.class, () -> store.setMeterNote(-1, "替换"));
            assertTrue(store.saveMeter(new Reading(0, base, 101, "", "GLS", 1, base)));
            long id = store.list().get(0).id;
            String limit = new String(new char[500]).replace('\0', '字');
            store.setMeterNote(id, limit);
            assertThrows(IllegalArgumentException.class, () -> store.setMeterNote(id, limit + "!"));
            SQLiteDatabase db = store.getWritableDatabase();
            db.execSQL("CREATE TRIGGER abort_note BEFORE UPDATE OF note ON readings BEGIN "
                    + "SELECT RAISE(ABORT, 'simulated failure'); END");
            assertThrows(SQLiteConstraintException.class, () -> store.setMeterNote(id, ""));
            db.execSQL("DROP TRIGGER abort_note");
            db.execSQL("CREATE TRIGGER skip_note BEFORE UPDATE OF note ON readings BEGIN SELECT RAISE(IGNORE); END");
            assertThrows(IllegalArgumentException.class, () -> store.setMeterNote(id, ""));
            List<Reading> rows = store.list();
            assertEquals(limit, rows.get(0).note);
            assertTrue(rows.get(0).noteReviewed);
            assertEquals("手动记录", rows.get(1).note);
            assertFalse(rows.get(1).noteReviewed);
        }
    }

    @Test public void progressIsRawNormalizedDeviceLocalAndSurvivesReopen() {
        Context ctx = RuntimeEnvironment.getApplication();
        byte[] old = {(byte)0xff, (byte)0xff, (byte)0xe8, 7, 3, 1, 0, 15, 7};
        byte[] next = {0, 0, (byte)0xe8, 7, 3, 2, 0, 15, 7};
        try (RecordStore store = new RecordStore(ctx)) {
            assertNull(store.getMeterAnchor("aa:01"));
            store.setMeterAnchor(" aa:01 ", old);
            store.setMeterAnchor("bb:02", old);
            store.setMeterAnchor("AA:01", next);
        }
        try (RecordStore store = new RecordStore(ctx)) {
            assertArrayEquals(next, store.getMeterAnchor("aa:01"));
            assertArrayEquals(old, store.getMeterAnchor("BB:02"));
            store.setMeterAnchor("aa:01", null);
            store.setMeterAnchor("AA:01", null); // idempotent clear
        }
        try (RecordStore store = new RecordStore(ctx)) {
            assertNull(store.getMeterAnchor("aa:01"));
            assertArrayEquals(old, store.getMeterAnchor(" BB:02 "));
        }
    }

    @Test public void invalidProgressOrFailedCommitDoesNotReplaceExistingAnchor() {
        byte[] old = {1, 0, (byte)0xe8, 7, 3, 1, 0, 15, 7};
        try (RecordStore store = new RecordStore(RuntimeEnvironment.getApplication())) {
            store.setMeterAnchor("meter", old);
            assertThrows(IllegalArgumentException.class, () -> store.setMeterAnchor(" ", old));
            assertThrows(IllegalArgumentException.class, () -> store.getMeterAnchor(null));
            assertThrows(IllegalArgumentException.class, () -> store.setMeterAnchor("meter", new byte[8]));
            assertThrows(IllegalArgumentException.class, () -> store.setMeterAnchor("meter", new byte[10]));
            SQLiteDatabase db = store.getWritableDatabase();
            db.execSQL("CREATE TRIGGER reject_anchor AFTER INSERT ON meter_progress BEGIN "
                    + "SELECT RAISE(ABORT, 'simulated failure'); END");
            assertThrows(SQLiteConstraintException.class, () -> store.setMeterAnchor("meter", new byte[9]));
            assertArrayEquals(old, store.getMeterAnchor("meter"));
            db.execSQL("CREATE TRIGGER reject_clear BEFORE DELETE ON meter_progress BEGIN SELECT RAISE(IGNORE); END");
            assertThrows(SQLiteException.class, () -> store.setMeterAnchor("meter", null));
            assertArrayEquals(old, store.getMeterAnchor("meter"));
        }
    }

    @Test public void onlyAnExistingIdentityCountsAsDuplicate() {
        LocalDateTime base = LocalDateTime.of(2024, 3, 1, 0, 15, 7);
        Reading first = new Reading(0, base, 100, "", "METER", 7, base);
        try (RecordStore store = new RecordStore(RuntimeEnvironment.getApplication())) {
            assertTrue(store.saveMeter(first));
            assertFalse(store.saveMeter(first));
            Reading invalid = new Reading(0, base, -1, "", "METER", 8, base);
            assertThrows(SQLiteConstraintException.class, () -> store.saveMeter(invalid));
            store.getWritableDatabase().execSQL("CREATE TRIGGER skip_insert BEFORE INSERT ON readings "
                    + "BEGIN SELECT RAISE(IGNORE); END");
            Reading missing = new Reading(0, base, 100, "", "METER", 8, base);
            assertThrows(SQLiteException.class, () -> store.saveMeter(missing));
            assertEquals(1, store.list().size());
        }
    }
}
