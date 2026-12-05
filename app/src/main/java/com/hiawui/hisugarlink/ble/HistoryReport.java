package com.hiawui.hisugarlink.ble;

import com.hiawui.hisugarlink.data.GlucoseParser;
import com.hiawui.hisugarlink.data.Reading;

import java.time.DateTimeException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Exactly one RACP Report Stored Records procedure. A fallback always gets a fresh instance. */
final class HistoryReport {
    enum Action { WAIT, COMPLETE, RETRY_ALL, FAIL }

    private final GlucoseParser.Session parser;
    private final byte[] anchor;
    // Only the filtered report needs buffering: later notifications can invalidate the filter.
    // Strictly increasing uint16 sequence numbers also bound the size of this list.
    private final List<Reading> pending = new ArrayList<>();
    private boolean receivedMeasurement, badIdentity, unordered, writeAccepted;
    private int responseCode = -1;
    private byte[] last;
    private int count, skipped;
    private String error;

    HistoryReport(String address, byte[] savedAnchor) {
        parser = new GlucoseParser.Session(address);
        anchor = savedAnchor != null && savedAnchor.length == 9 && validBaseTime(savedAnchor, 2)
                ? savedAnchor.clone() : null;
    }

    boolean incremental() { return anchor != null; }
    int count() { return count; }
    int skipped() { return skipped; }
    String error() { return error; }

    byte[] request() {
        // Inclusive >=, not > or sequence+1: validate the meter generation, even at 0xffff.
        return incremental() ? new byte[]{1, 3, 1, anchor[0], anchor[1]} : new byte[]{1, 1};
    }

    /** Full reports stream valid readings. Filtered reports release nothing before COMPLETE. */
    Reading measurement(byte[] packet) {
        boolean first = !receivedMeasurement;
        receivedMeasurement = true;
        if (responseCode >= 0 || !validPacket(packet)) badIdentity = true;
        if (badIdentity) return null;
        byte[] identity = Arrays.copyOfRange(packet, 1, 10); // seq LE + seven unadjusted base-time bytes
        if (incremental() && first && !Arrays.equals(anchor, identity)) {
            badIdentity = true;
            return null;
        }
        if (last != null && u16(identity, 0) <= u16(last, 0)) unordered = true;
        if (incremental() && unordered) return null;
        last = identity;
        Reading reading = parser.parse(packet); // An anchor (even control solution) may set the time offset.
        if (incremental() && first) return null;
        if (reading == null) skipped++;
        else {
            count++;
            if (incremental()) pending.add(reading);
            else return reading;
        }
        return null;
    }

    private static boolean validPacket(byte[] packet) {
        if (packet == null || packet.length < 10) return false;
        int flags = packet[0] & 0xff;
        int required = 10 + ((flags & 1) != 0 ? 2 : 0) + ((flags & 2) != 0 ? 3 : 0)
                + ((flags & 8) != 0 ? 2 : 0);
        // Extensions with RFU flags do not invalidate the known fields.
        return packet.length >= required && (packet.length == required || (flags & 0xe0) != 0)
                && validBaseTime(packet, 3);
    }

    private static boolean validBaseTime(byte[] value, int i) {
        int year = u16(value, i);
        if (year < 1582 || year > 9999) return false;
        try {
            LocalDateTime.of(year, value[i+2] & 255, value[i+3] & 255,
                    value[i+4] & 255, value[i+5] & 255, value[i+6] & 255);
            return true;
        } catch (DateTimeException invalid) {
            return false;
        }
    }

    private static int u16(byte[] value, int i) { return (value[i] & 255) | (value[i+1] & 255) << 8; }

    Action writeAccepted() {
        writeAccepted = true;
        return resolve();
    }

    /** ATT Request Not Supported: no procedure was started, so no final indication is due. */
    Action writeNotSupported() {
        if (incremental() && !writeAccepted && !receivedMeasurement && responseCode < 0) return Action.RETRY_ALL;
        return fail("仪器不支持历史读取请求，或蓝牙写入响应与历史数据不一致");
    }

    Action indication(byte[] packet) {
        if (packet == null || packet.length != 4 || packet[0] != 6 || packet[1] != 0
                || packet[2] != 1 || responseCode >= 0) {
            return fail("仪器返回了无法识别的历史记录响应");
        }
        responseCode = packet[3] & 255;
        return resolve();
    }

    private Action resolve() {
        // Android can dispatch the final indication before the characteristic-write callback.
        if (!writeAccepted || responseCode < 0) return Action.WAIT;
        switch (responseCode) {
            case 1: // Success
                if (incremental() && (!receivedMeasurement || badIdentity || unordered)) return Action.RETRY_ALL;
                if (badIdentity) return fail("仪器返回了不完整或日期无效的测量，未更新同步进度");
                return Action.COMPLETE;
            case 6: // No records found
                if (incremental()) return Action.RETRY_ALL;
                if (!receivedMeasurement) return Action.COMPLETE;
                return fail("历史读取响应与收到的测量数量不一致，未更新同步进度");
            case 2: case 3: case 4: case 5: case 9: // Unsupported/invalid opcode, operator or operand
                if (incremental()) return Action.RETRY_ALL;
                break;
            default: // Includes abort unsuccessful and procedure not completed; never mask interruption.
                break;
        }
        return fail("血糖仪未能完成历史读取（RACP " + responseCode + "），请唤醒仪器后重试");
    }

    private Action fail(String message) {
        error = message;
        return Action.FAIL;
    }

    // Only consume these on COMPLETE. A wrapped/unordered full report can import valid records
    // but cannot safely advertise a new high-water mark. Empty full reports also clear progress.
    byte[] nextAnchor() { return last == null || unordered || badIdentity ? null : last.clone(); }
    Iterable<Reading> pendingReadings() { return pending; }
}
