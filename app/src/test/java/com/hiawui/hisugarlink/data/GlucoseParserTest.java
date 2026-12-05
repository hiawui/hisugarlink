package com.hiawui.hisugarlink.data;

import org.junit.Test;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.TimeZone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;

public final class GlucoseParserTest {
    private static final String DEVICE = "aa:01:02:03:04:ff";
    private static final LocalDateTime BASE = LocalDateTime.of(2024, 3, 1, 0, 15, 7);

    private static byte[] mass() {
        // 0xB067 is 103 * 10^-5 kg/L. The unrelated context flag adds no bytes to 0x2A18.
        return bytes(0x12, 0xfe, 0xca, 0xe8, 0x07, 3, 1, 0, 15, 7, 0x67, 0xb0, 0x11);
    }

    private static byte[] molar() {
        return bytes(0x07, 1, 0, 0xe8, 0x07, 3, 1, 0, 15, 7,
                0xa6, 0xff, 0x37, 0xc0, 0xf2); // -90 min, 55 * 10^-4 mol/L, unspecified site
    }

    @Test public void decodesMassAndMeterIdentity() {
        Reading reading = GlucoseParser.parse(mass(), DEVICE);
        assertEquals(103, reading.mgDl, 0);
        assertEquals(BASE, reading.measuredAt);
        assertFalse(reading.manual);
        assertEquals(0, reading.id);
        assertEquals(0xcafe, reading.sequenceNumber);
        assertEquals("AA:01:02:03:04:FF", reading.deviceId);
    }

    @Test public void convertsMolarConcentrationAndInheritsSignedOffsetWithinReport() {
        GlucoseParser.Session session = new GlucoseParser.Session(DEVICE);
        Reading converted = session.parse(molar());
        assertEquals(99.085745, converted.mgDl, 1e-10);
        assertEquals(LocalDateTime.of(2024, 2, 29, 22, 45, 7), converted.measuredAt);
        assertEquals(converted.measuredAt, session.parse(mass()).measuredAt);
        assertEquals(BASE, GlucoseParser.parse(mass(), DEVICE).measuredAt);
    }

    @Test public void skippedRecordsStillUpdateTheOffset() {
        GlucoseParser.Session session = new GlucoseParser.Session(DEVICE);
        byte[] control = molar();
        control[10] = 45;
        control[11] = 0;
        control[14] = 0x1a;
        assertNull("control solution by type", session.parse(control));
        assertEquals(BASE.plusMinutes(45), session.parse(mass()).measuredAt);
        control[14] = 0x41;
        assertNull("control solution by location", session.parse(control));

        byte[] withoutValue = Arrays.copyOf(molar(), 12);
        withoutValue[0] = 1;
        withoutValue[10] = 0;
        withoutValue[11] = 0;
        assertNull(session.parse(withoutValue));
        assertEquals(BASE, session.parse(mass()).measuredAt);
    }

    @Test public void rejectsSpecialSfloatEncodingsAndNonpositiveValues() {
        for (int raw : new int[] { 0x07fe, 0x07ff, 0x0800, 0x0801, 0x0802, 0xbfff, 0x0000 }) {
            assertNull("invalid SFLOAT " + raw, GlucoseParser.parse(withRaw(mass(), raw), DEVICE));
        }
        assertEquals(204.7, GlucoseParser.parse(withRaw(mass(), 0xa7ff), DEVICE).mgDl, 1e-10);
    }

    @Test public void toleratesReservedFieldsAndRejectsInvalidSensorStatuses() {
        GlucoseParser.Session session = new GlucoseParser.Session(DEVICE);
        byte[] extension = Arrays.copyOf(mass(), 14);
        extension[0] |= 0x20;
        extension[12] = 0x7b;
        assertEquals(103, session.parse(extension).mgDl, 0);

        byte[] status = Arrays.copyOf(mass(), 15);
        status[0] |= 8;
        status[13] = 1;
        assertEquals(103, session.parse(status).mgDl, 0);
        for (int bit = 1; bit <= 11; bit++) {
            status[13] = (byte) (1 << bit);
            status[14] = (byte) ((1 << bit) >>> 8);
            assertNull("invalid sensor status bit " + bit, session.parse(status));
        }
    }

    @Test public void rejectsTruncatedPacketsAndInvalidDates() {
        GlucoseParser.Session session = new GlucoseParser.Session(DEVICE);
        byte[] status = Arrays.copyOf(mass(), 15);
        status[0] |= 8;
        for (int length = 0; length < status.length; length++) {
            assertNull("truncated at " + length, session.parse(Arrays.copyOf(status, length)));
        }
        assertNull(session.parse(null));
        byte[] badDate = mass();
        badDate[5] = 2;
        badDate[6] = 30;
        assertNull("invalid day of month", session.parse(badDate));
        badDate[3] = badDate[4] = 0;
        badDate[5] = badDate[6] = 1;
        assertNull("unknown year", session.parse(badDate));
    }

    @Test public void meterTimeIsIndependentOfTheCurrentPhoneZone() {
        LocalDateTime expected = LocalDateTime.of(2024, 2, 29, 22, 45, 7);
        TimeZone initialZone = TimeZone.getDefault();
        try {
            for (String zone : new String[] { "Pacific/Honolulu", "Asia/Shanghai" }) {
                TimeZone.setDefault(TimeZone.getTimeZone(zone));
                assertEquals(zone, expected, GlucoseParser.parse(molar(), DEVICE).measuredAt);
            }
        } finally {
            TimeZone.setDefault(initialZone);
        }
    }

    private static byte[] bytes(int... values) {
        byte[] packet = new byte[values.length];
        for (int i = 0; i < values.length; i++) packet[i] = (byte) values[i];
        return packet;
    }

    private static byte[] withRaw(byte[] template, int raw) {
        byte[] packet = template.clone();
        packet[10] = (byte) raw;
        packet[11] = (byte) (raw >>> 8);
        return packet;
    }
}
