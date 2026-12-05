"""Offline dataset checks: python3 -m unittest discover -s tests -p test_demo_data.py"""

from collections import Counter
from dataclasses import FrozenInstanceError
from datetime import date, datetime, timedelta
from decimal import Decimal
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest

from scripts.demo_data import basic_records, large_records, load_csv


def displayed_value(record):
    """Decode the transmitted value in its declared unit (independent of encoder)."""
    raw = record.concentration
    mantissa = (raw & 0x7ff) - (raw & 0x800)
    exponent = ((raw >> 12) & 7) - ((raw >> 12) & 8)
    return Decimal(mantissa).scaleb(exponent + (3 if record.flags & 4 else 5))


class BuiltinDataTest(unittest.TestCase):
    def test_basic_preserves_time_offset_context_and_control(self):
        rows = basic_records()
        self.assertEqual([(r.seq, r.flags, r.concentration, r.sample, r.offset) for r in rows], [
            (101, 0x12, 0xB05F, 0x11, 15), (102, 6, 0xC037, 0x11, 15), (103, 2, 0xB06E, 0x4A, 15)])
        self.assertEqual([r.when for r in rows], [datetime(2025, 1, 15, 8), datetime(2025, 1, 15, 9, 30),
                                                  datetime(2025, 1, 15, 10)])
        with self.assertRaises(FrozenInstanceError):
            rows[0].seq = 1

    def test_30_complete_days_and_identical_overlapping_samples(self):
        today = date(2024, 3, 2)  # Crosses both the month boundary and leap day.
        rows = large_records(today)
        days = Counter(r.when.date() for r in rows)
        self.assertEqual(days, {today - timedelta(days=i): 6 for i in range(1, 31)})
        self.assertEqual(len(rows), 180)
        self.assertEqual(len({r.when.time() for r in rows}), 6)
        self.assertTrue(all(a.when < b.when and a.seq < b.seq for a, b in zip(rows, rows[1:])))
        self.assertEqual(large_records(today), rows)
        self.assertEqual(large_records(today + timedelta(days=7))[:-42], rows[42:])
        self.assertTrue(all(r.when.tzinfo is None and r.offset == 0 and r.flags == 2 and r.sample == 0x11
                            for r in rows))
        values = {displayed_value(r) for r in rows}
        self.assertLess(min(values), 70)
        self.assertGreater(max(values), 200)
        self.assertGreater(len(values), 30)

    def test_large_sequence_limits_do_not_wrap_or_overlap_other_datasets(self):
        first = large_records(date(2020, 1, 31))[0]
        last = large_records(date(2048, 1, 1))[-1]
        self.assertGreater(first.seq, basic_records()[-1].seq)
        self.assertLess(last.seq, 64000)
        for bad in (date.min, date(2020, 1, 30), date(2048, 1, 2), date.max):
            with self.subTest(bad=bad), self.assertRaisesRegex(ValueError, "参考日期"):
                large_records(bad)


