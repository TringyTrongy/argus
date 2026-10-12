"""Renames one symbol-version definition in a 64-bit little-endian ELF shared library, in place.

Used on the official ONNX Runtime 1.28.0 libonnxruntime.so: moonshine-voice's libmoonshine.so was
linked against ORT 1.23.2 and asks for OrtGetApiBase@VERS_1.23.2, while 1.28.0 defines VERS_1.28.0.
Android's linker matches version name and hash, so both are rewritten. The names must be the same
length, which keeps every offset in the file unchanged.

    python -I scripts/patch_elf_verdef.py <lib.so> VERS_1.28.0 VERS_1.23.2
"""
import struct
import sys

SHT_GNU_VERDEF = 0x6FFFFFFD


def elf_hash(name: bytes) -> int:
    h = 0
    for c in name:
        h = ((h << 4) + c) & 0xFFFFFFFF
        g = h & 0xF0000000
        if g:
            h ^= g >> 24
        h &= ~g & 0xFFFFFFFF
    return h


def patch(path: str, old: bytes, new: bytes) -> str:
    if len(old) != len(new):
        raise SystemExit("version names must be the same length")
    data = bytearray(open(path, "rb").read())
    if data[:4] != b"\x7fELF" or data[4] != 2 or data[5] != 1:
        raise SystemExit("not a 64-bit little-endian ELF file")
    (shoff,) = struct.unpack_from("<Q", data, 0x28)
    shentsize, shnum = struct.unpack_from("<HH", data, 0x3A)
    sections = []
    for i in range(shnum):
        _, typ, _, _, offset, size, link, info, _, _ = struct.unpack_from("<IIQQQQIIQQ", data, shoff + i * shentsize)
        sections.append((typ, offset, size, link, info))
    verdefs = [s for s in sections if s[0] == SHT_GNU_VERDEF]
    if not verdefs:
        raise SystemExit("no .gnu.version_d section")
    _, off, _, link, count = verdefs[0]
    dynstr = sections[link][1]
    found = []
    for _ in range(count):
        _, _, _, _, _, vd_aux, vd_next = struct.unpack_from("<HHHHIII", data, off)
        (vda_name,) = struct.unpack_from("<I", data, off + vd_aux)
        start = dynstr + vda_name
        end = data.index(b"\0", start)
        name = bytes(data[start:end])
        found.append(name.decode())
        if name == new:
            return f"already patched ({new.decode()})"
        if name == old:
            data[start:end] = new
            struct.pack_into("<I", data, off + 8, elf_hash(new))  # vd_hash
            open(path, "wb").write(data)
            return f"{old.decode()} -> {new.decode()}"
        if vd_next == 0:
            break
        off += vd_next
    raise SystemExit(f"{old.decode()} not defined; found {found}")


if __name__ == "__main__":
    if len(sys.argv) != 4:
        raise SystemExit(__doc__)
    print(patch(sys.argv[1], sys.argv[2].encode(), sys.argv[3].encode()))
