package com.hiawui.hisugarlink.ble;

import com.hiawui.hisugarlink.data.Reading;
import org.junit.Test;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Iterator;

import static com.hiawui.hisugarlink.ble.HistoryReport.Action.*;
import static org.junit.Assert.*;

public final class HistoryReportTest {
    private static final String METER = "AA:BB:CC:DD:EE:FF";

    private static byte[] record(int sequence) {
        return new byte[]{2, (byte) sequence, (byte) (sequence >>> 8), (byte) 0xe8, 7, 2, 29,
                14, 3, 12, 100, (byte) 0xb0, 0x11};
    }

    private static byte[] identity(byte[] packet) { return Arrays.copyOfRange(packet, 1, 10); }
    private static byte[] response(int code) { return new byte[]{6, 0, 1, (byte) code}; }
    private static HistoryReport full() { return new HistoryReport(METER, null); }
    private static HistoryReport resuming(int seq) { return new HistoryReport(METER, identity(record(seq))); }

    @Test public void fullStreamsValuesAndAnchorsEvenOnControlSolution() {
        HistoryReport full = full();
        assertArrayEquals(new byte[]{1, 1}, full.request());
        assertFalse(full.incremental());
        assertEquals(WAIT, full.writeAccepted());
        assertEquals(42, full.measurement(record(42)).sequenceNumber);
        byte[] control = record(45);
        control[12] = 0x1a;
        assertNull(full.measurement(control));
        assertEquals(COMPLETE, full.indication(response(1)));
        assertEquals(1, full.count());
        assertEquals(1, full.skipped());
        assertArrayEquals(identity(control), full.nextAnchor());
    }

    @Test public void resetCatchesUpToOldSequenceButBaseTimeIsDifferent() {
        HistoryReport filtered = resuming(42);
        byte[] reused = record(42);
        reused[5] = 3; // Same sequence, different base date.
        assertNull(filtered.measurement(reused));
        assertNull(filtered.measurement(record(43)));
        assertEquals(0, filtered.count());
        assertEquals(0, filtered.skipped());
        // Final indication BEFORE write callback: do not start fallback while GATT is busy.
        assertEquals(WAIT, filtered.indication(response(1)));
        assertEquals(RETRY_ALL, filtered.writeAccepted());
        HistoryReport fresh = full();
        assertEquals(1, fresh.measurement(record(1)).sequenceNumber); // would be missed by seq>=42
        assertEquals(42, fresh.measurement(reused).sequenceNumber);
        assertEquals(WAIT, fresh.writeAccepted());
        assertEquals(COMPLETE, fresh.indication(response(1)));
        assertEquals(2, fresh.count());
        assertArrayEquals(identity(reused), fresh.nextAnchor());
    }

    @Test public void maximumSequenceIsInclusiveAndMatchAloneIsNoNewData() {
        HistoryReport report = resuming(65535);
        assertArrayEquals(new byte[]{1, 3, 1, -1, -1}, report.request());
        assertTrue(report.incremental());
        assertEquals(WAIT, report.writeAccepted());
        assertNull(report.measurement(record(65535)));
        assertEquals(COMPLETE, report.indication(response(1)));
        assertArrayEquals(identity(record(65535)), report.nextAnchor());
        assertEquals(0, report.count());
        assertEquals(0, report.skipped());
        assertFalse(report.pendingReadings().iterator().hasNext());
    }

    @Test public void matchingControlAnchorRestoresOffsetWithoutCountingIt() {
        byte[] control = Arrays.copyOf(record(0x1234), 15);
        control[0] = 3;
        control[10] = -60; control[11] = -1; // offset = -60 min
        control[12] = 100; control[13] = (byte) 0xb0; control[14] = 0x1a;
        HistoryReport report = new HistoryReport(METER, identity(control));
        assertArrayEquals(new byte[]{1, 3, 1, 0x34, 0x12}, report.request());
        assertNull(report.measurement(control));
        assertNull(report.measurement(record(0x1240))); // valid gaps, but no streaming before success
        assertEquals(WAIT, report.writeAccepted());
        assertEquals(COMPLETE, report.indication(response(1)));
        Iterator<Reading> values = report.pendingReadings().iterator();
        Reading value = values.next();
        assertEquals(0x1240, value.sequenceNumber);
        assertEquals(LocalDateTime.of(2024, 2, 29, 13, 3, 12), value.measuredAt);
        assertFalse(values.hasNext());
        assertEquals(0, report.skipped());
        assertEquals(1, report.count());
        assertArrayEquals(identity(record(0x1240)), report.nextAnchor());
    }

