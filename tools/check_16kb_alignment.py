#!/usr/bin/env python3
"""Checks that APKs run on phones with 16 KB memory pages (Google Play requirement from Nov 2025
for apps targeting Android 15+).

Two things must hold for every 64-bit native library (lib/arm64-v8a, lib/x86_64) in the APK:
  1. Each ELF LOAD segment is aligned to at least 16 KB (p_align >= 0x4000).
  2. If the .so is stored uncompressed (so Android maps it straight from the APK), its data starts
     at a 16 KB boundary inside the zip.
32-bit libraries (armeabi-v7a, x86) are listed but never fail the check: 16 KB pages are 64-bit only.

Usage: check_16kb_alignment.py APK [APK ...]   Exit code 1 if any library fails.
Needs only the Python standard library, so it runs anywhere CI does.
"""
import struct
import sys
import zipfile

PAGE = 16 * 1024
CHECKED_ABIS = ("arm64-v8a", "x86_64")
PT_LOAD = 1


def min_load_alignment(elf: bytes):
    """Smallest p_align over the ELF's LOAD segments, or None if it has none / isn't ELF."""
    if elf[:4] != b"\x7fELF":
        return None
    is64 = elf[4] == 2
    endian = "<" if elf[5] == 1 else ">"
    if is64:
        phoff, = struct.unpack_from(endian + "Q", elf, 0x20)
        phentsize, phnum = struct.unpack_from(endian + "HH", elf, 0x36)
    else:
        phoff, = struct.unpack_from(endian + "I", elf, 0x1C)
        phentsize, phnum = struct.unpack_from(endian + "HH", elf, 0x2A)
    aligns = []
    for i in range(phnum):
        off = phoff + i * phentsize
        p_type, = struct.unpack_from(endian + "I", elf, off)
        if p_type != PT_LOAD:
            continue
        if is64:
            p_align, = struct.unpack_from(endian + "Q", elf, off + 0x30)
        else:
            p_align, = struct.unpack_from(endian + "I", elf, off + 0x1C)
        aligns.append(p_align)
    return min(aligns) if aligns else None


def data_offset(apk_file, info: zipfile.ZipInfo) -> int:
    """Where the entry's bytes start in the APK: after its local header, name and extra field."""
    apk_file.seek(info.header_offset)
    header = apk_file.read(30)
    name_len, extra_len = struct.unpack_from("<HH", header, 26)
    return info.header_offset + 30 + name_len + extra_len


def check(apk: str) -> bool:
    ok = True
    print(f"\n== {apk}")
    with zipfile.ZipFile(apk) as zf, open(apk, "rb") as raw:
        libs = [i for i in zf.infolist() if i.filename.startswith("lib/") and i.filename.endswith(".so")]
        if not libs:
            print("   no native libraries")
        for info in sorted(libs, key=lambda i: i.filename):
            abi = info.filename.split("/")[1]
            checked = abi in CHECKED_ABIS
            problems = []
            align = min_load_alignment(zf.read(info))
            if align is None:
                problems.append("not a readable ELF file")
            elif align < PAGE:
                problems.append(f"LOAD segments aligned to {align // 1024 or align} {'KB' if align >= 1024 else 'B'}, need 16 KB")
            stored = info.compress_type == zipfile.ZIP_STORED
            if stored and data_offset(raw, info) % PAGE:
                problems.append("stored uncompressed but not at a 16 KB boundary in the APK (zipalign -P 16)")
            if problems:
                tag = "FAIL" if checked else "skip (32-bit)"
                ok = ok and not checked
                print(f"   {tag:14} {info.filename}: {'; '.join(problems)}")
            else:
                print(f"   {'ok':14} {info.filename} ({'stored' if stored else 'compressed'})")
    return ok


def main(apks):
    if not apks:
        print(__doc__)
        return 2
    results = [check(a) for a in apks]
    if all(results):
        print("\nAll 64-bit native libraries are 16 KB page-size compatible.")
        return 0
    print("\nSome 64-bit native libraries are NOT 16 KB page-size compatible (see FAIL lines above).")
    return 1


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
