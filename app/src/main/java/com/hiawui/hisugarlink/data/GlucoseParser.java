package com.hiawui.hisugarlink.data;

import java.time.DateTimeException;
import java.time.LocalDateTime;
import java.util.Locale;

/** Decoder for the Bluetooth Glucose Measurement characteristic (0x2A18). */
public final class GlucoseParser {
    private GlucoseParser() {}

    /** Decode an isolated record, assuming the default zero offset if it is omitted. */
    public static Reading parse(byte[] packet, String deviceId) {
        return new Session(deviceId).parse(packet);
    }

    /** Use one instance per RACP report. Feed notifications in their original order. */
    public static final class Session {
        private final String deviceId;
        private int offsetMinutes;

        public Session(String deviceId) {
            if (deviceId == null || deviceId.trim().isEmpty()) {
                throw new IllegalArgumentException("A stable meter identifier is required");
            }
            this.deviceId = deviceId.trim().toUpperCase(Locale.ROOT);
        }

        /** Returns null for incomplete, invalid and non-patient measurements. */
        public Reading parse(byte[] packet) {
            if (packet == null || packet.length < 10) return null;
            int flags = packet[0] & 0xff;
            boolean hasOffset = (flags & 0x01) != 0;
            boolean hasValue = (flags & 0x02) != 0;
            boolean molar = (flags & 0x04) != 0;
            boolean hasStatus = (flags & 0x08) != 0;
            int valueIndex = hasOffset ? 12 : 10;
            int expectedLength = valueIndex + (hasValue ? 3 : 0) + (hasStatus ? 2 : 0);
            if (packet.length < expectedLength) return null;

            // GLS 3.1.1.4 allows subsequent records to omit an unchanged offset. Even a
            // control-solution record or one without concentration can announce a new offset.
            if (hasOffset) offsetMinutes = (short) uint16(packet, 10);
            if (!hasValue) return null;
            if (hasStatus && (uint16(packet, valueIndex + 3) & 0x0ffe) != 0) {
                // Bits 1-11 concern the sample, measurement or timestamp. Bit 0 is low battery.
                return null;
            }

            int sample = packet[valueIndex + 2] & 0xff;
            int type = sample & 0x0f;
            int location = sample >>> 4;
            // GLP 4.4 requires collectors to process known fields when other fields are RFU.
            if (type == 10 || location == 4) return null;

            double mgDl = concentrationMgDl(uint16(packet, valueIndex), molar);
            if (!(mgDl > 0)) return null;
            int year = uint16(packet, 3);
            if (year < 1582 || year > 9999) return null;
            try {
                LocalDateTime base = LocalDateTime.of(year, packet[5] & 0xff, packet[6] & 0xff,
                        packet[7] & 0xff, packet[8] & 0xff, packet[9] & 0xff);
                LocalDateTime measuredAt = base.plusMinutes(offsetMinutes);
                if (measuredAt.getYear() < 1 || measuredAt.getYear() > 9999) return null;
                return new Reading(0, measuredAt, mgDl, "", deviceId, uint16(packet, 1), base);
            } catch (DateTimeException ex) {
                return null;
            }
        }
    }

    private static int uint16(byte[] bytes, int index) {
        return (bytes[index] & 0xff) | ((bytes[index + 1] & 0xff) << 8);
    }

    private static double concentrationMgDl(int raw, boolean molar) {
        // IEEE 11073 SFLOAT reserves these five complete encodings (exponent zero).
        if (raw >= 0x07fe && raw <= 0x0802) return Double.NaN;
        int mantissa = (raw << 20) >> 20;
        int exponent = ((short) raw) >> 12;
        // Move the decimal exponent directly from kg/L to mg/dL or from mol/L to mmol/L.
        double value = mantissa * Math.pow(10, exponent + (molar ? 3 : 5));
        return molar ? value * Reading.MG_DL_PER_MMOL_L : value;
    }
}
