#!/usr/bin/env python3
"""
Разбор Bluetooth HCI snoop log (btsnoop) для поиска протокола BLE-замка.

Зачем: у китайских блоков центрального замка UUID и байты команд свои. Надёжнее всего
снять их из трафика официального приложения (Android → «Журнал трансляции Bluetooth HCI»),
чем подбирать наугад.

Что печатает:
  * найденные сервисы и характеристики (UUID, handle) из ответов GATT-разведки;
  * все записи в характеристики: handle, байты, время — это и есть команды кнопок;
  * опционально все ATT-операции (--all).

Использование:
    python3 tools/parse_btsnoop.py btsnoop_hci.log
    python3 tools/parse_btsnoop.py btsnoop_hci.log --all --json out.json

Формат btsnoop: заголовок 16 байт ("btsnoop\\0", версия, datalink), далее записи
(orig_len, incl_len, flags, drops, timestamp, data). Для datalink 1002 время — микросекунды
от 0 года, для 1001 — от 1970 года. Поддерживаются HCI ACL (type 2), события игнорируются.
"""

from __future__ import annotations

import argparse
import json
import struct
import sys
from datetime import datetime, timedelta, timezone

BTSNOOP_MAGIC = b"btsnoop\x00"
ACL_CID_ATT = 0x0004
ACL_CID_SIGNALING = 0x0001

ATT_OPCODES = {
    0x01: "Error Response",
    0x02: "MTU Request",
    0x03: "MTU Response",
    0x04: "Find Information Request",
    0x05: "Find Information Response",
    0x08: "Read By Type Request",
    0x09: "Read By Type Response",
    0x0A: "Read Request",
    0x0B: "Read Response",
    0x10: "Read By Group Type Request",
    0x11: "Read By Group Type Response",
    0x12: "Write Request",
    0x13: "Write Response",
    0x16: "Prepare Write Request",
    0x18: "Execute Write Request",
    0x1B: "Handle Value Notification",
    0x1D: "Handle Value Indication",
    0x52: "Write Command",
}

WRITE_OPCODES = {0x12: "WRITE", 0x52: "WRITE_NO_RESPONSE"}

# 16-битные UUID, которые чаще всего встречаются у блоков ЦЗ, — для быстрой ориентировки
KNOWN_16BIT = {
    0xFFE0: "типовой сервис UART (HM-10/JDY/CC2541)",
    0xFFE1: "типовая характеристика UART (запись и уведомления)",
    0xFFF0: "альтернативный UART-сервис",
    0xFFF1: "альтернативная характеристика записи",
    0xFFF2: "альтернативная характеристика уведомлений",
    0x1800: "Generic Access",
    0x1801: "Generic Attribute",
    0x180A: "Device Information",
    0x2902: "Client Characteristic Configuration (CCCD)",
}

BASE_UUID_SUFFIX = "-0000-1000-8000-00805f9b34fb"


def uuid_from_bytes(raw: bytes) -> str:
    """UUID из 2/4/16 байт в канонический вид."""
    if len(raw) == 2:
        value = struct.unpack("<H", raw)[0]
        return f"0000{value:04x}{BASE_UUID_SUFFIX}"
    if len(raw) == 4:
        value = struct.unpack("<I", raw)[0]
        return f"{value:08x}{BASE_UUID_SUFFIX}"
    if len(raw) == 16:
        b = bytearray(raw)
        b.reverse()  # BLE передаёт UUID little-endian
        h = b.hex()
        return f"{h[0:8]}-{h[8:12]}-{h[12:16]}-{h[16:20]}-{h[20:32]}"
    return raw.hex()


def short_uuid(uuid: str) -> str:
    if uuid.endswith(BASE_UUID_SUFFIX) and uuid.startswith("0000"):
        return "0x" + uuid[4:8].upper()
    return uuid


def hexs(data: bytes) -> str:
    return " ".join(f"{b:02X}" for b in data)


class Record:
    __slots__ = ("timestamp", "packet")

    def __init__(self, timestamp: float, packet: bytes):
        self.timestamp = timestamp
        self.packet = packet


def read_btsnoop(path: str) -> tuple[int, list[Record]]:
    with open(path, "rb") as f:
        data = f.read()
    if data[:8] != BTSNOOP_MAGIC:
        raise SystemExit("Это не btsnoop-файл: нет сигнатуры 'btsnoop\\0'")
    version, datalink = struct.unpack(">II", data[8:16])
    if version != 1:
        print(f"# предупреждение: версия btsnoop {version}", file=sys.stderr)
    records: list[Record] = []
    pos = 16
    while pos + 24 <= len(data):
        orig_len, incl_len, flags, drops, ts = struct.unpack(">IIIIQ", data[pos:pos + 24])
        pos += 24
        if pos + incl_len > len(data):
            break
        packet = data[pos:pos + incl_len]
        pos += incl_len
        # направление в младшем бите flags: 0 — от хоста, 1 — к хосту
        packet = bytes([flags & 0x01]) + packet if False else packet
        records.append(Record(ts, packet))
        del orig_len, drops
    return datalink, records


