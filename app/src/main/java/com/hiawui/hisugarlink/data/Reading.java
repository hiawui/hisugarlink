package com.hiawui.hisugarlink.data;

import java.time.LocalDateTime;

/** A glucose value in mg/dL and the local date and time shown on the meter or entered by the user. */
public final class Reading {
    public static final double MG_DL_PER_MMOL_L = 18.01559;

    public final long id;
    public final LocalDateTime measuredAt;
    // The exact SQLite TEXT sort key, including any legacy timestamp formatting; null before import.
    final String measuredAtKey;
    public final double mgDl;
    public final boolean manual;
    public final String note;
    /** True after explicitly saving a meter note, even when the saved text is empty. */
    public final boolean noteReviewed;
    /** Null for manual entries. */
    public final String deviceId;
    /** -1 for manual entries, otherwise an unsigned 16-bit sequence number. */
    public final int sequenceNumber;
    /** Set on persisted readings; 0/null on packets prior to import. */
    public final long personId;
    public final String personName;

    // The meter's underlying clock, before the user-facing offset. Part of the record identity.
    final LocalDateTime baseTime;

    Reading(long id, LocalDateTime measuredAt, double mgDl, String note, String deviceId,
            int sequenceNumber, LocalDateTime baseTime) {
        this(id, measuredAt, mgDl, note, deviceId, sequenceNumber, baseTime, 0, null, false, null);
    }

    Reading(long id, String measuredAtKey, double mgDl, String note, String deviceId,
            int sequenceNumber, LocalDateTime baseTime, long personId, String personName, boolean noteReviewed) {
        this(id, LocalDateTime.parse(measuredAtKey), mgDl, note, deviceId, sequenceNumber, baseTime,
                personId, personName, noteReviewed, measuredAtKey);
    }

    private Reading(long id, LocalDateTime measuredAt, double mgDl, String note, String deviceId,
            int sequenceNumber, LocalDateTime baseTime, long personId, String personName, boolean noteReviewed,
            String measuredAtKey) {
        this.id = id;
        this.measuredAt = measuredAt;
        this.measuredAtKey = measuredAtKey;
        this.mgDl = mgDl;
        this.note = note;
        this.noteReviewed = noteReviewed;
        this.deviceId = deviceId;
        this.manual = deviceId == null;
        this.sequenceNumber = sequenceNumber;
        this.baseTime = baseTime;
        this.personId = personId;
        this.personName = personName;
    }
}
