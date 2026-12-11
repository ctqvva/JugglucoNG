#!/usr/bin/env python3
"""Offline reference model of the Sibionics GS1 Pro (V3) BLE wire protocol.

Derived from static analysis + Unicorn emulation of the vendor
``libcxm_protocol.so`` (``sdk_*`` / ``V3ProtocolJNI``) in the Chinese vendor
app (see docs/sibionics-gs1pro-protocol.md). This is a research reference
with deterministic test vectors, not a production driver and not evidence
of interoperability with real hardware.

Run: python3 tools/sibionics-gs1pro-v3-reference.py
Exits non-zero if any vector disagrees.
"""
import sys

# --------------------------------------------------------------------------
# Constants (verified in the vendor library; see spec doc)

MASTER_KEY = bytes.fromhex("01380B9A005B025DCD9EC3990937AAE8")
GLUCOSE_KEY = bytes.fromhex("11B8AB00014B2A5FCB91F3AA9927BFE0")
ZERO_IV = bytes(16)

# Registration blobs keyed by app id, as already present in the JugglucoNG
# managed driver (SibionicsConstants). The GS1 Pro flavour's blob is not
# recovered (the vendor dex is packed); these two are the known examples
# of the derivation machinery.
REGISTRATIONS = {
    "com.sisensing.sisensingcgm": (
        "4E8E1CAF43051F97EEC9C1475A8752D5C387D17A65B002D9132489C0BFDFC99F0"
        "CAC670E8CBB1150E6D581B7D08FC03404052C57AD58"
    ),
    "com.sisensing.sijoy": (
        "56CE249349040C94F8B4B2375A8752D5CBE7A17814B502D9132489C0BFDFC99F0"
        "CAC670E8CBB085AF1C780B3D282E3"
    ),
}

CMD_AUTH_V3 = 0xE2
CMD_STOP = 0xE0
CMD_DEVICE_CHECK = 0xE1
CMD_SYSINFO = 0xF0
CMD_BIND_IN = 0x35          # sdk_active_nosens
CMD_BIND_IN_SINGLE = 0x38   # sdk_active_single_sens
CMD_BIND_IN_DUAL = 0x34     # sdk_active
CMD_GET_SINGLE = 0x30       # sdk_get_single_data
CMD_GET_SINGLE_EFFECTIVE = 0x39
CMD_GET_DOUBLE = 0x31       # library-only (no JNI entry in this build)
CMD_GET_DOUBLE_EFFECTIVE = 0x3A

TYPE_ACK_GENERIC = 0xC00D   # *outType for all cmd-ack responses

# --------------------------------------------------------------------------
# AES-128 (encryption only; OFB needs just the forward block cipher)


def _gf_mul(a, b):
    p = 0
    for _ in range(8):
        if b & 1:
            p ^= a
        hi = a & 0x80
        a = (a << 1) & 0xFF
        if hi:
            a ^= 0x1B
        b >>= 1
    return p


def _gf_pow(a, e):
    r = 1
    while e:
        if e & 1:
            r = _gf_mul(r, a)
        a = _gf_mul(a, a)
        e >>= 1
    return r


def _make_sbox():
    sbox = []
    for x in range(256):
        inv = 0 if x == 0 else _gf_pow(x, 254)
        s = inv
        for rot in (1, 2, 3, 4):
            s ^= ((inv << rot) | (inv >> (8 - rot))) & 0xFF
        sbox.append((s ^ 0x63) & 0xFF)
    return sbox


_SBOX = _make_sbox()
_RCON = [0x01, 0x02, 0x04, 0x08, 0x10, 0x20, 0x40, 0x80, 0x1B, 0x36]


