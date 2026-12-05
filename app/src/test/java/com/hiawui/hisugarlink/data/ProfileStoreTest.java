package com.hiawui.hisugarlink.data;

import android.content.Context;
import android.database.Cursor;
import android.database.DatabaseUtils;
import android.database.sqlite.SQLiteConstraintException;
import android.database.sqlite.SQLiteDatabase;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.SQLiteMode;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
public final class ProfileStoreTest {
    private static final LocalDateTime BASE = LocalDateTime.of(2024, 3, 1, 0, 15, 7);
    private static final byte[] V4_ANCHOR = {32, 0, (byte)0xe8, 7, 3, 1, 0, 15, 7};

    @Test public void v1UpgradeRetainsBothKindsOfReadingAndTheirIdentities() {
        Context ctx = RuntimeEnvironment.getApplication();
        // Original v1 schema, including the index and record identity used by the first release.
        try (SQLiteDatabase db = ctx.openOrCreateDatabase("readings.db", Context.MODE_PRIVATE, null)) {
            db.execSQL("CREATE TABLE readings (id INTEGER PRIMARY KEY AUTOINCREMENT, "
                    + "measured_at TEXT NOT NULL, mg_dl REAL NOT NULL CHECK(mg_dl > 0), "
                    + "note TEXT NOT NULL DEFAULT '', device_id TEXT, sequence_number INTEGER, base_time TEXT, "
                    + "CHECK ((device_id IS NULL AND sequence_number IS NULL AND base_time IS NULL) OR "
                    + "(device_id IS NOT NULL AND sequence_number IS NOT NULL AND sequence_number BETWEEN 0 AND 65535 "
                    + "AND base_time IS NOT NULL)), UNIQUE(device_id, sequence_number, base_time) ON CONFLICT IGNORE)");
            db.execSQL("CREATE INDEX readings_by_time ON readings(measured_at DESC,id DESC)");
            db.execSQL("INSERT INTO readings(id, measured_at, mg_dl, note) VALUES (42,?,92.1234567,'餐后')",
                    new Object[]{BASE.toString()});
            db.execSQL("INSERT INTO readings(id, measured_at, mg_dl, device_id, sequence_number, base_time) "
                    + "VALUES (43,?,103,'GLS',65535,?)", new Object[]{BASE.plusMinutes(15).toString(), BASE.toString()});
            db.execSQL("INSERT INTO readings(id, measured_at, mg_dl) VALUES (501,?,10)", new Object[]{BASE.toString()});
            db.execSQL("DELETE FROM readings WHERE id=501");
            db.setVersion(1);
        }
        try (RecordStore store = new RecordStore(ctx)) {
            List<Reading> readings = store.list();
            assertEquals(2, readings.size());
            assertEquals(6, store.getReadableDatabase().getVersion());
            assertNull(store.getMeterAnchor("GLS"));
            long self = onlyDefault(store);
            assertNull(store.listPeople().get(0).birthDate);
            for (Reading reading : readings) {
                assertEquals(self, reading.personId);
                assertEquals("本人", reading.personName);
            }
            Reading meter = readings.get(0);
            assertEquals(43, meter.id);
            assertFalse(meter.manual);
            assertEquals("GLS", meter.deviceId);
            assertEquals(65535, meter.sequenceNumber);
            assertEquals(BASE, meter.baseTime);
            assertEquals(BASE.plusMinutes(15), meter.measuredAt);
            assertEquals(103d, meter.mgDl, 0);
            assertFalse(store.saveMeter(meter));
            Reading manual = readings.get(1);
            assertEquals(42, manual.id);
            assertTrue(manual.manual);
            assertEquals(BASE, manual.measuredAt);
            assertEquals(92.1234567, manual.mgDl, 0);
            assertEquals("餐后", manual.note);
            assertTrue(store.addManual(BASE, 90, "新记录") > 501);
        }
        try (RecordStore store = new RecordStore(ctx)) {
            assertEquals(3, store.list().size());
            assertEquals(1, store.listPeople().size());
            assertEquals(onlyDefault(store), store.list().get(0).personId);
        }
    }

