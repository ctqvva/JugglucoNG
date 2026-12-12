#!/usr/bin/env python3
"""Regenerate the GS1 Pro V3 test vectors by executing the vendor library.

Usage:
    python3 tools/sibionics-v3-oracle/regenerate_vectors.py <path-to-libcxm_protocol.so>

Requires unicorn, lief and objdump (see README.md in this directory).
The vendor binary is not shipped in this repository; supply its path.
Exits non-zero if any emulated result disagrees with the expected vector
(the same vectors asserted by tools/sibionics-gs1pro-v3-reference.py and
the Kotlin SibionicsV3ProtocolTest).
"""
import json
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from sibionics_v3_oracle import Emu  # noqa: E402

MAC = bytes.fromhex("F15AE2877FB7")
IV = MAC[::-1] + bytes(10)
CN_HEX = ("4E8E1CAF43051F97EEC9C1475A8752D5C387D17A65B002D9132489C0BFDFC99F0"
          "CAC670E8CBB1150E6D581B7D08FC03404052C57AD58")
EU_HEX = ("56CE249349040C94F8B4B2375A8752D5CBE7A17814B502D9132489C0BFDFC99F0"
          "CAC670E8CBB085AF1C780B3D282E3")
NONCE = bytes.fromhex("1C7C8BDB4E02000000000000")

FAILURES = []


def check(name, got, want):
    status = "ok  " if got == want else "FAIL"
    print(f"{status} {name}: {got!r}" if got == want else f"{status} {name}:\n  got  {got!r}\n  want {want!r}")
    if got != want:
        FAILURES.append(name)


def hx(b):
    return b.hex(" ").upper()


