package com.hiawui.hisugarlink;

import com.hiawui.hisugarlink.data.GlucoseParser;
import com.hiawui.hisugarlink.data.Reading;
import com.hiawui.hisugarlink.data.RecordStore;
import java.util.Arrays;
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
public final class MeterBatchTest {
    @Test public void partialTransferOrFailedSaveNeverAdvancesProgress() {
        String device = "METER";
        byte[] p = {2, 1, 0, (byte)0xe9, 7, 1, 2, 8, 0, 0, 95, (byte)0xb0, 0x11};
        byte[] previous = Arrays.copyOfRange(p, 1, 10);
        p[1] = 2;
        Reading newReading = GlucoseParser.parse(p, device);
        byte[] next = Arrays.copyOfRange(p, 1, 10);
        try (RecordStore db = new RecordStore(RuntimeEnvironment.getApplication())) {
            db.setMeterAnchor(device, previous);
            MeterPage.Batch interrupted = new MeterPage.Batch();
            interrupted.save(db, newReading);
            assertFalse(interrupted.commitProgress(db, device, false, next));
            assertArrayEquals(previous, db.getMeterAnchor(device));

            db.getWritableDatabase().execSQL("CREATE TRIGGER fail_write BEFORE INSERT ON readings BEGIN SELECT RAISE(ABORT, 'test failure'); END");
            MeterPage.Batch failed = new MeterPage.Batch();
            failed.save(db, newReading);
            assertEquals(1, failed.failed);
            assertFalse(failed.commitProgress(db, device, true, next));
            assertArrayEquals(previous, db.getMeterAnchor(device));

            db.getWritableDatabase().execSQL("DROP TRIGGER fail_write");
            MeterPage.Batch retry = new MeterPage.Batch();
            retry.save(db, newReading);
            assertEquals(1, retry.existing);
            assertTrue(retry.commitProgress(db, device, true, next));
            assertArrayEquals(next, db.getMeterAnchor(device));
            assertEquals(1, db.list().size());
        }
    }
}
