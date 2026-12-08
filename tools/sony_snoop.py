"""Extract Sony headphone protocol frames (3e .. 3c) from an Android btsnoop_hci.log.

Usage: python3 -I sony_snoop.py btsnoop_hci.log [address-suffix]
Prints: time, direction (phone->dev / dev->phone), device address, message type, seq, payload hex.
"""
import struct
import sys
from datetime import datetime, timedelta

EPOCH = datetime(2000, 1, 1) - timedelta(microseconds=0x00DCDDB30F2F8000)  # btsnoop epoch (0 AD)


def records(path):
    with open(path, "rb") as f:
        assert f.read(8) == b"btsnoop\0"
        f.read(8)  # version, datalink
        while True:
            head = f.read(24)
            if len(head) < 24:
                return
            orig, incl, flags, drops, ts = struct.unpack(">IIIIq", head)
            yield flags, ts, f.read(incl)


def unescape(b):
    out, i = bytearray(), 0
    while i < len(b):
        if b[i] == 0x3D and i + 1 < len(b):
            out.append(b[i + 1] | 0x10)
            i += 2
        else:
            out.append(b[i])
            i += 1
    return bytes(out)


def sony_frames(data):
    i = 0
    while True:
        s = data.find(b"\x3e", i)
        if s < 0:
            return
        e = data.find(b"\x3c", s + 1)
        if e < 0:
            return
        inner = unescape(data[s + 1 : e])
        if len(inner) >= 7 and (sum(inner[:-1]) & 0xFF) == inner[-1]:
            n = int.from_bytes(inner[2:6], "big")
            if n == len(inner) - 7 and inner[0] in (0x01, 0x0C, 0x0E):
                yield inner[0], inner[1], inner[6 : 6 + n]
                i = e + 1
                continue
        i = s + 1


TYPES = {0x01: "ACK ", 0x0C: "CMD1", 0x0E: "CMD2"}


def main():
    path = sys.argv[1]
    want = sys.argv[2].lower() if len(sys.argv) > 2 else None
    handle_addr, pending = {}, {}
    for flags, ts, pkt in records(path):
        if not pkt:
            continue
        kind = pkt[0]
        if kind == 0x04 and len(pkt) > 3 and pkt[1] == 0x03 and pkt[3] == 0x00:  # Connection Complete OK
            handle = struct.unpack("<H", pkt[4:6])[0] & 0x0FFF
            handle_addr[handle] = ":".join(f"{b:02x}" for b in reversed(pkt[6:12]))
            continue
        if kind != 0x02 or len(pkt) < 5:
            continue
        hf, length = struct.unpack("<HH", pkt[1:5])
        handle, boundary = hf & 0x0FFF, (hf >> 12) & 0x3
        body = pkt[5 : 5 + length]
        key = (handle, flags & 1)
        if boundary in (0x0, 0x2):  # start of L2CAP PDU
            pending[key] = bytearray(body)
        elif key in pending:
            pending[key] += body
        buf = pending.get(key)
        if buf is None or len(buf) < 4:
            continue
        l2len = struct.unpack("<H", buf[0:2])[0]
        if len(buf) < 4 + l2len:
            continue
        payload = bytes(buf[4 : 4 + l2len])
        del pending[key]
        addr = handle_addr.get(handle, f"handle {handle:#x}")
        if want and not addr.endswith(want):
            continue
        when = (EPOCH + timedelta(microseconds=ts)).strftime("%H:%M:%S.%f")[:-3]
        direction = "dev->phone" if flags & 1 else "phone->dev"
        for mtype, seq, data in sony_frames(payload):
            if mtype == 0x01:
                continue
            print(f"{when} {direction} {addr} {TYPES[mtype]} seq={seq} {data.hex()}")


if __name__ == "__main__":
    main()
