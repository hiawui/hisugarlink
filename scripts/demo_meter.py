# /// script
# requires-python = ">=3.13,<3.14"
# dependencies = [
#   "bumble[android]==0.0.236",
#   "grpcio==1.86.0",
#   "protobuf==7.36.2",
#   "platformdirs==4.14.9",
# ]
# ///
"""Synthetic glucose peripheral for the project's isolated Android netsim instance."""

import argparse
import asyncio
from contextlib import contextmanager
from datetime import date
import fcntl
from http.client import HTTPConnection, HTTPException
import json
import logging
import os
from pathlib import Path
import secrets
import struct
import sys
import tempfile
import time

import grpc.aio
from bumble.att import ATT_Error, ErrorCode
from bumble.core import UUID
from bumble.device import Device, DeviceConfiguration
from bumble.gatt import Characteristic, CharacteristicValue, Service
from bumble.keys import JsonKeyStore
from bumble.pairing import PairingConfig, PairingDelegate
from bumble.transport.android_netsim import (
    get_ini_dir,
    ini_file_name,
    open_android_netsim_host_transport_with_channel,
)
from platformdirs import user_data_path

if __package__:
    from .demo_data import basic_records, large_records, load_csv
else:
    from demo_data import basic_records, large_records, load_csv


NAME = "SugarLink Demo"
ADDRESS = "F1:53:12:08:55:09"  # Top two bits set: static random identity.
DEFAULT_INSTANCE = 0  # The launcher gives both peers a private discovery directory.
DEMO_AVD = "HiSugarLink_Demo_API_35"


class DemoError(Exception):
    """A diagnostic safe to show without logging HCI state or key material."""


@contextmanager
def meter_state():
    # JsonKeyStore saves via a sibling .tmp file and os.replace. Keep the mask
    # throughout its lifetime, not just while creating the directory.
    os.umask(0o077)
    root = (
        Path(os.environ["HSL_DEMO_STATE_DIR"])
        if "HSL_DEMO_STATE_DIR" in os.environ else user_data_path("HiSugarLink")
    )
    if not root.is_absolute():
        raise DemoError("演示配对数据目录须为绝对路径。")
    directory = root / "demo-meter"
    if directory.resolve().is_relative_to(Path(__file__).resolve().parents[1]):
        raise DemoError("演示配对数据目录不得位于仓库内，请检查用户数据目录设置。")
    directory.mkdir(parents=True, mode=0o700, exist_ok=True)
    directory.chmod(0o700)
    # Do not unlink the lock: a second opener must contend on the same inode.
    with (directory / "meter.lock").open("ab") as lock:
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            raise DemoError("演示血糖仪已在运行；请复用原终端，或先关闭原进程。") from None

        irk_path = directory / "identity.irk"
        if not irk_path.exists():
            with irk_path.open("xb") as file:
                file.write(secrets.token_bytes(16))
        irk = irk_path.read_bytes()
        if len(irk) != 16:
            raise DemoError("演示身份文件无效；请同时重置演示仪配对数据与模拟器中的配对。")

        # Unlike JsonKeyStore.from_device, the namespace must not depend on the
        # disposable controller address assigned by netsim at each startup.
        yield irk, JsonKeyStore(namespace=ADDRESS, filename=str(directory / "bonds.json"))


def configuration(irk):
    config = DeviceConfiguration()
    name = NAME.encode("ascii")
    advertisement = bytes.fromhex("02 01 06 03 03 08 18") + bytes([1 + len(name), 0x09]) + name
    config.load_from_dict({
        "name": NAME, "address": ADDRESS, "irk": irk.hex(), "le_privacy_enabled": False,
        "advertising_interval": 100, "advertising_data": advertisement.hex(),
    })
    return config


def measurement(record, flags):
    t = record.when
    base = struct.pack("<BHHBBBBB", flags, record.seq, t.year, t.month, t.day, t.hour, t.minute, t.second)
    offset = struct.pack("<h", record.offset) if flags & 1 else b""
    return base + offset + struct.pack("<HB", record.concentration, record.sample)