    private static void createLegacyProfileDatabase(Context ctx, int version) {
        try (SQLiteDatabase db = ctx.openOrCreateDatabase("readings.db", Context.MODE_PRIVATE, null)) {
            db.execSQL("CREATE TABLE people (id INTEGER PRIMARY KEY AUTOINCREMENT, "
                    + "name TEXT NOT NULL CHECK(length(trim(name)) BETWEEN 1 AND 50), "
                    + (version == 2 ? "age INTEGER CHECK(age BETWEEN 0 AND 150), " : "birth_date TEXT, ")
                    + "sex TEXT NOT NULL CHECK(sex IN ('未填写','男','女','其他')))");
            db.execSQL("CREATE TABLE default_person (singleton INTEGER PRIMARY KEY CHECK(singleton=1), "
                    + "person_id INTEGER NOT NULL REFERENCES people(id) ON DELETE RESTRICT)");
            db.execSQL("CREATE TRIGGER keep_default_person BEFORE DELETE ON default_person BEGIN "
                    + "SELECT RAISE(ABORT, 'default profile is required'); END");
            db.execSQL("CREATE TABLE readings (id INTEGER PRIMARY KEY AUTOINCREMENT, "
                    + "measured_at TEXT NOT NULL, mg_dl REAL NOT NULL CHECK(mg_dl > 0), "
                    + "note TEXT NOT NULL DEFAULT '', device_id TEXT, sequence_number INTEGER, base_time TEXT, "
                    + "person_id INTEGER NOT NULL REFERENCES people(id) ON DELETE RESTRICT, "
                    + "CHECK ((device_id IS NULL AND sequence_number IS NULL AND base_time IS NULL) OR "
                    + "(device_id IS NOT NULL AND sequence_number IS NOT NULL AND sequence_number BETWEEN 0 AND 65535 "
                    + "AND base_time IS NOT NULL)), UNIQUE(device_id, sequence_number, base_time) ON CONFLICT IGNORE)");
            db.execSQL("CREATE INDEX readings_by_time ON readings(measured_at DESC, id DESC)");
            db.execSQL("CREATE INDEX readings_by_person ON readings(person_id)");
            db.execSQL("INSERT INTO people VALUES (1,'本人',NULL,'未填写'),(7,'家人',?,'女')",
                    new Object[]{version == 2 ? 38 : "1988-03-02"});
            db.execSQL("INSERT INTO default_person VALUES (1,7)");
            db.execSQL("INSERT INTO readings(id, measured_at, mg_dl, note, person_id) "
                    + "VALUES (20,?,91,'早饭',1)", new Object[]{BASE.toString()});
            db.execSQL("INSERT INTO readings(id, measured_at, mg_dl, device_id, sequence_number, base_time, person_id) "
                    + "VALUES (21,?,104,'METER',32,?,7)", new Object[]{BASE.toString(), BASE.toString()});
            if (version == 4) {
                db.execSQL("CREATE TABLE meter_progress (device_id TEXT PRIMARY KEY NOT NULL, anchor BLOB NOT NULL "
                        + "CHECK(typeof(anchor)='blob' AND length(anchor)=9))");
                db.execSQL("INSERT INTO meter_progress VALUES ('METER',?)", new Object[]{V4_ANCHOR});
                db.execSQL("UPDATE readings SET note='旧自定义备注' WHERE id=21");
            }
            db.setVersion(version);
        }
    }

    @Test public void v2UpgradeRetainsProfilesDefaultAndOwnersWithoutGuessingBirthdays() {
        Context ctx = RuntimeEnvironment.getApplication();
        createLegacyProfileDatabase(ctx, 2);
        try (RecordStore store = new RecordStore(ctx)) {
            assertEquals(6, store.getReadableDatabase().getVersion());
            assertNull(store.getMeterAnchor("METER"));
            List<Person> people = store.listPeople();
            assertEquals(2, people.size());
            assertEquals(7, onlyDefault(store));
            assertEquals("家人", people.get(0).name);
            assertEquals("女", people.get(0).sex);
            assertNull(people.get(0).birthDate);
            assertEquals(1, people.get(1).id);
            assertEquals("本人", people.get(1).name);
            assertNull(people.get(1).birthDate);
            assertEquals(2, store.list().size());
            assertEquals(1, byId(store, 20).personId);
            assertEquals("早饭", byId(store, 20).note);
            Reading meter = byId(store, 21);
            assertEquals(7, meter.personId);
            assertEquals("METER", meter.deviceId);
            assertFalse(store.saveMeter(meter));
            store.updatePerson(7, "家人", LocalDate.of(1988, 3, 2), "女");
            assertEquals(LocalDate.of(1988, 3, 2), store.listPeople().get(0).birthDate);
            assertEquals(7, byId(store, store.addManual(BASE, 96, "升级后")).personId);
        }
    }

    @Test public void v3UpgradeAddsEmptyProgressWithoutChangingExistingData() {
        Context ctx = RuntimeEnvironment.getApplication();
        createLegacyProfileDatabase(ctx, 3);
        try (RecordStore store = new RecordStore(ctx)) {
            assertEquals(6, store.getReadableDatabase().getVersion());
            assertEquals(2, store.listPeople().size());
            assertEquals(7, onlyDefault(store));
            assertEquals(LocalDate.of(1988, 3, 2), store.listPeople().get(0).birthDate);
            assertEquals(2, store.list().size());
            Reading manual = byId(store, 20), meter = byId(store, 21);
            assertEquals(1, manual.personId);
            assertEquals("早饭", manual.note);
            assertEquals(91, manual.mgDl, 0);
            assertEquals(7, meter.personId);
            assertEquals("家人", meter.personName);
            assertEquals(32, meter.sequenceNumber);
            assertEquals(BASE, meter.baseTime);
            assertFalse(store.saveMeter(meter));
            assertNull("don't infer progress even from deduplicated readings", store.getMeterAnchor("meter"));
            byte[] anchor = {32, 0, (byte)0xe8, 7, 3, 1, 0, 15, 7};
            store.setMeterAnchor("meter", anchor);
            assertArrayEquals(anchor, store.getMeterAnchor("METER"));
        }
    }