def main():
    if len(sys.argv) != 2:
        print(__doc__)
        return 2
    emu = Emu(sys.argv[1])

    def call_out(name, args, capidx):
        outp = emu.alloc(64)
        emu.put(outp, bytes(64))
        a = list(args)
        a.insert(capidx, outp)
        r = emu.call(emu.syms[name], a)
        n = r if r < 2 ** 63 else r - 2 ** 64
        return n, emu.get(outp, n if 0 < n <= 64 else 0)

    def register(hexs, appid):
        return emu.call(emu.syms["sdk_register_key"],
                        [emu.alloc_bytes(hexs.encode()), len(hexs),
                         emu.alloc_bytes(appid.encode() + b"\0"),
                         emu.alloc_bytes(IV)])

    # --- registration derivation ---
    check("register CN ret", register(CN_HEX, "com.sisensing.sisensingcgm"), 1)
    check("session CN", emu.get(0x172890, 16), b"GKSHGDU0TYA456G4")
    check("register wrong appid ret",
          register(CN_HEX, "com.sisensing.other") & 0xFFFFFFFF, 0xFFFFFFFF)
    check("register EU ret", register(EU_HEX, "com.sisensing.sijoy"), 1)
    check("session EU", emu.get(0x172890, 16), b"THE544U0TYITE461")
    register(CN_HEX, "com.sisensing.sisensingcgm")

    # --- builders ---
    n, out = call_out("sdk_stop_device", [0, 50], 1)
    check("stop plain", (n, hx(out)), (4, "03 E0 00 1D"))
    n, out = call_out("sdk_stop_device", [1, 50], 1)
    check("stop enc", hx(out), "1A 7C EA 74")
    n, out = call_out("sdk_query_devinfo", [0, 15, 50], 2)
    check("sysinfo15 plain", hx(out), "03 F0 0F FE")
    n, out = call_out("sdk_get_single_effective_data", [0, 0x1234, 0x5678, 50], 3)
    check("get_single_eff plain", hx(out), "06 39 34 12 78 56 AD")
    n, out = call_out("sdk_authid", [0, 0, emu.alloc_bytes(MAC),
                                     emu.alloc_bytes(NONCE), 12, 50], 5)
    check("auth plain", hx(out),
          "25 E2 00 F1 5A E2 87 7F B7 47 4B 53 48 47 44 55 30 54 59 41 34 35 36 47 34 "
          "1C 7C 8B DB 4E 02 00 00 00 00 00 00 7C")
    n, out = call_out("sdk_authid", [1, 0, emu.alloc_bytes(MAC),
                                     emu.alloc_bytes(NONCE), 12, 50], 5)
    check("auth enc", hx(out),
          "3C 7E EA 98 06 01 DF FC 6D 2C 8D AE 6D A8 C1 ED 5E AF 75 EC 49 F3 B8 D5 "
          "C5 34 52 F0 77 3A E7 76 33 22 5E 10 31 37")
    n, out = call_out("sdk_active_nosens",
                      [0, 0x11223344, emu.alloc_bytes(NONCE), 12, 50], 4)
    check("bindin plain", hx(out),
          "12 35 44 33 22 11 1C 7C 8B DB 4E 02 00 00 00 00 00 00 C1")
    n, out = call_out("sdk_active",
                      [0, 0x11223344, emu.alloc_bytes(NONCE), 12,
                       emu.alloc_bytes(bytes.fromhex("DEADBEEF")),
                       emu.alloc_bytes(bytes.fromhex("CAFEBABE")), 50], 6)
    check("bindin dual plain", hx(out),
          "1A 34 44 33 22 11 1C 7C 8B DB 4E 02 00 00 00 00 00 00 "
          "DE AD BE EF CA FE BA BE 42")

    # --- captured 5-byte response through the vendor crypto helper ---
    bufp = emu.alloc_bytes(bytes.fromhex("04000000FC"))
    emu.call(emu.syms["AesFixedIvXorWithKey"], [0x5B910, 0x172880, bufp, bufp, 5])
    check("captured5 encrypt", hx(emu.get(bufp, 5)), "1D 9C EA 69 A0")

    # --- glucose layer vector through the vendor helper ---
    bufp = emu.alloc_bytes(b"\x37\x00")
    emu.call(emu.syms["AesFixedIvXorWithKey"], [0x5B7BD, 0x5B7CD, bufp, bufp, 2])
    check("glucose layer", hx(emu.get(bufp, 2)), "CB 2C")

    # --- parser: auth ACK ---
    def spilt(raw, w4=1, w5=1):
        inp = emu.alloc_bytes(raw)
        outp = emu.alloc(7168)
        emu.put(outp, bytes(7168))
        typep = emu.alloc(8)
        emu.put(typep, bytes(8))
        r = emu.call(emu.syms["sdk_spilt_data"],
                     [inp, len(raw), typep, outp, w4, w5], max_insns=80_000_000)
        rs = r if r < 2 ** 63 else r - 2 ** 64
        typ = int.from_bytes(emu.get(typep, 2), "little")
        out = emu.get(outp, 7168)
        z = out.find(b"\0")
        return rs, typ, (out[:z].decode() if z > 0 else "")

    def frame(cmd, payload=b""):
        body = bytes([2 + len(payload), cmd]) + payload
        return body + bytes([(-sum(body)) & 0xFF])

    def aes_ofb_encrypt(iv, data):
        # Encrypt by calling the vendor helper on a scratch copy.
        p = emu.alloc_bytes(data)
        emu.call(emu.syms["AesFixedIvXorWithKey"], [0x5B910, 0x172880, p, p, len(data)])
        return emu.get(p, len(data))

    rs, typ, txt = spilt(bytes.fromhex("1D9CEA69A0"))
    check("parse captured5", (rs, typ, json.loads(txt)),
          (1, 0xC00D, {"u16reply_ack_type": 0xC001, "u8reply_ack_resule": 0,
                        "u8error_code": 11}))
    rs, typ, txt = spilt(aes_ofb_encrypt(IV, frame(0xE2, b"\x00\x04")))
    check("parse ack E2 arg4 err", json.loads(txt)["u8error_code"], 25)
    rs, typ, txt = spilt(frame(0xE2, b"\x00\x00"), w4=0)
    check("parse ack plain", (rs, typ), (1, 0xC00D))

    print()
    if FAILURES:
        print(f"{len(FAILURES)} FAILURE(S): {FAILURES}")
        return 1
    print("all oracle vectors match")
    return 0


if __name__ == "__main__":
    sys.exit(main())
