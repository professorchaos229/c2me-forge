"""Read the compiler's own verdict out of an AMD OpenCL kernel binary.

The timing profile can say a kernel is slow; it cannot say why. The compiled code object can:
AMD embeds a msgpack metadata blob (PT_NOTE, NT_AMDGPU_METADATA) recording, per kernel, the
register counts, spill (scratch) usage and group segment size the compiler settled on -- and the
ELF text section says how big the instruction stream is. Between them these decide occupancy and
instruction-cache behaviour, which are the two ways a kernel gets slow that no amount of staring
at the OpenCL source will reveal.

    py tools/amdgpu_meta.py file.clbin [file2.clbin ...]

Occupancy: RDNA3 (gfx1100) has a 1536-entry VGPR file per SIMD in wave32; waves/SIMD is
floor(1536 / vgprs-rounded-up) capped at 16. Below ~4 the machine cannot hide memory latency.
Scratch ("private segment") above zero means spilled registers round-tripping through memory.
The L0 instruction cache is 32 KB per CU: a kernel whose machine code is megabytes reloads it
continuously.

The msgpack decoder below covers only what LLVM's emitter produces (maps, arrays, strings, ints)
rather than the full spec.
"""

import struct
import sys


def parse_msgpack(buf, pos):
    b = buf[pos]
    pos += 1
    if b <= 0x7F:
        return b, pos
    if 0x80 <= b <= 0x8F:
        return parse_map(buf, pos, b & 0x0F)
    if 0x90 <= b <= 0x9F:
        return parse_array(buf, pos, b & 0x0F)
    if 0xA0 <= b <= 0xBF:
        n = b & 0x1F
        return buf[pos:pos + n].decode("utf-8", "replace"), pos + n
    if b == 0xC0:
        return None, pos
    if b == 0xC2:
        return False, pos
    if b == 0xC3:
        return True, pos
    if b == 0xCC:
        return buf[pos], pos + 1
    if b == 0xCD:
        return struct.unpack_from(">H", buf, pos)[0], pos + 2
    if b == 0xCE:
        return struct.unpack_from(">I", buf, pos)[0], pos + 4
    if b == 0xCF:
        return struct.unpack_from(">Q", buf, pos)[0], pos + 8
    if b == 0xD0:
        return struct.unpack_from(">b", buf, pos)[0], pos + 1
    if b == 0xD1:
        return struct.unpack_from(">h", buf, pos)[0], pos + 2
    if b == 0xD2:
        return struct.unpack_from(">i", buf, pos)[0], pos + 4
    if b == 0xD9:
        n = buf[pos]
        return buf[pos + 1:pos + 1 + n].decode("utf-8", "replace"), pos + 1 + n
    if b == 0xDA:
        n = struct.unpack_from(">H", buf, pos)[0]
        return buf[pos + 2:pos + 2 + n].decode("utf-8", "replace"), pos + 2 + n
    if b == 0xDC:
        n = struct.unpack_from(">H", buf, pos)[0]
        return parse_array(buf, pos + 2, n)
    if b == 0xDE:
        n = struct.unpack_from(">H", buf, pos)[0]
        return parse_map(buf, pos + 2, n)
    if 0xE0 <= b:
        return b - 0x100, pos
    raise ValueError("unhandled msgpack byte 0x%02x at %d" % (b, pos - 1))


def parse_map(buf, pos, n):
    out = {}
    for _ in range(n):
        k, pos = parse_msgpack(buf, pos)
        v, pos = parse_msgpack(buf, pos)
        out[k] = v
    return out, pos


def parse_array(buf, pos, n):
    out = []
    for _ in range(n):
        v, pos = parse_msgpack(buf, pos)
        out.append(v)
    return out, pos


def read_elf(path):
    data = open(path, "rb").read()
    if data[:4] != b"\x7fELF":
        raise SystemExit("%s: not an ELF" % path)
    is64 = data[4] == 2
    if not is64:
        raise SystemExit("%s: 32-bit ELF unexpected" % path)
    e_shoff, = struct.unpack_from("<Q", data, 0x28)
    e_shentsize, = struct.unpack_from("<H", data, 0x3A)
    e_shnum, = struct.unpack_from("<H", data, 0x3C)
    e_shstrndx, = struct.unpack_from("<H", data, 0x3E)

    sections = []
    for i in range(e_shnum):
        off = e_shoff + i * e_shentsize
        name_off, stype = struct.unpack_from("<II", data, off)
        s_offset, = struct.unpack_from("<Q", data, off + 0x18)
        s_size, = struct.unpack_from("<Q", data, off + 0x20)
        sections.append((name_off, stype, s_offset, s_size))

    shstr_off = sections[e_shstrndx][2]

    def sec_name(name_off):
        end = data.index(b"\0", shstr_off + name_off)
        return data[shstr_off + name_off:end].decode()

    named = {sec_name(n): (o, s) for (n, t, o, s) in sections}
    return data, named


def notes(data, off, size):
    """Iterates (name, ntype, desc) over an ELF note section."""
    end = off + size
    while off < end:
        namesz, descsz, ntype = struct.unpack_from("<III", data, off)
        off += 12
        name = data[off:off + namesz - 1].decode("utf-8", "replace")
        off += (namesz + 3) & ~3
        desc = data[off:off + descsz]
        off += (descsz + 3) & ~3
        yield name, ntype, desc


def occupancy(vgprs):
    """Waves per SIMD on RDNA3 wave32: 1536 VGPRs per SIMD, allocated in units of 24."""
    if vgprs <= 0:
        return 16
    granule = 24
    allocated = ((vgprs + granule - 1) // granule) * granule
    return max(1, min(16, 1536 // allocated))


def main():
    for path in sys.argv[1:]:
        data, named = read_elf(path)
        text = named.get(".text", (0, 0))
        print("%s" % path)
        print("  ELF %d bytes, .text (machine code) %d bytes (%.1f KB)"
              % (len(data), text[1], text[1] / 1024.0))

        meta = None
        for name, ntype, desc in notes(data, *named.get(".note", (0, 0))):
            # NT_AMDGPU_METADATA == 32
            if name == "AMDGPU" and ntype == 32:
                meta, _ = parse_msgpack(desc, 0)
        if meta is None:
            print("  no AMDGPU metadata note found")
            continue

        for kern in meta.get("amdhsa.kernels", []):
            vgpr = kern.get(".vgpr_count", -1)
            agpr = kern.get(".agpr_count", 0)
            sgpr = kern.get(".sgpr_count", -1)
            spill_v = kern.get(".vgpr_spill_count", 0)
            spill_s = kern.get(".sgpr_spill_count", 0)
            scratch = kern.get(".private_segment_fixed_size", -1)
            lds = kern.get(".group_segment_fixed_size", -1)
            wavesize = kern.get(".wavefront_size", -1)
            waves = occupancy(vgpr)
            print("  kernel %s:" % kern.get(".name"))
            print("    vgprs=%d sgprs=%d agprs=%d wave%d" % (vgpr, sgpr, agpr, wavesize))
            print("    spills: vgpr=%d sgpr=%d, scratch=%d bytes/workitem, lds=%d bytes"
                  % (spill_v, spill_s, scratch, lds))
            print("    occupancy: %d waves/SIMD (of 16)" % waves)


if __name__ == "__main__":
    main()