class CsvDataTest(unittest.TestCase):
    header = 'measured_at,value,unit\n'
    stamp = '2024-02-29T23:55'

    def setUp(self):
        tmp = TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.path = Path(tmp.name) / 'data.csv'

    def load(self, text):
        self.path.write_bytes(text.encode('utf-8') if isinstance(text, str) else text)
        return load_csv(self.path)

    def test_csv_units_examples_and_append_stability(self):
        example = Path(__file__).resolve().parents[1] / 'examples' / 'demo-readings.csv'
        rows = load_csv(example)
        self.assertEqual([displayed_value(r) for r in rows], list(map(Decimal, ('96','7.8','103','8.2','99','7.4'))))
        self.assertEqual([r.seq for r in rows], list(range(64000, 64006)))
        self.assertEqual([r.flags for r in rows], [2, 6, 2, 6, 2, 6])
        self.assertTrue(all(r.offset == 0 and r.when.tzinfo is None and r.sample == 0x11 for r in rows))
        self.assertEqual(rows[2].when, datetime(2025, 3, 1, 11, 40, 15))
        self.assertEqual(self.load(example.read_bytes() + b'2025-03-02 06:00,102,mg/dL')[:-1], rows)

    def test_exact_limits_bom_crlf_and_quoted_fields(self):
        for unit, value in [('mg/dL', '0.001'), ('mmol/L', '0.00001'), ('mg/dL', '204.7'),
                            ('mg/dL', '1000'), ('mmol/L', '55.50000'), ('mmol/L', '0.02047')]:
            with self.subTest(unit=unit, value=value):
                row, = self.load(f'\ufeff{self.header.strip()}\r\n"{self.stamp}","{value}","{unit}"\r\n')
                self.assertEqual(displayed_value(row), Decimal(value))

    def test_reject_bad_numbers_and_units_without_silent_rounding(self):
        for value, unit in [('0', 'mg/dL'), ('-1', 'mg/dL'), ('NaN', 'mg/dL'), ('Infinity', 'mmol/L'),
                            ('1e2', 'mg/dL'), ('1001', 'mg/dL'), ('55.51', 'mmol/L'), ('1.2', 'mg/L'),
                            ('１２', 'mg/dL'), ('204.8', 'mg/dL'), ('0.000001', 'mmol/L'), ('', 'mg/dL'),
                            ('100.0000000000000000000000000000001', 'mg/dL')]:
            with self.subTest(value=value, unit=unit), self.assertRaisesRegex(ValueError, r'第 2 行：'):
                self.load(self.header + f'{self.stamp},{value},{unit}\n')

    def test_strict_timestamps_compatible_with_glucose_parser(self):
        for stamp in ('2025-02-29T08:00', '2024-12-31', '20250101T000000', '2024-02-29T24:00',
                      '2024-02-29T08:00:60', '2024-02-29T08:00Z', '2024-02-29T08:00+08:00',
                      '2024-02-29T08:00:00.1', '1581-12-31T12:00', ''):
            with self.subTest(stamp=stamp), self.assertRaisesRegex(ValueError, '第 2 行：measured_at'):
                self.load(self.header + f'{stamp},99,mg/dL\n')
        for stamp in ('1582-01-01T00:00', '9999-12-31T23:59:59'):
            with self.subTest(stamp=stamp):
                self.assertEqual(self.load(self.header + f'{stamp},99,mg/dL')[0].when, datetime.fromisoformat(stamp))

    def test_reject_duplicate_and_unsorted_rows(self):
        text = self.header + f'{self.stamp},100,mg/dL\n'
        for stamp in (self.stamp + ':00', '2024-02-28T23:55'):
            with self.subTest(stamp=stamp), self.assertRaisesRegex(ValueError, '第 3 行：.*严格递增'):
                self.load(text + f'{stamp},5.5,mmol/L\n')

    def test_malformed_including_utf8_and_physical_line_number(self):
        valid = self.header + f'{self.stamp},99,mg/dL\n'
        for text, line in [('', 1), (self.header, 2), ('date,value,unit\n', 1), (valid + '\n', 3),
                           (valid + '"unterminated\n', 3), (valid.encode() + b'\xff', 3),
                           (valid + 'x' * 513, 3), (valid + f'{self.stamp},99,mg/dL,1\n', 3)]:
            with self.subTest(text=text[:50]), self.assertRaisesRegex(ValueError, f'第 {line} 行：'):
                self.load(text)

    def test_file_row_limit_and_missing_file(self):
        with self.assertRaisesRegex(ValueError, '第 1 行：.*读取文件'):
            load_csv(self.path)
        start = datetime(2025, 1, 1)
        lines = [f'{(start + timedelta(minutes=i)).isoformat()},99,mg/dL\n' for i in range(1001)]
        self.assertEqual(self.load(self.header + ''.join(lines[:-1]))[-1].seq, 64999)
        with self.assertRaisesRegex(ValueError, '第 1002 行：.*1000 条'):
            self.load(self.header + ''.join(lines))


if __name__ == '__main__':
    unittest.main()