def decode_ts(datalink: int, ts: int) -> str:
    """Время записи. Формально 1002 — микросекунды от 0 года, 1001 — от 1970,
    но Android иногда пишет «от 1970» при datalink 1002, поэтому берём правдоподобный вариант."""
    candidates = []
    try:
        candidates.append(datetime(1, 1, 1, tzinfo=timezone.utc) + timedelta(microseconds=ts))
    except (OverflowError, ValueError):
        pass
    try:
        candidates.append(datetime.fromtimestamp(ts / 1e6, tz=timezone.utc))
    except (OverflowError, OSError, ValueError):
        pass
    for moment in candidates:
        if 2000 <= moment.year <= 2100:
            return moment.strftime("%H:%M:%S.%f")[:-3]
    if candidates:
        return candidates[0].strftime("%H:%M:%S.%f")[:-3]
    return f"ts={ts}"


class AclAssembler:
    """Собирает L2CAP-фрагменты ATT по handle соединения."""

    def __init__(self):
        self.buffers: dict[int, bytearray] = {}

    def feed(self, handle: int, pb: int, payload: bytes) -> bytes | None:
        if pb == 0b10:  # начало сообщения
            self.buffers[handle] = bytearray(payload)
        elif pb == 0b01:  # продолжение
            if handle not in self.buffers:
                return None
            self.buffers[handle] += payload
        else:
            return None
        buf = self.buffers[handle]
        if len(buf) < 4:
            return None
        l2cap_len = struct.unpack("<H", buf[0:2])[0]
        cid = struct.unpack("<H", buf[2:4])[0]
        if len(buf) < 4 + l2cap_len:
            return None
        message = bytes(buf[4:4 + l2cap_len])
        del self.buffers[handle]
        return (cid, message)  # type: ignore[return-value]


def parse_att(message: bytes, direction: str) -> dict | None:
    if not message:
        return None
    opcode = message[0]
    info: dict = {
        "opcode": opcode,
        "opcode_name": ATT_OPCODES.get(opcode, f"0x{opcode:02X}"),
        "direction": direction,
    }
    body = message[1:]
    if opcode in (0x12, 0x52):  # запись
        if len(body) >= 2:
            handle = struct.unpack("<H", body[0:2])[0]
            info["handle"] = handle
            info["value"] = body[2:]
            info["hex"] = hexs(body[2:])
    elif opcode in (0x1B, 0x1D):  # уведомление/индикация
        if len(body) >= 2:
            handle = struct.unpack("<H", body[0:2])[0]
            info["handle"] = handle
            info["value"] = body[2:]
            info["hex"] = hexs(body[2:])
    elif opcode == 0x11:  # Read By Group Type Response: список сервисов
        services = []
        if len(body) >= 1:
            item_len = body[0]
            pos = 1
            while pos + item_len <= len(body):
                item = body[pos:pos + item_len]
                pos += item_len
                if len(item) >= 4:
                    start, end = struct.unpack("<HH", item[0:4])
                    services.append({
                        "start_handle": start,
                        "end_handle": end,
                        "uuid": uuid_from_bytes(item[4:]),
                    })
        info["services"] = services
    elif opcode == 0x09:  # Read By Type Response: характеристики или дескрипторы
        items = []
        if len(body) >= 1:
            item_len = body[0]
            pos = 1
            while pos + item_len <= len(body):
                item = body[pos:pos + item_len]
                pos += item_len
                if len(item) >= 3:
                    decl_handle, props = struct.unpack("<HB", item[0:3])
                    value_handle = None
                    uuid = None
                    if len(item) >= 5:
                        value_handle = struct.unpack("<H", item[3:5])[0]
                        uuid = uuid_from_bytes(item[5:])
                    items.append({
                        "declaration_handle": decl_handle,
                        "properties": props,
                        "value_handle": value_handle,
                        "uuid": uuid,
                    })
        info["characteristics"] = items
    elif opcode == 0x05:  # Find Information Response (дескрипторы)
        items = []
        if len(body) >= 1:
            fmt = body[0]
            pos = 1
            while pos + 4 <= len(body):
                handle = struct.unpack("<H", body[pos:pos + 2])[0]
                pos += 2
                if fmt == 0x01:
                    uuid = uuid_from_bytes(body[pos:pos + 2])
                    pos += 2
                elif fmt == 0x02:
                    uuid = uuid_from_bytes(body[pos:pos + 16])
                    pos += 16
                else:
                    break
                items.append({"handle": handle, "uuid": uuid})
        info["descriptors"] = items
    return info


