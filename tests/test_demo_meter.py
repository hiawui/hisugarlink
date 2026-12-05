"""Offline GATT replay tests. Use the Python dependencies declared in demo_meter.py."""

import io
import struct
import unittest
from contextlib import redirect_stdout
from datetime import date
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest.mock import AsyncMock, Mock, patch

from scripts import demo_meter as meter


class RadioIdentityTest(unittest.IsolatedAsyncioTestCase):
    async def test_reuse_only_if_registered_avd_matches_the_requested_path(self):
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / meter.ini_file_name(0)).write_text("http.port=12345\ngrpc.port=12346\n")
            ours = root / "ours" / (meter.DEMO_AVD + ".ini")
            other = root / "other" / ours.name
            with patch.object(meter, "get_ini_dir", return_value=root), patch.object(
                meter, "radio_devices", return_value=([ours], True)
            ), patch.object(meter, "meter_state") as state:
                with redirect_stdout(io.StringIO()):
                    await meter.run(0, ours, reuse=True)
                with self.assertRaises(meter.DemoError):
                    await meter.run(0, other, reuse=True)
                state.assert_not_called()

    async def test_live_switch_and_invalid_file_preserves_previous_dataset(self):
        with TemporaryDirectory() as tmp, patch.object(meter, "demo_radio", return_value=(1234, True)), \
                patch.object(meter, "get_ini_dir", return_value=Path(tmp)), redirect_stdout(io.StringIO()):
            slot = Path(tmp) / "hisugar-dataset-1234.json"
            with self.assertRaisesRegex(meter.DemoError, "旧版"):
                await meter.run(0, reuse=True, spec={"mode": "large"})
            meter.save_spec(slot, {"mode": "basic"})
            await meter.run(0, reuse=True, spec={"mode": "large"})
            self.assertEqual(meter.json.loads(slot.read_text()), {"mode": "large"})
            before = slot.read_bytes()
            with self.assertRaises((OSError, ValueError)):
                await meter.run(0, reuse=True, spec={"mode": "csv", "path": str(Path(tmp) / "missing.csv")})
            self.assertEqual(before, slot.read_bytes())


class ReplayTest(unittest.IsolatedAsyncioTestCase):
    def setUp(self):
        self.provider = meter.basic_records
        self.device = Mock()
        meter.install_glucose_service(self.device, lambda: self.provider())
        service, = self.device.add_services.call_args.args[0]
        chars = {c.uuid: c for c in service.characteristics}
        self.measured, self.context, self.racp = (
            chars[meter.UUID.from_16_bits(short)] for short in (0x2A18, 0x2A34, 0x2A52)
        )
        self.conn = Mock(is_encrypted=True)
        self.events = []

        async def record(conn, char, data):
            self.assertIs(conn, self.conn)
            self.events.append((char, data))

        self.device.notify_subscriber = record
        self.device.indicate_subscriber = record

    async def replay(self, request, mode, count):
        self.events.clear()
        with redirect_stdout(io.StringIO()) as log:
            self.racp.value.write(self.conn, bytes.fromhex(request))
            await self.conn.cancel_on_disconnection.call_args.args[0]
        response = "06 00 01 01" if count else "06 00 01 06"
        self.assertEqual(self.events.pop(), (self.racp, bytes.fromhex(response)))
        self.assertEqual(sum(char is self.measured for char, _ in self.events), count)
        result = "Success" if count else "No Records Found"
        self.assertEqual(log.getvalue(), f"演示同步：{mode}，实际回放测量：{count} 条，结果：{result}。\n")

    def assert_records(self, expected):
        self.assertEqual([(char, data[0], struct.unpack_from('<H', data, 1)[0])
                          for char, data in self.events], expected)
        first = self.events[0][1]
        self.assertEqual(struct.unpack_from("<h", first, 10)[0], 15)

    async def test_full_then_incremental_replay(self):
        await self.replay("01 01", "全量，序号下限：无", 3)
        self.assert_records([(self.measured, 0x13, 101), (self.context, 0, 101),
                             (self.measured, 0x06, 102), (self.measured, 0x02, 103)])
        self.assertEqual([b[-3:] for c, b in self.events if c is self.measured],
                         [bytes.fromhex(h) for h in ("5f b0 11", "37 c0 11", "6e b0 4a")])
        await self.replay("01 03 01 66 00", "增量，序号下限：102（含）", 2)
        self.assert_records([(self.measured, 0x07, 102), (self.measured, 0x02, 103)])

    async def test_control_only_and_no_records(self):
        await self.replay("01 03 01 67 00", "增量，序号下限：103（含）", 1)
        self.assert_records([(self.measured, 0x03, 103)])
        for raw, bound in [("68 00", 104), ("00 01", 256), ("ff ff", 65535)]:
            with self.subTest(bound=bound):
                await self.replay("01 03 01 " + raw, f"增量，序号下限：{bound}（含）", 0)
                self.assertFalse(self.events)

    async def test_invalid_filter_is_not_treated_as_all(self):
        for request in ("01 03 01 66", "01 03 02 66 00", "01 01 00"):
            with self.subTest(request=request), self.assertRaises(meter.ATT_Error):
                self.racp.value.write(self.conn, bytes.fromhex(request))
        self.conn.cancel_on_disconnection.assert_not_called()

    async def test_large_replay_then_inclusive_anchor(self):
        records = meter.large_records(date(2026, 12, 5))
        self.provider = lambda: records
        with patch.object(meter.asyncio, "sleep", new_callable=AsyncMock):
            await self.replay("01 01", "全量，序号下限：无", 180)
            decoded = [struct.unpack_from('<HHBBBBB', data, 1) for char, data in self.events if char is self.measured]
            self.assertEqual(decoded, [(r.seq, r.when.year, r.when.month, r.when.day, r.when.hour, r.when.minute,
                                        r.when.second) for r in records])
            last = records[-1].seq
            request = (bytes.fromhex('01 03 01') + struct.pack('<H', last)).hex()
            await self.replay(request, f"增量，序号下限：{last}（含）", 1)