def _key_schedule(key):
    words = [list(key[i:i + 4]) for i in range(0, 16, 4)]
    for i in range(4, 44):
        t = list(words[-1])
        if i % 4 == 0:
            t = t[1:] + t[:1]
            t = [_SBOX[b] for b in t]
            t[0] ^= _RCON[i // 4 - 1]
        words.append([a ^ b for a, b in zip(words[-4], t)])
    return words


def aes128_encrypt_block(key, block, _sched={}):
    assert len(key) == 16 and len(block) == 16
    if key not in _sched:
        _sched[key] = _key_schedule(key)
    words = _sched[key]
    # state as column-major 4x4
    s = [[block[c * 4 + r] for c in range(4)] for r in range(4)]

    def add_rk(rnd):
        for c in range(4):
            for r in range(4):
                s[r][c] ^= words[rnd * 4 + c][r]

    def sub():
        for r in range(4):
            for c in range(4):
                s[r][c] = _SBOX[s[r][c]]

    def shift():
        for r in range(1, 4):
            s[r] = s[r][r:] + s[r][:r]

    def mix():
        for c in range(4):
            a = [s[r][c] for r in range(4)]
            s[0][c] = _gf_mul(a[0], 2) ^ _gf_mul(a[1], 3) ^ a[2] ^ a[3]
            s[1][c] = a[0] ^ _gf_mul(a[1], 2) ^ _gf_mul(a[2], 3) ^ a[3]
            s[2][c] = a[0] ^ a[1] ^ _gf_mul(a[2], 2) ^ _gf_mul(a[3], 3)
            s[3][c] = _gf_mul(a[0], 3) ^ a[1] ^ a[2] ^ _gf_mul(a[3], 2)

    add_rk(0)
    for rnd in range(1, 10):
        sub()
        shift()
        mix()
        add_rk(rnd)
    sub()
    shift()
    add_rk(10)
    return bytes(s[r][c] for c in range(4) for r in range(4))


def aes_ofb_xor(key, iv, data):
    """AES-OFB keystream XOR (encrypt == decrypt), as in the vendor code."""
    out = bytearray()
    block = bytes(iv)
    for i, b in enumerate(data):
        if i % 16 == 0:
            block = aes128_encrypt_block(key, block)
        out.append(b ^ block[i % 16])
    return bytes(out)


def rc4(key, data):
    s = list(range(256))
    j = 0
    for i in range(256):
        j = (j + s[i] + key[i % len(key)]) & 0xFF
        s[i], s[j] = s[j], s[i]
    i = j = 0
    out = []
    for k in range(len(data)):
        i = (i + 1) & 0xFF
        j = (j + s[i]) & 0xFF
        s[i], s[j] = s[j], s[i]
        out.append(data[k] ^ s[(s[i] + s[j]) & 0xFF])
    return bytes(out)


# --------------------------------------------------------------------------
# Framing


def crc8(frame_without_crc):
    return (-(sum(frame_without_crc) & 0xFF)) & 0xFF


def is_valid_frame(plain):
    if len(plain) < 3:
        return False
    ln = plain[0]
    return ln == len(plain) - 1 and crc8(plain[:-1]) == plain[-1]


def frame(cmd, payload=b""):
    body = bytes([2 + len(payload), cmd]) + bytes(payload)
    return body + bytes([crc8(body)])


def registered_iv(identity_mac6):
    """IV for REGISTERED_V3: identity MAC bytes + 10 zero bytes."""
    assert len(identity_mac6) == 6
    return bytes(identity_mac6) + bytes(10)


def apply_cipher(encrypted_flag, iv, plain):
    """Native builders: flag 0 = PLAIN, flag 1 = REGISTERED_V3."""
    if not encrypted_flag:
        return bytes(plain)
    return aes_ofb_xor(MASTER_KEY, iv, plain)


# --------------------------------------------------------------------------
# Key registration (sdk_register_key)


def derive_session_key(registration_hex, app_id):
    if not app_id:
        return None
    """Replicates sdk_register_key: hex-decode, RC4(master) decrypt,
    verify the trailing ASCII app id, return bytes [6:22] or None."""
    try:
        packed = bytes.fromhex(registration_hex)
    except ValueError:
        return None
    if len(packed) < 22:
        return None
    plain = rc4(MASTER_KEY, packed)
    tail = plain[22:]
    text = ""
    for b in tail:
        if 0x20 <= b <= 0x7E:
            text += chr(b)
        else:
            break
    if not text.startswith(app_id):
        return None
    return plain[6:22]


# --------------------------------------------------------------------------
# TX builders (verified against emulated vendor builders)


def build_auth_id(encrypted, subarg, mac6, nonce, session_key, iv):
    if len(nonce) > 12:
        return None
    payload = bytes([subarg & 0xFF]) + bytes(mac6) + bytes(session_key) \
        + bytes(nonce).ljust(12, b"\0")
    return apply_cipher(encrypted, iv, frame(CMD_AUTH_V3, payload))


def build_bind_in(encrypted, time32, nonce, iv, sens=()):
    """sens=(): cmd 0x35 (19B); sens=(s4,): 0x38 (23B); sens=(s4,s4): 0x34 (27B)."""
    if len(nonce) > 12:
        return None
    payload = int(time32 & 0xFFFFFFFF).to_bytes(4, "little") \
        + bytes(nonce).ljust(12, b"\0")
    for s in sens:
        payload += bytes(s)
    cmd = {0: CMD_BIND_IN, 1: CMD_BIND_IN_SINGLE, 2: CMD_BIND_IN_DUAL}[len(sens)]
    return apply_cipher(encrypted, iv, frame(cmd, payload))


def build_stop(encrypted, iv):
    return apply_cipher(encrypted, iv, frame(CMD_STOP, b"\0"))


def build_sysinfo_query(encrypted, subtype, iv):
    return apply_cipher(encrypted, iv, frame(CMD_SYSINFO, bytes([subtype & 0xFF])))


def build_get_data(encrypted, cmd, start_u16, second_u16, iv):
    payload = (start_u16 & 0xFFFF).to_bytes(2, "little") \
        + (second_u16 & 0xFFFF).to_bytes(2, "little")
    return apply_cipher(encrypted, iv, frame(cmd, payload))


def build_restart(encrypted, arg, iv):  # library-only, no JNI entry
    return apply_cipher(encrypted, iv, frame(0x10, bytes([arg & 0xFF])))


def build_device_check(encrypted, iv):  # library-only
    return apply_cipher(encrypted, iv, frame(CMD_DEVICE_CHECK, b"\0"))


def build_powerdown(encrypted, iv):  # library-only
    return apply_cipher(encrypted, iv, frame(0xF6, b"\0"))


def build_query_dissinfo(encrypted, iv):  # library-only
    return apply_cipher(encrypted, iv, frame(0xF1, b"\0"))


def build_set_secretkey(encrypted, arg, key16, iv):  # library-only
    return apply_cipher(encrypted, iv, frame(0x04, bytes([arg & 0xFF]) + bytes(key16)))


def build_set_name(encrypted, name, iv):  # library-only
    name = bytes(name)
    return apply_cipher(encrypted, iv, frame(0x11, bytes([len(name)]) + name))


def decrypt_algorithm_glucose(data):
    """nativeDecryptAlgorithmGlucose: AES-OFB, glucose key, zero IV."""
    return aes_ofb_xor(GLUCOSE_KEY, ZERO_IV, bytes(data))


# --------------------------------------------------------------------------
# RX parsing (mirrors sdk_spilt_data dispatch)


# cmd byte -> u16reply_ack_type reported in the ack JSON (len-4 frames)
ACK_REPLY_TYPES = {
    0x00: 0xC001, 0x04: 0xC005, 0x10: 0xC011, 0x11: 0xC012,
    0x30: 0xC031, 0x31: 0xC032, 0x32: 0xC031, 0x33: 0xC032,
    0x36: 0xC031, 0x37: 0xC032, 0x39: 0xC03A, 0x3A: 0xC03B,
    0xE0: 0xC0E1, 0xE2: 0xC0E3,
}

# error_code translation when result == 0, keyed by reply type:
# arg -> code; unlisted args map to 0xFF (except C001 which is always 11)
_ERROR_TABLES = {
    0xC011: {4: 2, 5: 6},
    0xC012: {4: 14, 5: 15},
    0xC031: {4: 2, 5: 5, 6: 13},
    0xC032: {4: 2, 5: 5, 6: 13},
    0xC03A: {4: 2, 5: 5, 6: 13},
    0xC03B: {4: 2, 5: 5, 6: 13},
    0xC0E1: {4: 18},
    0xC0E3: {2: 8, 3: 9, 4: 25},
}


def translate_error(reply_type, arg):
    if reply_type == 0xC001:
        return 11
    if reply_type == 0xC005:
        return 7 if arg == 5 else 0xFF
    return _ERROR_TABLES.get(reply_type, {}).get(arg, 0xFF)


def _u16(b, off):
    return b[off] | (b[off + 1] << 8)


def _i32(b, off):
    return int.from_bytes(b[off:off + 4], "little", signed=True)


def _flags(byte):
    return byte & 7, (byte >> 3) & 1, (byte >> 4) & 0xF


def parse_gs_record(rec, dev_type):
    """16-byte glucose record (deviceType 1/2). Returns JSON-like dict."""
    algo_name = "algorithm_glucose" if dev_type == 1 else "algorithm_ketone"
    disp_name = "display_glucose" if dev_type == 1 else "display_ketone"
    trend, present, algo_c = _flags(rec[10])
    fb = rec[11]
    return {
        "temp": _u16(rec, 0), "dump": _u16(rec, 2), "current": _u16(rec, 4),
        disp_name: _u16(rec, 6), algo_name: _u16(rec, 8),
        "trend": trend, "present_cstate": present, "algorithm_cstate": algo_c,
        "tstate": fb & 3, "dstate": (fb >> 2) & 7, "algorithm_reserved": fb >> 5,
        "ce_voltage": _u16(rec, 12), "re_voltage": _u16(rec, 14),
    }


def parse_dual_record(rec):
    """24-byte glucose+ketone record (deviceType 3, cmd 0x3A)."""
    gt, pg, ag = _flags(rec[14])
    kt, pk, ak = _flags(rec[18])
    fb = rec[15]
    return {
        "temp": _u16(rec, 0), "dump": _u16(rec, 2),
        "current1": _u16(rec, 4), "current2": _u16(rec, 6),
        "display_glucose": _u16(rec, 8), "display_ketone": _u16(rec, 10),
        "algorithm_glucose": _u16(rec, 12),
        "g_trend": gt, "present_gcstate": pg, "algorithm_gcstate": ag,
        "tstate": fb & 3, "dstate": (fb >> 2) & 7,
        "algorithm_reserved1": fb >> 5,
        "algorithm_ketone": _u16(rec, 16),
        "k_trend": kt, "present_kcstate": pk, "algorithm_kcstate": ak,
        "algorithm_reserved2": rec[19],
        "ce_voltage": _u16(rec, 20), "re_voltage": _u16(rec, 22),
    }


SYSINFO_MIN_FRAME_SIZES = {1: 8, 2: 5, 3: 20, 4: 9, 5: 20, 6: 37, 7: 13, 8: 8,
                           9: 5, 10: 5, 11: 12, 12: 7, 13: 17, 14: 29, 15: 5,
                           16: 5, 17: 5, 18: 40}


def _parse_page(plain, dev_type, dual):
    count = plain[2]
    if count == 0:
        return (0, None, []) if len(plain) == 8 else (-3, None, [])
    rec_size = 24 if dual else 16
    if len(plain) != 5 + count * rec_size + 2 + 1:
        return -3, None, []
    start = _u16(plain, 3)
    trailer = _u16(plain, len(plain) - 3)
    records = []
    for i in range(count):
        base = 5 + i * rec_size
        rec = plain[base:base + rec_size]
        r = parse_dual_record(rec) if dual else parse_gs_record(rec, dev_type)
        r2 = {"index": start + i, "reindex": trailer + count - 1 - i}
        r2.update(r)
        records.append(r2)
    return count, None, records


def _cstr(b, off, length):
    raw = b[off:off + length].split(b"\0")[0]
    return raw.decode("utf-8", "replace")


def parse_sysinfo(plain):
    """cmd 0xF0 reply. Returns (type_code, fields dict). Frame offsets are
    absolute (frame[2] is the subtype)."""
    sub = plain[2]
    p = 3  # payload starts here
    if sub == 1:
        return 0xC01B, {"u16sens": _cstr(plain, p, 4)}
    if sub == 2:
        return 0xC02B, {"u8activation": plain[p]}
    if sub == 3:
        return 0xC03B, {
            "u16startover_time": _u16(plain, p), "iactivation_time": _i32(plain, p + 2),
            "icurrent_time": _i32(plain, p + 6), "ilast_time": _i32(plain, p + 10),
            "u16last_index": _u16(plain, p + 14)}
    if sub == 4:
        return 0xC04B, {"u8storage_status": plain[p], "u16storage_number": _u16(plain, p + 1),
                         "u8config_times": plain[p + 3], "u8key_times": plain[p + 4]}
    if sub == 5:
        return 0xC05B, {"icurrent0": _i32(plain, p), "icurrent1": _i32(plain, p + 4),
                         "itemp0": _i32(plain, p + 8), "itemp1": _i32(plain, p + 12)}
    if sub == 6:
        return 0xC06B, {"u8secret_key_num": plain[p],
                         "p8secret_key1": list(plain[p + 1:p + 17]),
                         "p8secret_key2": list(plain[p + 17:p + 33])}
    if sub == 7:
        return 0xC07B, {"u8reset_iswatchdog": plain[p], "u8reset_times": plain[p + 1],
                         "u8reset_synchron": plain[p + 2], "u16reset_index": _u16(plain, p + 3),
                         "ireset_time_stamp": _i32(plain, p + 5)}
    if sub == 8:
        return 0xC08B, {"lower": _u16(plain, p), "upper": _u16(plain, p + 2)}
    if sub == 9:
        return 0xC09B, {"state": plain[p]}
    if sub == 10:
        return 0xC0AB, {"state": plain[p]}
    if sub == 11:
        return 0xC0BB, {"u16sens1": _cstr(plain, p, 4), "u16sens2": _cstr(plain, p + 4, 4)}
    if sub == 12:
        return 0xC0CB, {"day": plain[p], "max_index": _u16(plain, p + 1)}
    if sub == 13:
        return 0xC0DB, {"bind_state": plain[p], "ID": _cstr(plain, p + 1, 12),
                        "ID_raw": list(plain[p + 1:p + 13])}
    if sub == 14:
        return 0xC0EB, {"sn_exist": plain[p], "sn": _cstr(plain, p + 1, 24)}
    if sub == 15:
        return 0xC0FB, {"device_state": plain[p]}
    if sub == 16:
        return 0xC10B, {"OTA_times": plain[p]}
    if sub == 17:
        return 0xC11B, {"init_time": plain[p]}
    if sub == 18:
        return 0xC12B, {
            "index": plain[p], "exam_state": plain[p + 1], "con_state": plain[p + 2],
            "nfc_info_state": plain[p + 3], "wname_state": plain[p + 4],
            "wactive_state": plain[p + 5], "is_actived": plain[p + 6],
            "sens": _u16(plain, p + 7), "SN": _cstr(plain, p + 9, 20),
            "region": _cstr(plain, p + 30, 3),
            "usage_period": plain[p + 33], "sn_state": plain[p + 34],
            "region_state": plain[p + 35]}
    return None, None


def parse_response(plain, device_type=1):
    """Mirror of sdk_spilt_data on an already-decrypted frame.

    Returns (result, type_code, payload) where result is 1 for a single
    object, record count for pages, 0 for devType mismatch / empty page,
    -3 for invalid cmd/length/CRC. payload is a dict (single) or list of
    record dicts (pages)."""
    if len(plain) < 2 or plain[0] != len(plain) - 1 or not is_valid_frame(plain):
        # NOTE: the native parser presets *outType before some CRC failures;
        # the reference model reports the type only on the paths below.
        return -3, 0, None
    cmd = plain[1]
    if cmd == 0xF0:
        if len(plain) < 4:
            return -3, 0, None
        sub = plain[2]
        if len(plain) < SYSINFO_MIN_FRAME_SIZES.get(sub, 0):
            return -3, 0xC00B + sub * 0x10, None
        if sub == 11 and device_type != 3:
            return 0, 0xC0BB, None
        if sub == 1 and device_type == 3:
            return 0, 0xC01B, None
        if not (1 <= sub <= 18):
            return -3, 0, None
        typ, fields = parse_sysinfo(plain)
        return 1, typ, fields
    if cmd in (0x34, 0x35, 0x38):
        typ = {0x34: 0xC038, 0x35: 0xC039, 0x38: 0xC045}[cmd]
        if len(plain) != 10:
            return -3, typ, None
        result = plain[2]
        err = plain[3] if result == 0 else 0
        return 1, typ, {"u8reply_ack_resule": result, "u8error_code": err,
                         "itime": _i32(plain, 4), "init_time": plain[8]}
    if cmd == 0xE1:
        if len(plain) != 17:
            return -3, 0xC035, None
        return 1, 0xC035, {
            "current1": _u16(plain, 2), "temp": _u16(plain, 4), "dump": _u16(plain, 6),
            "ce_voltage": _u16(plain, 8), "re_voltage": _u16(plain, 10),
            "current2": _u16(plain, 12), "result": plain[14], "errocode": plain[15]}
    if cmd in ACK_REPLY_TYPES and len(plain) == 5:
        rtype = ACK_REPLY_TYPES[cmd]
        result, arg = plain[2], plain[3]
        err = translate_error(rtype, arg) if result == 0 else 0
        return 1, TYPE_ACK_GENERIC, {"u16reply_ack_type": rtype,
                                      "u8reply_ack_resule": result,
                                      "u8error_code": err, "u8reply_ack_arg": arg}
    if cmd in (0x30, 0x32, 0x36, 0x39) and len(plain) > 5:
        if device_type not in (1, 2):
            return 0, 0, None
        n, _, records = _parse_page(plain, device_type, dual=False)
        typ = {0x30: 0xC033, 0x32: 0xC133, 0x36: 0xC036, 0x39: 0xC135}[cmd]
        return n, typ, records
    if cmd == 0x3A and len(plain) > 5:
        if device_type != 3:
            return 0, 0, None
        n, _, records = _parse_page(plain, device_type, dual=True)
        return n, 0xC136, records
    return -3, 0, None


def decrypt_frame(raw, encrypted, iv):
    """sdk_spilt_data mode: encrypted=1 decrypts REGISTERED_V3 in place;
    encrypted=0 treats the buffer as plaintext."""
    return aes_ofb_xor(MASTER_KEY, iv, raw) if encrypted else bytes(raw)


# --------------------------------------------------------------------------
# Deterministic test vectors (generated by emulating the vendor library;
# see docs/sibionics-gs1pro-protocol.md appendix)

MAC = bytes.fromhex("F15AE2877FB7")
IV = registered_iv(MAC[::-1])
NONCE = bytes.fromhex("1C7C8BDB4E02000000000000")
SESSION_CN = b"GKSHGDU0TYA456G4"
SESSION_EU = b"THE544U0TYITE461"

FAILURES = []


def check(name, got, want):
    if got != want:
        FAILURES.append(f"{name}:\n  got  {got!r}\n  want {want!r}")
        print(f"FAIL {name}")
    else:
        print(f"ok   {name}")


def hx(b):
    return b.hex(" ").upper()


def main():
    # AES FIPS-197 sanity
    ct = aes128_encrypt_block(bytes(range(16)),
                              bytes.fromhex("00112233445566778899AABBCCDDEEFF"))
    check("aes-fips197", ct.hex(), "69c4e0d86a7b0430d8cdb78070b4c55a")

    # Session derivation (sdk_register_key)
    check("derive CN", derive_session_key(
        REGISTRATIONS["com.sisensing.sisensingcgm"], "com.sisensing.sisensingcgm"),
        SESSION_CN)
    check("derive EU", derive_session_key(
        REGISTRATIONS["com.sisensing.sijoy"], "com.sisensing.sijoy"), SESSION_EU)
    check("derive wrong appid", derive_session_key(
        REGISTRATIONS["com.sisensing.sisensingcgm"], "com.sisensing.other"), None)
    check("derive EU hex + CN appid", derive_session_key(
        REGISTRATIONS["com.sisensing.sijoy"], "com.sisensing.sisensingcgm"), None)

    # TX builders, plaintext (flag 0)
    check("stop plain", hx(build_stop(False, IV)), "03 E0 00 1D")
    check("sysinfo15 plain", hx(build_sysinfo_query(False, 15, IV)), "03 F0 0F FE")
    check("sysinfo7 plain", hx(build_sysinfo_query(False, 7, IV)), "03 F0 07 06")
    check("get_single plain", hx(build_get_data(False, 0x30, 0x1234, 0x5678, IV)),
          "06 30 34 12 78 56 B6")
    check("get_single_eff plain", hx(build_get_data(False, 0x39, 0x1234, 0x5678, IV)),
          "06 39 34 12 78 56 AD")
    check("auth plain", hx(build_auth_id(False, 0, MAC, NONCE, SESSION_CN, IV)),
          "25 E2 00 F1 5A E2 87 7F B7 47 4B 53 48 47 44 55 30 54 59 41 34 35 36 47 34 "
          "1C 7C 8B DB 4E 02 00 00 00 00 00 00 7C")
    check("bindin plain", hx(build_bind_in(False, 0x11223344, NONCE, IV)),
          "12 35 44 33 22 11 1C 7C 8B DB 4E 02 00 00 00 00 00 00 C1")
    check("bindin single", hx(build_bind_in(False, 0x11223344, NONCE, IV,
          sens=(bytes.fromhex("DEADBEEF"),))),
          "16 38 44 33 22 11 1C 7C 8B DB 4E 02 00 00 00 00 00 00 DE AD BE EF 82")
    check("bindin dual", hx(build_bind_in(False, 0x11223344, NONCE, IV,
          sens=(bytes.fromhex("DEADBEEF"), bytes.fromhex("CAFEBABE")))),
          "1A 34 44 33 22 11 1C 7C 8B DB 4E 02 00 00 00 00 00 00 DE AD BE EF CA FE BA BE 42")
    check("restart plain", hx(build_restart(False, 7, IV)), "03 10 07 E6")
    check("device_check plain", hx(build_device_check(False, IV)), "03 E1 00 1C")
    check("powerdown plain", hx(build_powerdown(False, IV)), "03 F6 00 07")
    check("query_dissinfo plain", hx(build_query_dissinfo(False, IV)), "03 F1 00 0C")
    check("get_double plain", hx(build_get_data(False, 0x31, 0x1234, 0x5678, IV)),
          "06 31 34 12 78 56 B5")
    check("get_double_eff plain", hx(build_get_data(False, 0x3A, 0x1234, 0x5678, IV)),
          "06 3A 34 12 78 56 AC")
    check("set_secretkey plain", hx(build_set_secretkey(False, 9, bytes(range(16)), IV)),
          "13 04 09 00 01 02 03 04 05 06 07 08 09 0A 0B 0C 0D 0E 0F 68")
    check("set_name plain", hx(build_set_name(False, b"GS1PRO-TEST", IV)),
          "0E 11 0B 47 53 31 50 52 4F 2D 54 45 53 54 AD")

    # TX builders, REGISTERED_V3 (flag 1; IV = reversed MAC + 10 zeros)
    check("stop enc", hx(build_stop(True, IV)), "1A 7C EA 74")
    check("auth enc", hx(build_auth_id(True, 0, MAC, NONCE, SESSION_CN, IV)),
          "3C 7E EA 98 06 01 DF FC 6D 2C 8D AE 6D A8 C1 ED 5E AF 75 EC 49 F3 B8 D5 "
          "C5 34 52 F0 77 3A E7 76 33 22 5E 10 31 37")
    check("bindin enc", hx(build_bind_in(True, 0x11223344, NONCE, IV)),
          "0B A9 AE 5A 7E F2 44 FF 51 B0 88 FF 25 EF 85 B8 6E FB ED")
    check("get_single_eff enc", hx(build_get_data(True, 0x39, 0x1234, 0x5678, IV)),
          "1F A5 DE 7B 24 B5 F5")
    check("set_name enc", hx(build_set_name(True, b"GS1PRO-TEST", IV)),
          "17 8D E1 2E 0F D2 08 D1 95 46 92 B8 76 BB 28")

    # Auth nonce length rules: >12 rejected by the builder
    check("auth nonce>12", build_auth_id(False, 0, MAC, bytes(13), SESSION_CN, IV), None)
    # subarg lands in packet[2]
    p = build_auth_id(False, 1, MAC, NONCE, SESSION_CN, IV)
    check("auth subarg", p[2], 1)

    # The captured physical 5-byte response from the GS1 Pro log:
    # decrypts under REGISTERED_V3 (IV = reversed BLE MAC + 10 zeros)
    raw5 = bytes.fromhex("1D9CEA69A0")
    dec5 = decrypt_frame(raw5, True, IV)
    check("captured 5-byte decrypt", hx(dec5), "04 00 00 00 FC")
    check("captured 5-byte re-encrypt", hx(aes_ofb_xor(MASTER_KEY, IV, dec5)),
          "1D 9C EA 69 A0")
    check("captured 5-byte parse", parse_response(dec5),
          (1, 0xC00D, {"u16reply_ack_type": 0xC001, "u8reply_ack_resule": 0,
                        "u8error_code": 11, "u8reply_ack_arg": 0}))

    # Algorithm-glucose layer vector
    check("glucose layer enc", hx(aes_ofb_xor(GLUCOSE_KEY, ZERO_IV, b"\x37\x00")), "CB 2C")
    check("glucose layer dec", decrypt_algorithm_glucose(bytes.fromhex("CB2C")), b"\x37\x00")

    # ACK parsing + error translation
    check("ack E2 arg4", parse_response(frame(0xE2, b"\x00\x04")),
          (1, 0xC00D, {"u16reply_ack_type": 0xC0E3, "u8reply_ack_resule": 0,
                        "u8error_code": 25, "u8reply_ack_arg": 4}))
    check("ack E2 arg0", parse_response(frame(0xE2, b"\x00\x00"))[2]["u8error_code"], 255)
    check("ack E0 arg4", parse_response(frame(0xE0, b"\x00\x04"))[2]["u8error_code"], 18)
    check("ack 10 arg5", parse_response(frame(0x10, b"\x00\x05"))[2]["u8error_code"], 6)
    check("ack 11 arg4", parse_response(frame(0x11, b"\x00\x04"))[2]["u8error_code"], 14)
    check("ack 30 arg6", parse_response(frame(0x30, b"\x00\x06"))[2]["u8error_code"], 13)
    check("ack 04 arg5", parse_response(frame(0x04, b"\x00\x05"))[2]["u8error_code"], 7)
    check("ack result!=0", parse_response(frame(0xE2, b"\x07\x04"))[2]["u8error_code"], 0)
    check("ack E3 invalid", parse_response(frame(0xE3, b"\x00\x00"))[0], -3)

    # Active-ack
    check("active ack 35", parse_response(frame(0x35, bytes([1, 2, 3, 4, 5, 6, 7]))),
          (1, 0xC039, {"u8reply_ack_resule": 1, "u8error_code": 0,
                        "itime": 100992003, "init_time": 7}))

    # E1 check packet: payload u16 pattern (i, i+0x10) pairs
    pay = b"".join(bytes([i, i + 0x10]) for i in range(1, 8))
    check("e1 check", parse_response(frame(0xE1, pay)),
          (1, 0xC035, {"temp": 4610, "dump": 4867, "current1": 4353, "current2": 5638,
                        "ce_voltage": 5124, "re_voltage": 5381,
                        "result": 7, "errocode": 23}))

    # Glucose page, devType 1, cmd 0x39, count=1, distinct record bytes
    rec = bytearray((0xA0 + i) & 0xFF for i in range(16))
    rec[14] = 0x20
    rec[4:6] = aes_ofb_xor(GLUCOSE_KEY, ZERO_IV, (55).to_bytes(2, "little"))
    page = frame(0x39, bytes([1]) + (258).to_bytes(2, "little") + bytes(rec)
                 + (0).to_bytes(2, "little"))
    n, typ, records = parse_response(page, device_type=1)
    check("page39 header", (n, typ), (1, 0xC135))
    check("page39 record0 temp", records[0]["temp"], 41376)
    check("page39 record0 current", records[0]["current"], 11467)
    check("page39 record0 reindex", records[0]["reindex"], 0)
    check("page39 dev3 rejected", parse_response(page, device_type=3)[0], 0)

    # Dual (KS3) page, devType 3, cmd 0x3A, count=2, record bytes 0..23/24..47
    recs = bytes(range(24)) + bytes(range(24, 48))
    page3 = frame(0x3A, bytes([2]) + (100).to_bytes(2, "little") + recs
                  + (7).to_bytes(2, "little"))
    n, typ, records = parse_response(page3, device_type=3)
    n36, typ36, records36 = parse_response(
        frame(0x36, bytes([1]) + (100).to_bytes(2, "little") + bytes(range(16))
              + (7).to_bytes(2, "little")), device_type=1)
    check("cmd36 cached page", (n36, typ36, records36[0]["temp"]), (1, 0xC036, 256))

    check("dual page header", (n, typ), (2, 0xC136))
    check("dual rec0 temp", records[0]["temp"], 256)
    check("dual rec0 current2", records[0]["current2"], 1798)
    check("dual rec0 algorithm_ketone", records[0]["algorithm_ketone"], 4368)
    check("dual rec1 index", records[1]["index"], 101)
    check("dual page dev1 rejected", parse_response(page3, device_type=1)[0], 0)

    # SysInfo subtype 18 (NFC exam info)
    pay = bytes([18]) + bytes(0x41 + (i % 26) for i in range(42))
    n, typ, fields = parse_response(frame(0xF0, pay), device_type=1)
    check("sub18 header", (n, typ), (1, 0xC12B))
    check("sub18 SN", fields["SN"], "JKLMNOPQRSTUVWXYZABC")
    check("sub18 region", fields["region"], "EFG")
    check("sub18 usage_period", fields["usage_period"], 72)

    # SysInfo subtype 1 sensitivity string
    n, typ, fields = parse_response(frame(0xF0, bytes([1]) + b"1.27" + bytes(10)), 1)
    check("sub1 sens", fields["u16sens"], "1.27")
    check("sub1 dev3 rejected", parse_response(frame(0xF0, bytes([1]) + b"1.27"), 3)[0], 0)
    check("truncated sub3 rejected", parse_response(frame(0xF0, bytes([3]))),
          (-3, 0xC03B, None))
    check("empty appId rejected", derive_session_key(
        REGISTRATIONS["com.sisensing.sisensingcgm"], ""), None)
    n13, typ13, fields13 = parse_response(
        frame(0xF0, bytes([13, 1]) + bytes(range(0xA0, 0xAC))), device_type=1)
    check("sub13 ID_raw", fields13["ID_raw"], list(range(0xA0, 0xAC)))

    # Encrypted end-to-end: REGISTERED ack frame through decrypt+parse
    wire = aes_ofb_xor(MASTER_KEY, IV, frame(0xE2, b"\x00\x00"))
    check("e2e ack", parse_response(decrypt_frame(wire, True, IV)),
          parse_response(frame(0xE2, b"\x00\x00")))

    print()
    if FAILURES:
        print(f"{len(FAILURES)} FAILURE(S)")
        return 1
    print("all vectors pass")
    return 0


if __name__ == "__main__":
    sys.exit(main())