    @Test public void v4UpgradePreservesAnchorLegacyNoteAndIdentityAndEnablesEditingHistory() {
        Context ctx = RuntimeEnvironment.getApplication();
        createLegacyProfileDatabase(ctx, 4);
        Reading duplicate = new Reading(0, BASE, 104, "", "METER", 32, BASE);
        try (RecordStore store = new RecordStore(ctx)) {
            assertEquals(6, store.getReadableDatabase().getVersion());
            assertFalse(store.saveMeter(duplicate));
            Reading meter = byId(store, 21);
            assertEquals("旧自定义备注", meter.note);
            assertFalse(meter.noteReviewed);
            assertEquals(7, meter.personId);
            assertEquals(7, onlyDefault(store));
            assertArrayEquals(V4_ANCHOR, store.getMeterAnchor("meter"));
            store.setMeterNote(meter.id, "");
        }
        try (RecordStore store = new RecordStore(ctx)) {
            assertFalse(store.saveMeter(duplicate));
            assertEquals(2, store.list().size());
            Reading meter = byId(store, 21);
            assertTrue(meter.noteReviewed);
            assertEquals("", meter.note);
            assertEquals(BASE, meter.baseTime);
            assertEquals(BASE, meter.measuredAt);
            assertEquals(104, meter.mgDl, 0);
            assertEquals("家人", meter.personName);
            assertEquals("早饭", byId(store, 20).note);
            assertArrayEquals(V4_ANCHOR, store.getMeterAnchor("METER"));
        }
    }

    @Test public void defaultSelectionReassignmentDeletionAndPersistence() {
        Context ctx = RuntimeEnvironment.getApplication();
        Reading incoming = new Reading(0, BASE, 100, "", "METER", 7, BASE);
        long self, family, readerId, forFamily, forSelf;
        try (RecordStore store = new RecordStore(ctx)) {
            self = onlyDefault(store);
            Person initial = store.listPeople().get(0);
            assertEquals("本人", initial.name);
            assertNull(initial.birthDate);
            assertEquals("未填写", initial.sex);
            assertTrue(store.saveMeter(incoming));
            readerId = store.list().get(0).id;
            assertEquals(self, byId(store, readerId).personId);
            family = store.addPerson(" 成员 ", LocalDate.of(1992, 8, 12), "女");
            store.assignPerson(readerId, family);
            assertFalse(store.saveMeter(incoming));
            assertEquals(family, byId(store, readerId).personId);
            assertEquals("成员", byId(store, readerId).personName);
            store.setDefaultPerson(family);
            store.setDefaultPerson(family);
            assertEquals(family, onlyDefault(store));
            forFamily = store.addManual(BASE, 93, "默认");
            forSelf = store.addManual(BASE, 91, "指定", self);
            assertEquals(family, byId(store, forFamily).personId);
            assertEquals(self, byId(store, forSelf).personId);
            store.updatePerson(family, "家人", LocalDate.of(1992, 8, 13), "其他");
            assertEquals("家人", byId(store, readerId).personName);
        }
        try (RecordStore store = new RecordStore(ctx)) {
            Person active = store.listPeople().get(0);
            assertEquals(family, onlyDefault(store));
            assertEquals(LocalDate.of(1992, 8, 13), active.birthDate);
            assertEquals("其他", active.sex);
            assertEquals(family, byId(store, readerId).personId);
            store.assignPerson(forFamily, self);
            assertEquals(self, byId(store, forFamily).personId);
            store.deletePerson(self);
            assertEquals(family, onlyDefault(store));
            assertEquals(1, store.listPeople().size());
            assertEquals(3, store.list().size());
            assertEquals(family, byId(store, forFamily).personId);
            assertEquals(family, byId(store, forSelf).personId);
            assertEquals("指定", byId(store, forSelf).note);
            assertFalse(store.saveMeter(incoming));
        }
    }

