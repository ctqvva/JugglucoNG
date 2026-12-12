#!/usr/bin/env python3
"""Rebuild appended dexes from a NetEase NIS packed classes.dex.

The packer in the vendor build appends several dexes after a small stub
dex. In each appended dex only the 112-byte header and the string_id
table are encrypted; every other section (including string_data and the
map_list at the dex tail) is plaintext. This script locates each dex via
its map_list, rebuilds the header from the map entries, rescans the
string_data section, re-sorts the strings by UTF-16 code units (the dex
string_id order), and writes a valid .dex per appended dex, ready for
jadx. Classes whose class_data the packer additionally corrupted
(observed for com.sisensing.cxmsdk.* in dex4) still fail to decode in
jadx; all other classes decompile.

Usage:
    python3 tools/sibionics-v3-oracle/rebuild_packed_dex.py <classes.dex> <output-dir>
"""
import hashlib
import struct
import sys
import zlib
from pathlib import Path

KNOWN_TYPES = {
    0x0000, 0x0001, 0x0002, 0x0003, 0x0004, 0x0005, 0x0006,
    0x1000, 0x1001, 0x1002, 0x1003,
    0x2000, 0x2001, 0x2002, 0x2003, 0x2004, 0x2005, 0x2006,
}


def uleb(b, o):
    r = 0
    s = 0
    while True:
        x = b[o]
        o += 1
        r |= (x & 0x7F) << s
        if x < 0x80:
            break
        s += 7
    return r, o


def mutf8_units(raw):
    units = []
    i = 0
    while i < len(raw):
        b = raw[i]
        if b < 0x80:
            units.append(b)
            i += 1
        elif b >= 0xF0:
            cp = ((b & 0x07) << 18) | ((raw[i + 1] & 0x3F) << 12) | \
                 ((raw[i + 2] & 0x3F) << 6) | (raw[i + 3] & 0x3F)
            i += 4
            cp -= 0x10000
            units.append(0xD800 + (cp >> 10))
            units.append(0xDC00 + (cp & 0x3FF))
        elif b >= 0xE0:
            units.append(((b & 0x0F) << 12) | ((raw[i + 1] & 0x3F) << 6) |
                         (raw[i + 2] & 0x3F))
            i += 3
        else:
            units.append(((b & 0x1F) << 6) | (raw[i + 1] & 0x3F))
            i += 2
    return units


def dex_key(raw):
    return b"".join(struct.pack(">H", u) for u in mutf8_units(raw))


def find_maps(d):
    """Yield (map_start, count, entries) for each plausible map_list."""
    out = []
    for start in range(0, len(d) - 100):
        cnt = struct.unpack("<I", d[start:start + 4])[0]
        if cnt < 10 or cnt > 25:
            continue
        entries = []
        ok = True
        for i in range(cnt):
            o = start + 4 + i * 12
            if o + 12 > len(d):
                ok = False
                break
            t, u, sz, off = struct.unpack("<HHII", d[o:o + 12])
            if t not in KNOWN_TYPES or u != 0:
                ok = False
                break
            entries.append((t, sz, off))
        if not ok:
            continue
        offs = [e[2] for e in entries]
        if offs == sorted(offs) and any(e[0] == 0x1000 for e in entries):
            out.append((start, cnt, entries))
    return out


def rebuild(d, base, map_start, entries):
    ent = {t: (sz, off) for t, sz, off in entries}
    str_count, sd_off = ent[0x0001][0], ent[0x2002][1]
    assert ent[0x2002][0] == str_count, "string count mismatch"
    offs, keys = [], []
    pos = base + sd_off
    for _ in range(str_count):
        start = pos
        _, pos = uleb(d, pos)
        end = d.index(0, pos)
        offs.append(start - base)
        keys.append(dex_key(d[pos:end]))
        pos = end + 1
    sid = bytearray()
    for i in sorted(range(str_count), key=lambda i: keys[i]):
        sid += struct.pack("<I", offs[i])
    dex_size = map_start - base + 4 + len(entries) * 12
    hdr = bytearray(112)
    hdr[0:8] = b"dex\n035\0"

    def f(off, val):
        struct.pack_into("<I", hdr, off, val)

    f(32, dex_size)
    f(36, 112)
    f(40, 0x12345678)
    f(52, ent[0x1000][1])
    for hoff, t in [(56, 0x0001), (64, 0x0002), (72, 0x0003),
                    (80, 0x0004), (88, 0x0005), (96, 0x0006)]:
        if t in ent:
            f(hoff, ent[t][0])
            f(hoff + 4, ent[t][1])
    data_off = min(off for t, (sz, off) in ent.items() if t >= 0x1000)
    f(104, dex_size - data_off)
    f(108, data_off)
    body = bytearray(d[base:base + dex_size])
    body[0:112] = hdr
    body[112:112 + len(sid)] = sid
    body[12:32] = hashlib.sha1(bytes(body[32:])).digest()
    struct.pack_into("<I", body, 8, zlib.adler32(bytes(body[12:])) & 0xFFFFFFFF)
    return bytes(body)


def main():
    if len(sys.argv) != 3:
        print(__doc__)
        return 2
    src = Path(sys.argv[1])
    outdir = Path(sys.argv[2])
    outdir.mkdir(parents=True, exist_ok=True)
    d = src.read_bytes()
    dexes = []
    for map_start, cnt, entries in find_maps(d):
        ent = dict((t, (sz, off)) for t, sz, off in entries)
        base = map_start - ent[0x1000][1]
        if base <= 0:
            continue  # the stub dex itself
        dexes.append((base, map_start, entries))
    dexes.sort()
    print(f"found {len(dexes)} appended dexes")
    for i, (base, map_start, entries) in enumerate(dexes, 1):
        body = rebuild(d, base, map_start, entries)
        out = outdir / f"dex{i}.dex"
        out.write_bytes(body)
        print(f"dex{i}: base={base} -> {out.name} ({len(body)} bytes)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
