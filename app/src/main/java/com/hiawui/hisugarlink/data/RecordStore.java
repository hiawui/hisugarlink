package com.hiawui.hisugarlink.data;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.DatabaseUtils;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteException;
import android.database.sqlite.SQLiteOpenHelper;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/** App-private SQLite storage. Dates and timestamps are ISO local values without a zone. */
public final class RecordStore extends SQLiteOpenHelper implements AutoCloseable {
    private static final int VERSION = 6;
    private static final String NOTE_REVIEWED_COLUMN = "note_reviewed INTEGER NOT NULL DEFAULT 0";
    private static final int ANCHOR_LENGTH = 9;
    private static final String V1_COLUMNS = "id, measured_at, mg_dl, note, device_id, sequence_number, base_time";
    private static final String SELECT_READINGS = "SELECT r.id, measured_at, mg_dl, note, "
            + "device_id, sequence_number, base_time, p.id, p.name, r.note_reviewed FROM readings r "
            + "JOIN people p ON p.id=r.person_id";

    public RecordStore(Context context) {
        super(context.getApplicationContext(), "readings.db", null, VERSION);
    }

    @Override public void onConfigure(SQLiteDatabase db) {
        super.onConfigure(db);
        db.setForeignKeyConstraintsEnabled(true);
    }

    @Override public void onCreate(SQLiteDatabase db) {
        createPeople(db);
        createReadings(db);
        createMeterProgress(db);
    }

    private static void createPeople(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE people (id INTEGER PRIMARY KEY AUTOINCREMENT, "
                + "name TEXT NOT NULL CHECK(length(trim(name)) BETWEEN 1 AND 50), "
                + "birth_date TEXT, "
                + "sex TEXT NOT NULL CHECK(sex IN ('未填写','男','女','其他')))");
        db.execSQL("INSERT INTO people(id,name,sex) VALUES (1,'本人','未填写')");
        // One stable row points at the default; no intermediate state with two or no defaults.
        db.execSQL("CREATE TABLE default_person (singleton INTEGER PRIMARY KEY CHECK(singleton=1), "
                + "person_id INTEGER NOT NULL REFERENCES people(id) ON DELETE RESTRICT)");
        db.execSQL("INSERT INTO default_person VALUES (1,1)");
        db.execSQL("CREATE TRIGGER keep_default_person BEFORE DELETE ON default_person BEGIN "
                + "SELECT RAISE(ABORT, 'default profile is required'); END");
    }

    private static void createReadings(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE readings (id INTEGER PRIMARY KEY AUTOINCREMENT, "
                + "measured_at TEXT NOT NULL, mg_dl REAL NOT NULL CHECK(mg_dl > 0), "
                + "note TEXT NOT NULL DEFAULT '', device_id TEXT, sequence_number INTEGER, base_time TEXT, "
                + "person_id INTEGER NOT NULL REFERENCES people(id) ON DELETE RESTRICT, "
                + NOTE_REVIEWED_COLUMN + ", "
                + "CHECK ((device_id IS NULL AND sequence_number IS NULL AND base_time IS NULL) OR "
                + "(device_id IS NOT NULL AND sequence_number IS NOT NULL AND "
                + "sequence_number BETWEEN 0 AND 65535 AND base_time IS NOT NULL)), "
                + "UNIQUE(device_id, sequence_number, base_time) ON CONFLICT IGNORE)");
        db.execSQL("CREATE INDEX readings_by_time ON readings(measured_at DESC, id DESC)");
        createPersonTimeIndex(db);
    }

    private static void createPersonTimeIndex(SQLiteDatabase db) {
        db.execSQL("CREATE INDEX readings_by_person_time ON readings(person_id, measured_at DESC, id DESC)");
    }

    private static void createMeterProgress(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE meter_progress (device_id TEXT PRIMARY KEY NOT NULL, "
                + "anchor BLOB NOT NULL CHECK(typeof(anchor)='blob' AND length(anchor)=" + ANCHOR_LENGTH + "))");
    }