def install_glucose_service(device, records_provider=basic_records):
    device.pairing_config_factory = lambda _: PairingConfig(
        bonding=True, mitm=True, sc=True, identity_address_type=PairingConfig.AddressType.RANDOM,
        delegate=PairingDelegate(io_capability=PairingDelegate.IoCapability.DISPLAY_OUTPUT_AND_YES_NO_INPUT),
    )
    props = Characteristic.Properties

    def char(short_uuid, properties, permissions, value):
        return Characteristic(UUID.from_16_bits(short_uuid), properties, permissions, value)

    measured = char(0x2A18, props.NOTIFY, 0, b"")
    context = char(0x2A34, props.NOTIFY, 0, b"")
    feature = char(0x2A51, props.READ, Characteristic.READABLE, b"\x00\x00")
    pending = {}

    async def report(conn, lower_bound):
        count = 0
        # Freeze one validated snapshot for the entire procedure, even if the CSV is edited mid-sync.
        try:
            records = records_provider()
        except (OSError, ValueError) as exc:
            print(f"演示数据不可用：{exc}", file=sys.stderr, flush=True)
            await device.indicate_subscriber(conn, racp, bytes.fromhex("06 00 01 08"))
            return
        previous_offset = None
        for r in records:
            if lower_bound is not None and r.seq < lower_bound:
                continue
            flags = r.flags | (1 if previous_offset != r.offset else 0)
            previous_offset = r.offset
            packet = measurement(r, flags)
            await device.notify_subscriber(conn, measured, packet)
            count += 1
            if flags & 0x10:  # Context follows its own measurement, never an omitted one.
                await device.notify_subscriber(conn, context, struct.pack("<BH", 0, r.seq))
            if len(records) > 16:
                await asyncio.sleep(0.015)  # Avoid flooding an emulator's HCI buffers on a large report.
        # Report Stored Records response: Success or No Records Found. Context
        # notifications do not count as measurements; control solutions do.
        await device.indicate_subscriber(conn, racp, bytes([0x06, 0, 0x01, 0x01 if count else 0x06]))
        mode = "全量，序号下限：无" if lower_bound is None else f"增量，序号下限：{lower_bound}（含）"
        result = "Success" if count else "No Records Found"
        print(f"演示同步：{mode}，实际回放测量：{count} 条，结果：{result}。", flush=True)

    def write_request(conn, value):
        if not conn.is_encrypted:
            raise ATT_Error(ErrorCode.INSUFFICIENT_ENCRYPTION)
        if value == b"\x01\x01":  # Report Stored Records / All Records.
            lower_bound = None
        elif len(value) == 5 and value[:3] == b"\x01\x03\x01":  # >=, sequence number.
            lower_bound = int.from_bytes(value[3:], "little")
        else:
            raise ATT_Error(ErrorCode.REQUEST_NOT_SUPPORTED)
        if conn in pending and not pending[conn].done():
            raise ATT_Error(ErrorCode.PROCEDURE_ALREADY_IN_PROGRESS)

        def finished(task):
            if pending.get(conn) is task:
                del pending[conn]
            if not task.cancelled() and task.exception() is not None:
                print("演示同步中断，请在模拟器中重新连接。", file=sys.stderr, flush=True)

        task = asyncio.create_task(report(conn, lower_bound))
        pending[conn] = task
        conn.cancel_on_disconnection(task)
        task.add_done_callback(finished)

    racp = char(0x2A52, props.WRITE | props.INDICATE, Characteristic.WRITEABLE,
                CharacteristicValue(write=write_request))
    device.add_services([Service(UUID.from_16_bits(0x1808), [measured, context, feature, racp])])


def demo_radio(instance, expected_ini=None):
    """Read both ports from ONE instance file; an instance number alone isn't an AVD identity."""
    try:
        directory = get_ini_dir()
        if directory is None:
            raise ValueError
        lines = (directory / ini_file_name(instance)).read_text(encoding="utf-8").splitlines()
        fields = dict(line.split("=", 1) for line in lines if "=" in line)
        http, grpc_port = (int(fields[key]) for key in ("http.port", "grpc.port"))
        if not all(1 <= port <= 65535 for port in (http, grpc_port)):
            raise ValueError
    except (KeyError, OSError, ValueError):
        raise DemoError(f"未找到本机 netsim 实例 {instance} 的端口，请先启动项目专用模拟器。") from None

    # netsim may publish its ports before the emulator registers. Retry only an
    # empty emulator list on these exact ports; never retry a mismatched AVD.
    for attempt in range(6):
        paths, has_meter = radio_devices(http, instance)
        if len(paths) == 1 and paths[0].stem == DEMO_AVD and (
            expected_ini is None or paths[0].resolve() == expected_ini.resolve()
        ):
            return grpc_port, has_meter
        if paths or attempt == 5:
            break
        time.sleep(0.5)
    raise DemoError(f"本机 netsim {instance} 必须只包含一个模拟器 {DEMO_AVD}；未开始广播。")


