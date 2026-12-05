"""Synthetic Glucose Service records; no BLE runtime or host clock dependencies."""

import csv
from dataclasses import dataclass
from datetime import date, datetime, time, timedelta
from decimal import Decimal
from pathlib import Path
import re


@dataclass(frozen=True)
class Record:
    seq: int
    when: datetime  # Naive meter base time, before the minute offset is applied.
    flags: int  # Excludes the offset-present bit, set by the replay at report time.
    concentration: int  # Raw 16-bit IEEE 11073 SFLOAT (kg/L or mol/L).
    sample: int
    offset: int = 0


def basic_records() -> tuple[Record, ...]:
    """Original two patient readings plus a control solution; retain on-air identity."""
    return (
        Record(101, datetime(2025, 1, 15, 8), 0x12, 0xB05F, 0x11, 15),
        Record(102, datetime(2025, 1, 15, 9, 30), 0x06, 0xC037, 0x11, 15),
        Record(103, datetime(2025, 1, 15, 10), 0x02, 0xB06E, 0x4A, 15),
    )


_EPOCH = date(2020, 1, 1)
_SLOTS = ((time(6, 45), 90), (time(8, 45), 145), (time(11, 40), 101),
          (time(13, 35), 156), (time(17, 50), 107), (time(19, 45), 149))


def large_records(today: date) -> tuple[Record, ...]:
    """Six samples per completed day. Absolute day+slot IDs never slide or wrap.

    Reserve seq 1000 onwards for calendar years 2020–2047. Refuse windows
    outside that range rather than reuse an ID or invade CSV's 64000+ range.
    """
    if not _EPOCH + timedelta(days=30) <= today <= date(2048, 1, 1):
        raise ValueError("大数据集的参考日期须在 2020-01-31 至 2048-01-01 之间。")
    records = []
    for days_ago in range(30, 0, -1):
        day = today - timedelta(days=days_ago)
        day_index = (day - _EPOCH).days
        for slot, (clock, base) in enumerate(_SLOTS):
            seq = 1000 + day_index * len(_SLOTS) + slot
            mg_dl = base + ((day_index * (3 + slot) + 11 * slot) % 31) - 15
            if slot == 0 and day_index % 9 == 0:
                mg_dl = 66
            if slot == 3 and day_index % 11 == 0:
                mg_dl = 212
            # Each mg/dL is 10^-5 kg/L; sample 0x11 is a patient fingerstick.
            records.append(Record(seq, datetime.combine(day, clock), 0x02, 0xB000 | mg_dl, 0x11))
    return tuple(records)


_TIMESTAMP = re.compile(r"[0-9]{4}-[0-9]{2}-[0-9]{2}[T ][0-9]{2}:[0-9]{2}(?::[0-9]{2})?")
_NUMBER = re.compile(r"[0-9]+(?:\.[0-9]+)?")
_HEADER = ["measured_at", "value", "unit"]
_MAX_RECORDS = 1000
_MAX_LINE_BYTES = 512


def _when(text: str) -> datetime:
    if _TIMESTAMP.fullmatch(text):
        try:
            value = datetime.fromisoformat(text)
            if value.year >= 1582:  # Earliest year defined by the GATT Date Time field.
                return value
        except ValueError:
            pass
    raise ValueError("measured_at 须为有效本地时间 YYYY-MM-DDTHH:MM[:SS]，年份不小于 1582。")


def _value(text: str, unit: str) -> tuple[int, int]:
    if unit == "mg/dL":
        shift, limit, flags = 5, Decimal("1000"), 0x02
    elif unit == "mmol/L":
        shift, limit, flags = 3, Decimal("55.5"), 0x06
    else:
        raise ValueError("unit 须为 mg/dL 或 mmol/L。")
    if not _NUMBER.fullmatch(text) or not 0 < Decimal(text) <= limit:
        raise ValueError(f"value 须为大于零且不超过 {limit} 的十进制数（{unit}）。")

    # Avoid float conversion and silent quantization. In lowest terms, no other
    # decimal exponent can rescue a mantissa too large, or an exponent too small.
    whole, _, fraction = text.partition(".")
    digits = whole + fraction
    significant = digits.rstrip("0")
    exponent = -shift - len(fraction) + len(digits) - len(significant)
    mantissa = int(significant)
    if exponent < -8 or mantissa > 2047:
        raise ValueError("value 无法精确编码为 SFLOAT，请降低小数精度。")
    # The limits above keep exponent negative, excluding all reserved SFLOATs.
    return flags, (exponent & 15) << 12 | mantissa


def load_csv(path: Path) -> tuple[Record, ...]:
    """Read a UTF-8 CSV (optional BOM); each record fits one physical line.

    Use the exact header measured_at,value,unit. Times must strictly increase;
    only append to the end of an existing dataset to preserve seq=64000+index.
    """
    records = []
    line = 1
    try:
        with path.open("rb") as stream:
            while raw := stream.readline(_MAX_LINE_BYTES + 1):
                if len(raw) > _MAX_LINE_BYTES:
                    raise ValueError(f"每行最多 {_MAX_LINE_BYTES} 字节。")
                if line > _MAX_RECORDS + 1:
                    raise ValueError(f"最多允许 {_MAX_RECORDS} 条测量。")
                text = raw.decode("utf-8-sig" if line == 1 else "utf-8")
                row = next(csv.reader([text], strict=True))
                if line == 1:
                    if row != _HEADER:
                        raise ValueError("表头须为 measured_at,value,unit。")
                else:
                    if len(row) != 3:
                        raise ValueError("每行须有 measured_at,value,unit 三列。")
                    when = _when(row[0])
                    if records and when <= records[-1].when:
                        raise ValueError("测量时间须严格递增，不能重复或倒序。")
                    flags, raw_value = _value(row[1], row[2])
                    records.append(Record(64000 + len(records), when, flags, raw_value, 0x11))
                line += 1
        if not records:
            raise ValueError("缺少表头或测量记录。")
    except UnicodeDecodeError:
        raise ValueError(f"CSV 第 {line} 行：不是有效的 UTF-8 文本。") from None
    except csv.Error:
        raise ValueError(f"CSV 第 {line} 行：引号或列格式错误。") from None
    except OSError:
        raise ValueError(f"CSV 第 {line} 行：无法打开或读取文件。") from None
    except ValueError as exc:
        raise ValueError(f"CSV 第 {line} 行：{exc}") from None
    return tuple(records)