    @Override public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        if (newVersion != VERSION || oldVersion < 1 || oldVersion >= VERSION) {
            throw new IllegalStateException("Missing readings migration from " + oldVersion + " to " + newVersion);
        }
        if (oldVersion == 1) {
            migrateV1Readings(db);
        } else if (oldVersion == 2) {
            // The old age doesn't identify a birthday. Keep the old column untouched and unused.
            db.execSQL("ALTER TABLE people ADD COLUMN birth_date TEXT");
        }
        if (oldVersion < 4) {
            // Legacy readings are not proof of a completed sync; every meter starts without an anchor.
            createMeterProgress(db);
        }
        // The v1 migration already copied its rows into the current readings schema.
        if (oldVersion >= 2 && oldVersion < 5) db.execSQL("ALTER TABLE readings ADD COLUMN " + NOTE_REVIEWED_COLUMN);
        if (oldVersion >= 2) {
            db.execSQL("DROP INDEX readings_by_person");
            createPersonTimeIndex(db);
        }
    }

    private static void migrateV1Readings(SQLiteDatabase db) {
        // SQLiteOpenHelper runs onUpgrade in one transaction. A failed copy rolls back to v1.
        long highWater = DatabaseUtils.longForQuery(db,
                "SELECT coalesce(max(seq),0) FROM sqlite_sequence WHERE name='readings'", null);
        createPeople(db);
        db.execSQL("ALTER TABLE readings RENAME TO readings_v1");
        db.execSQL("DROP INDEX readings_by_time");
        createReadings(db);
        db.execSQL("INSERT OR ABORT INTO readings (" + V1_COLUMNS + ",person_id) SELECT "
                + V1_COLUMNS + ",1 FROM readings_v1");
        db.execSQL("DROP TABLE readings_v1");
        // Retain AUTOINCREMENT history even when the last v1 records had already been deleted.
        db.execSQL("UPDATE sqlite_sequence SET seq=max(seq,?) WHERE name='readings'", new Object[]{highWater});
    }

    private static String normalizedMeterId(String address) {
        if (address == null || address.trim().isEmpty()) throw new IllegalArgumentException("Missing meter identifier");
        return address.trim().toUpperCase(Locale.ROOT);
    }

    /** Last completed sync: raw little-endian sequence followed by the seven base-time bytes, or null. */
    public byte[] getMeterAnchor(String address) {
        String[] key = {normalizedMeterId(address)};
        try (Cursor row = getReadableDatabase().rawQuery("SELECT anchor FROM meter_progress WHERE device_id=?", key)) {
            return row.moveToFirst() ? row.getBlob(0) : null;
        }
    }

    /** Atomically replaces this meter's anchor, or clears it when null. Storage errors propagate. */
    public void setMeterAnchor(String address, byte[] anchor) {
        String deviceId = normalizedMeterId(address);
        if (anchor != null && anchor.length != ANCHOR_LENGTH) throw new IllegalArgumentException("Expected 9 anchor bytes");
        SQLiteDatabase db = getWritableDatabase();
        if (anchor == null) {
            String[] key = {deviceId};
            db.beginTransaction();
            try {
                if (db.delete("meter_progress", "device_id=?", key) == 0 && DatabaseUtils.longForQuery(db,
                        "SELECT count(*) FROM meter_progress WHERE device_id=?", key) != 0) {
                    throw new SQLiteException("Meter progress was not cleared");
                }
                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }
        } else {
            ContentValues values = new ContentValues();
            values.put("device_id", deviceId);
            values.put("anchor", anchor);
            if (db.replaceOrThrow("meter_progress", null, values) == -1) {
                throw new SQLiteException("Meter progress was not written");
            }
        }
    }

    /** Insert once, including across concurrent imports. Returns false for an existing meter record. */
    public boolean saveMeter(Reading reading) {
        if (reading == null || reading.manual) throw new IllegalArgumentException("Expected a meter record");
        ContentValues values = new ContentValues();
        values.put("device_id", reading.deviceId);
        values.put("sequence_number", reading.sequenceNumber);
        values.put("base_time", reading.baseTime.toString());
        values.put("measured_at", reading.measuredAt.toString());
        values.put("mg_dl", reading.mgDl);
        return insertReading(values, null) != -1;
    }

    /** Explicitly save (or clear) just this meter reading's note. Never edits a manual entry. */
    public void setMeterNote(long readingId, String note) {
        if (note == null || note.length() > 500) throw new IllegalArgumentException("备注须为不超过 500 个字符的文本");
        ContentValues values = new ContentValues();
        values.put("note", note);
        values.put("note_reviewed", 1);
        if (getWritableDatabase().update("readings", values, "id=? AND device_id IS NOT NULL", idArg(readingId)) != 1) {
            throw new IllegalArgumentException("备注未保存：未更新到对应的仪表记录");
        }
    }

    public long addManual(LocalDateTime measuredAt, double mgDl, String note) {
        return insertReading(manualValues(measuredAt, mgDl, note), null);
    }

    public long addManual(LocalDateTime measuredAt, double mgDl, String note, long personId) {
        return insertReading(manualValues(measuredAt, mgDl, note), personId);
    }

    private static ContentValues manualValues(LocalDateTime measuredAt, double mgDl, String note) {
        if (measuredAt == null || measuredAt.getYear() < 1 || measuredAt.getYear() > 9999) {
            throw new IllegalArgumentException("Invalid local measurement time");
        }
        if (!Double.isFinite(mgDl) || mgDl <= 0) throw new IllegalArgumentException("Invalid glucose value");
        ContentValues values = new ContentValues();
        values.put("measured_at", measuredAt.toString());
        values.put("mg_dl", mgDl);
        values.put("note", note == null ? "" : note);
        return values;
    }

    private long insertReading(ContentValues values, Long personId) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            if (personId != null) requirePerson(db, personId);
            values.put("person_id", personId == null ? defaultId(db) : personId);
            long id = db.insertOrThrow("readings", null, values);
            if (id == -1) {
                // Only the identity constraint is allowed to ignore an insert. Verify that the
                // row exists under this write lock before treating a no-op as a duplicate.
                if (!values.containsKey("device_id") || DatabaseUtils.longForQuery(db,
                        "SELECT count(*) FROM readings WHERE device_id=? AND sequence_number=? AND base_time=?",
                        new String[]{values.getAsString("device_id"), values.getAsString("sequence_number"),
                                values.getAsString("base_time")}) != 1) {
                    throw new SQLiteException("Reading was not inserted");
                }
            }
            db.setTransactionSuccessful();
            return id;
        } finally {
            db.endTransaction();
        }
    }

    /** Newest user-facing time first. A later insertion breaks ties. */
    public List<Reading> list() {
        return queryReadings(0, null, 0);
    }

    public Reading getReading(long id) {
        List<Reading> rows = readRows(SELECT_READINGS + " WHERE r.id=?", idArg(id));
        if (rows.isEmpty()) throw new IllegalArgumentException("记录不存在");
        return rows.get(0);
    }

    /** Zero selects all people. Pass the last returned reading as the exclusive bound, or null to start. */
    public List<Reading> listPage(long personId, Reading before, int limit) {
        if (personId < 0 || limit < 1) throw new IllegalArgumentException("Invalid person or page size");
        if (before != null && before.measuredAtKey == null) throw new IllegalArgumentException("Expected a stored reading");
        return queryReadings(personId, before, limit);
    }

    /** Complete history for a single person, in the same order as the journal. */
    public List<Reading> listForPerson(long personId) {
        if (personId < 1) throw new IllegalArgumentException("Expected a person ID");
        return queryReadings(personId, null, 0);
    }

    public static final class ChartWindow {
        /** Local wall-clock seconds on a UTC scale; end and bufferEnd are exclusive. */
        public final long end, minEnd, maxEnd, bufferStart, bufferEnd;
        public final boolean hasHistory;
        public final List<Reading> points;

        private ChartWindow(long end, long minEnd, long maxEnd, long bufferStart, long bufferEnd,
                            boolean hasHistory, List<Reading> points) {
            this.end = end;
            this.minEnd = minEnd;
            this.maxEnd = maxEnd;
            this.bufferStart = bufferStart;
            this.bufferEnd = bufferEnd;
            this.hasHistory = hasHistory;
            this.points = Collections.unmodifiableList(points);
        }
    }

    /** A 7- or 30-day viewport plus up to one viewport of buffered readings on either side. */
    public ChartWindow chartWindow(long personId, int days, Long requestedEnd) {
        if (personId < 1 || (days != 7 && days != 30)) throw new IllegalArgumentException("Invalid person or chart span");
        long span = days * 86_400L;
        String owner = Long.toString(personId);
        LocalDate first, last;
        // Separate indexed seeks; combining MIN and MAX in a single aggregate would scan the history.
        String bounds = "SELECT (SELECT measured_at FROM readings WHERE person_id=? ORDER BY measured_at LIMIT 1),"
                + " (SELECT measured_at FROM readings WHERE person_id=? ORDER BY measured_at DESC LIMIT 1)";
        try (Cursor row = getReadableDatabase().rawQuery(bounds, new String[]{owner, owner})) {
            row.moveToFirst();
            if (row.isNull(0)) {
                long end = LocalDate.now().plusDays(1).atStartOfDay().toEpochSecond(ZoneOffset.UTC);
                return new ChartWindow(end, end, end, end - span, end, false, Collections.emptyList());
            }
            first = LocalDateTime.parse(row.getString(0)).toLocalDate();
            last = LocalDateTime.parse(row.getString(1)).toLocalDate();
        }
        long maxEnd = last.plusDays(1).atStartOfDay().toEpochSecond(ZoneOffset.UTC);
        long minEnd = Math.min(maxEnd, first.atStartOfDay().toEpochSecond(ZoneOffset.UTC) + span);
        long end = requestedEnd == null ? maxEnd : Math.max(minEnd, Math.min(maxEnd, requestedEnd));
        long bufferStart = Math.max(minEnd - span, end - 2 * span);
        long bufferEnd = Math.min(maxEnd, end + span);
        List<Reading> points = readRows(SELECT_READINGS + " WHERE r.person_id=? AND r.measured_at>=?"
                        + " AND r.measured_at<? ORDER BY r.measured_at ASC, r.id ASC",
                new String[]{owner, chartTimeKey(bufferStart), chartTimeKey(bufferEnd)});
        return new ChartWindow(end, minEnd, maxEnd, bufferStart, bufferEnd, true, points);
    }

    private static String chartTimeKey(long second) {
        LocalDateTime time = LocalDateTime.ofEpochSecond(second, 0, ZoneOffset.UTC);
        // +10000 sorts before four-digit years. Use the successor of the last legal date prefix.
        if (time.getYear() > 9999) return "9999-12-31U";
        // Match the storage key: exact minutes omit :00 and precede all fractions of that second.
        return time.toString();
    }

    private List<Reading> queryReadings(long personId, Reading before, int limit) {
        StringBuilder sql = new StringBuilder(SELECT_READINGS);
        List<String> args = new ArrayList<>();
        if (personId != 0) {
            sql.append(" WHERE r.person_id=?");
            args.add(Long.toString(personId));
        }
        if (before != null) {
            sql.append(personId == 0 ? " WHERE " : " AND ");
            sql.append("(r.measured_at, r.id) < (?, ?)");
            args.add(before.measuredAtKey);
            args.add(Long.toString(before.id));
        }
        sql.append(" ORDER BY r.measured_at DESC, r.id DESC");
        if (limit != 0) {
            sql.append(" LIMIT ?");
            args.add(Integer.toString(limit));
        }
        return readRows(sql.toString(), args.toArray(new String[0]));
    }

    private List<Reading> readRows(String sql, String[] args) {
        List<Reading> readings = new ArrayList<>();
        try (Cursor rows = getReadableDatabase().rawQuery(sql, args)) {
            while (rows.moveToNext()) {
                readings.add(new Reading(rows.getLong(0), rows.getString(1),
                        rows.getDouble(2), rows.getString(3), rows.getString(4),
                        rows.isNull(5) ? -1 : rows.getInt(5),
                        rows.isNull(6) ? null : LocalDateTime.parse(rows.getString(6)), rows.getLong(7),
                        rows.getString(8), rows.getInt(9) != 0));
            }
        }
        return readings;
    }

    public boolean deleteManual(long id) {
        return getWritableDatabase().delete("readings", "id = ? AND device_id IS NULL",
                new String[] { Long.toString(id) }) == 1;
    }

    public List<Person> listPeople() {
        List<Person> people = new ArrayList<>();
        try (Cursor rows = getReadableDatabase().rawQuery("SELECT p.id, name, birth_date, sex, "
                + "p.id=d.person_id AS is_default FROM people p CROSS JOIN default_person d "
                + "ORDER BY is_default DESC, p.id", null)) {
            while (rows.moveToNext()) {
                LocalDate birthDate = rows.isNull(2) ? null : LocalDate.parse(rows.getString(2));
                people.add(new Person(rows.getLong(0), rows.getString(1), birthDate, rows.getString(3),
                        rows.getInt(4) != 0));
            }
        }
        return people;
    }

    public long addPerson(String name, LocalDate birthDate, String sex) {
        return getWritableDatabase().insertOrThrow("people", null, personValues(name, birthDate, sex));
    }

    public void updatePerson(long id, String name, LocalDate birthDate, String sex) {
        if (getWritableDatabase().update("people", personValues(name, birthDate, sex), "id=?", idArg(id)) != 1) {
            throw new IllegalArgumentException("用户不存在");
        }
    }

    public void setDefaultPerson(long id) {
        ContentValues values = new ContentValues();
        values.put("person_id", id);
        if (getWritableDatabase().update("default_person", values,
                "singleton=1 AND EXISTS (SELECT 1 FROM people WHERE id=?)", idArg(id)) != 1) {
            throw new IllegalArgumentException("用户不存在");
        }
    }

    public void assignPerson(long readingId, long personId) {
        ContentValues values = new ContentValues();
        values.put("person_id", personId);
        if (getWritableDatabase().update("readings", values, "id=? AND EXISTS (SELECT 1 FROM people WHERE id=?)",
                new String[] {Long.toString(readingId), Long.toString(personId)}) != 1) {
            throw new IllegalArgumentException("记录或用户不存在");
        }
    }

    public void deletePerson(long id) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            long defaultId = defaultId(db);
            if (id == defaultId) throw new IllegalArgumentException("无法删除默认用户");
            ContentValues values = new ContentValues();
            values.put("person_id", defaultId);
            db.update("readings", values, "person_id=?", idArg(id));
            if (db.delete("people", "id=?", idArg(id)) != 1) throw new IllegalArgumentException("用户不存在");
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    private static String[] idArg(long id) { return new String[] { Long.toString(id) }; }

    private static long defaultId(SQLiteDatabase db) {
        return DatabaseUtils.longForQuery(db, "SELECT person_id FROM default_person WHERE singleton=1", null);
    }

    private static void requirePerson(SQLiteDatabase db, long id) {
        if (DatabaseUtils.longForQuery(db, "SELECT count(*) FROM people WHERE id=?", idArg(id)) != 1) {
            throw new IllegalArgumentException("用户不存在");
        }
    }

    private static ContentValues personValues(String name, LocalDate birthDate, String sex) {
        String trimmed = name == null ? "" : name.trim();
        if (trimmed.isEmpty() || trimmed.length() > 50) throw new IllegalArgumentException("姓名需为 1–50 个字符");
        if (birthDate != null && birthDate.isAfter(LocalDate.now())) throw new IllegalArgumentException("出生日期不能晚于今天");
        if (!("未填写".equals(sex) || "男".equals(sex) || "女".equals(sex) || "其他".equals(sex))) {
            throw new IllegalArgumentException("无效的性别");
        }
        ContentValues values = new ContentValues();
        values.put("name", trimmed);
        values.put("birth_date", birthDate == null ? null : birthDate.toString());
        values.put("sex", sex);
        return values;
    }
}