    @Test public void freshSchemaStoresIsoDateAndClearingItPersists() {
        Context ctx = RuntimeEnvironment.getApplication();
        LocalDate today = LocalDate.now();
        try (RecordStore store = new RecordStore(ctx)) {
            SQLiteDatabase db = store.getReadableDatabase();
            try (Cursor schema = db.rawQuery("SELECT * FROM people LIMIT 0", null)) {
                assertEquals(-1, schema.getColumnIndex("age"));
                assertTrue(schema.getColumnIndex("birth_date") >= 0);
            }
            long child = store.addPerson("宝宝", today, "未填写");
            store.setDefaultPerson(child);
            assertEquals(today.toString(), DatabaseUtils.stringForQuery(db,
                    "SELECT birth_date FROM people WHERE id=?", new String[]{Long.toString(child)}));
            assertEquals(Integer.valueOf(0), store.listPeople().get(0).ageOn(today));
            store.updatePerson(child, "宝宝", null, "未填写");
        }
        try (RecordStore store = new RecordStore(ctx)) {
            Person child = store.listPeople().get(0);
            assertEquals("宝宝", child.name);
            assertNull(child.birthDate);
            assertNull(child.ageOn(today));
        }
    }

    @Test public void defaultChangeOnlyAppliesToNewMeterRecordsInMixedReport() {
        byte[] oldPacket = {2, 1, 0, (byte) 0xe8, 7, 3, 1, 0, 15, 7, 100, (byte) 0xb0, 0x11};
        byte[] newPacket = oldPacket.clone();
        newPacket[1] = 2; // Next sequence; same meter, next minute.
        newPacket[8] = 16;
        try (RecordStore store = new RecordStore(RuntimeEnvironment.getApplication())) {
            long previous = onlyDefault(store);
            assertTrue(store.saveMeter(GlucoseParser.parse(oldPacket, "GLS")));
            long oldId = store.list().get(0).id;
            long current = store.addPerson("新默认", null, "未填写");
            store.setDefaultPerson(current);
            assertEquals("not retroactive", previous, byId(store, oldId).personId);

            GlucoseParser.Session report = new GlucoseParser.Session("GLS");
            assertFalse(store.saveMeter(report.parse(oldPacket)));
            assertTrue(store.saveMeter(report.parse(newPacket)));
            List<Reading> readings = store.list();
            assertEquals(2, readings.size());
            assertEquals(2, readings.get(0).sequenceNumber);
            assertEquals(current, readings.get(0).personId);
            assertEquals(oldId, readings.get(1).id);
            assertEquals("duplicate retains owner", previous, readings.get(1).personId);
        }
    }

    @Test public void invalidActionsLeaveDefaultAndRecordOwnerIntact() {
        try (RecordStore store = new RecordStore(RuntimeEnvironment.getApplication())) {
            long self = onlyDefault(store);
            long id = store.addManual(BASE, 94, "");
            assertThrows(IllegalArgumentException.class, () -> store.deletePerson(self));
            assertThrows(IllegalArgumentException.class, () -> store.setDefaultPerson(-1));
            assertThrows(IllegalArgumentException.class, () -> store.assignPerson(id, -1));
            assertThrows(IllegalArgumentException.class, () -> store.assignPerson(-1, self));
            assertThrows(IllegalArgumentException.class, () -> store.addManual(BASE, 95, "", -1));
            assertThrows(IllegalArgumentException.class, () -> store.deletePerson(-1));
            assertThrows(IllegalArgumentException.class, () -> store.updatePerson(-1, "x", null, "未填写"));
            assertThrows(IllegalArgumentException.class, () -> store.addPerson("  ", null, "未填写"));
            LocalDate future = LocalDate.now().plusYears(1);
            assertThrows(IllegalArgumentException.class, () -> store.addPerson("x", future, "男"));
            assertThrows(IllegalArgumentException.class, () -> store.updatePerson(self, "x", future, "男"));
            assertEquals(1, store.listPeople().size());
            assertNull(store.listPeople().get(0).birthDate);
            assertThrows(IllegalArgumentException.class, () -> store.updatePerson(self, "x", null, "?"));
            SQLiteDatabase db = store.getWritableDatabase();
            assertThrows(SQLiteConstraintException.class, () -> db.execSQL("UPDATE readings SET person_id=-1"));
            assertThrows(SQLiteConstraintException.class, () -> db.execSQL("UPDATE readings SET person_id=NULL"));
            assertThrows(SQLiteConstraintException.class, () -> db.execSQL("DELETE FROM default_person"));
            assertEquals(1, store.list().size());
            assertEquals(self, onlyDefault(store));
            assertEquals(self, byId(store, id).personId);
            assertEquals("本人", byId(store, id).personName);
        }
    }

    private static long onlyDefault(RecordStore store) {
        List<Person> people = store.listPeople();
        assertEquals(1, people.stream().filter(p -> p.isDefault).count());
        assertTrue(people.get(0).isDefault);
        return people.get(0).id;
    }

    private static Reading byId(RecordStore store, long id) {
        return store.list().stream().filter(r -> r.id == id).findFirst().get();
    }
}