def main() -> int:
    parser = argparse.ArgumentParser(description="Разбор btsnoop-лога Bluetooth для поиска протокола замка")
    parser.add_argument("log", help="путь к btsnoop_hci.log")
    parser.add_argument("--all", action="store_true", help="печатать все ATT-операции, а не только записи и разведку")
    parser.add_argument("--json", help="сохранить результат в JSON")
    args = parser.parse_args()

    datalink, records = read_btsnoop(args.log)
    assembler = AclAssembler()
    writes: list[dict] = []
    services: dict[int, dict] = {}
    characteristics: dict[int, dict] = {}
    operations: list[dict] = []

    for record in records:
        packet = record.packet
        if not packet:
            continue
        hci_type = packet[0]
        if hci_type != 0x02:  # только ACL
            continue
        body = packet[1:]
        if len(body) < 4:
            continue
        handle_flags, data_len = struct.unpack("<HH", body[0:4])
        handle = handle_flags & 0x0FFF
        pb = (handle_flags >> 12) & 0x03
        acl_payload = body[4:4 + data_len]
        result = assembler.feed(handle, pb, acl_payload)
        if result is None:
            continue
        cid, message = result
        if cid != ACL_CID_ATT:
            continue
        # направление: первая запись в логе для пары хост/контроллер — от хоста;
        # надёжнее считать по opcode: запросы — от хоста, ответы/уведомления — к хосту
        opcode = message[0] if message else 0
        direction = "phone->lock" if opcode in (0x12, 0x52, 0x10, 0x08, 0x04, 0x02, 0x0A, 0x16, 0x18) else "lock->phone"
        info = parse_att(message, direction)
        if not info:
            continue
        info["time"] = decode_ts(datalink, record.timestamp)
        operations.append(info)

        if opcode in WRITE_OPCODES:
            writes.append(info)
        for service in info.get("services", []):
            services[service["start_handle"]] = service
        for characteristic in info.get("characteristics", []):
            characteristics[characteristic["declaration_handle"]] = characteristic

    out = []
    out.append(f"Записей в логе: {len(records)}, ATT-операций: {len(operations)}, записей в характеристики: {len(writes)}")
    if services:
        out.append("")
        out.append("Найденные сервисы:")
        for handle in sorted(services):
            service = services[handle]
            uuid = service["uuid"]
            note = KNOWN_16BIT.get(int(uuid[4:8], 16)) if uuid.endswith(BASE_UUID_SUFFIX) else None
            out.append(f"  {short_uuid(uuid)}  {uuid}"
                       + (f"   — {note}" if note else "")
                       + f"   (handle 0x{service['start_handle']:04X}-0x{service['end_handle']:04X})")
    if characteristics:
        out.append("")
        out.append("Найденные характеристики:")
        for handle in sorted(characteristics):
            characteristic = characteristics[handle]
            props = characteristic["properties"]
            flags = "".join([
                "W" if props & 0x08 else "-",
                "w" if props & 0x04 else "-",
                "R" if props & 0x02 else "-",
                "N" if props & 0x10 else "-",
                "I" if props & 0x20 else "-",
            ])
            out.append(f"  handle 0x{handle:04X}  [{flags}]  {characteristic['uuid']}")
    if writes:
        out.append("")
        out.append("Записи в характеристики (это и есть команды):")
        for write in writes:
            out.append(f"  {write['time']}  {write['opcode_name']:<18} handle 0x{write['handle']:04X}  {write['hex']}")
    if not writes and not services:
        out.append("")
        out.append("Ни записей, ни разведки GATT не найдено. Проверь, что лог снимался на этом "
                   "телефоне и что приложение действительно подключалось к замку.")
    if args.all:
        out.append("")
        out.append("Все ATT-операции:")
        for op in operations:
            extra = ""
            if "handle" in op:
                extra = f" handle 0x{op['handle']:04X}"
            if "hex" in op:
                extra += f"  {op['hex']}"
            out.append(f"  {op['time']}  {op['direction']:<12} {op['opcode_name']}{extra}")

    print("\n".join(out))

    if args.json:
        with open(args.json, "w", encoding="utf-8") as f:
            json.dump({"services": list(services.values()),
                       "characteristics": list(characteristics.values()),
                       "writes": [{"time": w["time"], "handle": w["handle"], "hex": w["hex"]} for w in writes],
                       "operations": [{k: v for k, v in op.items() if k != "value"} for op in operations]},
                      f, ensure_ascii=False, indent=2)
        print(f"\nJSON сохранён: {args.json}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