def radio_devices(http, instance):
    # A direct loopback HTTPConnection does not use proxies or follow redirects.
    client = HTTPConnection("127.0.0.1", http, timeout=4)
    try:
        client.request("GET", "/v1/devices")
        response = client.getresponse()
        if response.status != 200:
            raise ValueError
        devices = json.loads(response.read(1024 * 1024)).get("devices", [])
        emulators = []
        has_meter = False
        for entry in devices:
            info = entry.get("device_info") or entry.get("deviceInfo") or {}
            if info.get("kind") == "EMULATOR":
                emulators.append(Path(info.get("avd_path") or info.get("avdPath") or ""))
            elif entry.get("name") == NAME and any(chip.get("kind") == "BLUETOOTH" for chip in entry.get("chips", [])):
                has_meter = True
        return emulators, has_meter
    except (HTTPException, KeyError, OSError, ValueError, TypeError, AttributeError):
        raise DemoError(f"无法核实本机 netsim {instance} 中的 AVD；未开始广播。") from None
    finally:
        client.close()


def dataset(spec):
    if spec == {"mode": "basic"}:
        return basic_records()
    if spec == {"mode": "large"}:
        return large_records(date.today())
    if isinstance(spec, dict) and spec.get("mode") == "csv" and isinstance(spec.get("path"), str):
        return load_csv(Path(spec["path"]))
    raise ValueError("无法识别演示数据模式，请重新选择 basic、large 或 CSV 文件。")


def save_spec(path, spec):
    # Another launcher may switch the live meter between two syncs. Readers must see an entire file.
    with tempfile.NamedTemporaryFile(mode="w", dir=path.parent, encoding="utf-8", delete=False) as f:
        try:
            json.dump(spec, f)
            f.flush()
            os.replace(f.name, path)
        finally:
            Path(f.name).unlink(missing_ok=True)


async def run(instance, expected_ini=None, reuse=False, spec=None):
    # No discovery across instances, raw transport arguments or host adapters.
    port, has_meter = demo_radio(instance, expected_ini)
    count = None if spec is None else len(dataset(spec))  # Validate before replacing a live configuration.
    if reuse and has_meter:
        if spec is not None:
            slot = get_ini_dir() / f"hisugar-dataset-{port}.json"
            if not slot.is_file():
                raise DemoError("正在运行的是旧版虚拟仪表。请在原终端按 Ctrl+C 结束演示，再运行本命令。")
            save_spec(slot, spec)
            print(f"已切换演示数据（{count} 条测量），请在糖记中点「同步」。", flush=True)
        print(f"已复用正在运行的 {NAME}，请在现有模拟器中搜索血糖仪。", flush=True)
        return
    with meter_state() as (irk, keystore):
        async with grpc.aio.insecure_channel(
            f"127.0.0.1:{port}", options=(("grpc.enable_http_proxy", 0),)
        ) as channel:
            async with asyncio.timeout(20):
                hci = await open_android_netsim_host_transport_with_channel(channel, {"name": NAME})
            async with hci:
                device = Device.from_config_with_hci(configuration(irk), hci.source, hci.sink)
                device.keystore = keystore
                slot = get_ini_dir() / f"hisugar-dataset-{port}.json"
                save_spec(slot, spec or {"mode": "basic"})
                install_glucose_service(device, lambda: dataset(json.loads(slot.read_text(encoding="utf-8"))))
                async with asyncio.timeout(20):
                    await device.power_on()
                    await device.start_advertising(auto_restart=True)
                print(f"{NAME} 正在本机 netsim {instance} 广播；Ctrl+C 退出。", flush=True)
                if spec is not None:
                    print(f"当前演示数据：{count} 条测量。请在糖记中点「同步」。", flush=True)
                await hci.source.terminated


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--instance", type=int, default=DEFAULT_INSTANCE,
                        help=f"本机项目专用 netsim 实例编号（默认 {DEFAULT_INSTANCE}）")
    parser.add_argument("--avd-ini", type=Path, help="只连接此 AVD 配置文件对应的无线实例")
    parser.add_argument("--reuse", action="store_true", help="目标实例已有演示仪表时直接成功返回")
    source = parser.add_mutually_exclusive_group()
    source.add_argument("--preset", choices=("basic", "large"), help="基础样本 / 最近30个完整日的180条记录")
    source.add_argument("--csv", type=Path, help="使用自定义 UTF-8 测量记录 CSV")
    args = parser.parse_args()
    if args.instance < 0:
        parser.error("--instance 不得为负数。")
    # Packet-level debug logs may contain keys. Never emit or dump them here.
    logging.basicConfig(level=logging.WARNING)
    try:
        spec = ({"mode": "csv", "path": str(args.csv.resolve())} if args.csv else
                {"mode": args.preset} if args.preset else None)
        asyncio.run(run(args.instance, args.avd_ini, args.reuse, spec))
    except KeyboardInterrupt:
        pass
    except DemoError as exc:
        sys.exit(str(exc))
    except (OSError, ValueError) as exc:
        sys.exit(f"演示未启动或切换：{exc}")
    except Exception as exc:
        sys.exit(f"演示仪未能继续（{type(exc).__name__}）。请检查专用 netsim 实例及本机演示配对目录。")


if __name__ == "__main__":
    main()