    @Test public void lateDisorderOrDuplicateInvalidatesEvenPreviouslyMatchedPrefix() {
        for (int late : new int[]{0, 65534, 65535}) {
            HistoryReport report = resuming(65534);
            assertEquals(WAIT, report.writeAccepted());
            assertNull(report.measurement(record(65534)));
            assertNull(report.measurement(record(65535)));
            assertNull(report.measurement(record(late)));
            assertEquals(RETRY_ALL, report.indication(response(1)));
            assertNull(report.nextAnchor());
        }
        HistoryReport report = full();
        assertNotNull(report.measurement(record(65535)));
        assertNotNull(report.measurement(record(0)));
        assertEquals(WAIT, report.indication(response(1)));
        assertEquals(COMPLETE, report.writeAccepted());
        assertNull(report.nextAnchor()); // import but never checkpoint a wrapped full history
    }

    @Test public void emptyFilterRetriesAndEmptyFullClearsAnchor() {
        for (int code : new int[]{1, 6}) {
            HistoryReport filtered = resuming(21);
            assertEquals(WAIT, filtered.writeAccepted());
            assertEquals(RETRY_ALL, filtered.indication(response(code)));
            HistoryReport full = full();
            assertEquals(WAIT, full.writeAccepted());
            assertEquals(COMPLETE, full.indication(response(code)));
            assertNull(full.nextAnchor());
        }
    }

    @Test public void retryOnlyExplicitFilterRejectionNotProcedureOrTransportFailure() {
        for (int code : new int[]{2, 3, 4, 5, 9}) {
            HistoryReport filtered = resuming(20);
            assertEquals(WAIT, filtered.indication(response(code)));
            assertEquals(RETRY_ALL, filtered.writeAccepted());
            HistoryReport full = full();
            assertEquals(WAIT, full.writeAccepted());
            assertEquals(FAIL, full.indication(response(code)));
        }
        for (int code : new int[]{7, 8, 255}) {
            HistoryReport report = resuming(20);
            assertNull(report.measurement(record(21))); // mismatch must not mask this failure
            assertEquals(WAIT, report.writeAccepted());
            assertEquals(FAIL, report.indication(response(code)));
        }
        assertEquals(RETRY_ALL, resuming(20).writeNotSupported());
        assertEquals(FAIL, full().writeNotSupported());
        HistoryReport inconsistent = resuming(20);
        assertNull(inconsistent.measurement(record(20)));
        assertEquals(FAIL, inconsistent.writeNotSupported()); // data arrived: unsafe to send another request
        assertEquals(FAIL, resuming(20).indication(new byte[]{6, 0, 2, 4})); // wrong request opcode
    }

    @Test public void neverCheckpointPastMalformedPacketEvenForControlOrMissingValue() {
        byte[] truncated = Arrays.copyOf(record(2), 11);
        byte[] missingStatus = record(2); missingStatus[0] |= 8;
        byte[] invalidDate = record(2); invalidDate[6] = 30; invalidDate[12] = 0x1a;
        byte[] missingValue = Arrays.copyOf(record(2), 10); missingValue[0] = 0; missingValue[7] = 24;
        for (byte[] bad : new byte[][]{truncated, missingStatus, invalidDate, missingValue, null}) {
            HistoryReport filtered = resuming(1);
            filtered.measurement(record(1));
            filtered.measurement(bad);
            assertNull(filtered.measurement(record(3)));
            assertEquals(WAIT, filtered.writeAccepted());
            assertEquals(RETRY_ALL, filtered.indication(response(1)));
            HistoryReport full = full();
            assertNotNull(full.measurement(record(1)));
            assertNull(full.measurement(bad));
            assertNull(full.measurement(record(3)));
            assertEquals(WAIT, full.writeAccepted());
            assertEquals(FAIL, full.indication(response(1)));
            assertNull(full.nextAnchor());
        }
        assertFalse(new HistoryReport(METER, identity(invalidDate)).incremental());
        assertFalse(new HistoryReport(METER, new byte[8]).incremental());
    }
}
