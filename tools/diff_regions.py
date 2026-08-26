"""Compare the generated terrain of two worlds, chunk by chunk.

The lock a worldgen step runs under has to cover every chunk that step writes. Too large and
generation serialises; too small and two threads write the same chunk, which does not throw --
it produces terrain that is subtly different each run. So "is it still correct" cannot be
answered by whether the server stayed up. It is answered by generating the same seed twice and
checking the results agree.

Comparing the .mca files byte for byte does not work. Chunks are stored at whatever sector was
free, in whatever order they were saved, so two identical worlds have different files. This
walks the region format instead -- the 1024-entry location table, then each chunk's length,
compression byte and zlib payload -- and compares the decompressed NBT of matching chunk
coordinates.

Fields that legitimately differ between two runs of the same seed are skipped by name at the
top level: InhabitedTime and LastUpdate are clocks, and isLightOn depends on when lighting
happened to finish. Everything else -- sections, palettes, block states, heightmaps, structure
starts, block entities -- must match.

    py tools/diff_regions.py worldA worldB [--limit N]

Exit status is 0 when every shared chunk matches.
"""

import gzip
import hashlib
import io
import os
import struct
import sys
import zlib

VOLATILE = {b"InhabitedTime", b"LastUpdate", b"isLightOn"}

TAG_END, TAG_BYTE, TAG_SHORT, TAG_INT, TAG_LONG = 0, 1, 2, 3, 4
TAG_FLOAT, TAG_DOUBLE, TAG_BYTE_ARRAY, TAG_STRING = 5, 6, 7, 8
TAG_LIST, TAG_COMPOUND, TAG_INT_ARRAY, TAG_LONG_ARRAY = 9, 10, 11, 12

FIXED = {TAG_BYTE: 1, TAG_SHORT: 2, TAG_INT: 4, TAG_LONG: 8, TAG_FLOAT: 4, TAG_DOUBLE: 8}


def skip_payload(data, i, kind):
    """Advance past one payload, returning the new offset."""
    if kind in FIXED:
        return i + FIXED[kind]
    if kind == TAG_BYTE_ARRAY:
        (n,) = struct.unpack_from(">i", data, i)
        return i + 4 + n
    if kind == TAG_STRING:
        (n,) = struct.unpack_from(">H", data, i)
        return i + 2 + n
    if kind == TAG_INT_ARRAY:
        (n,) = struct.unpack_from(">i", data, i)
        return i + 4 + n * 4
    if kind == TAG_LONG_ARRAY:
        (n,) = struct.unpack_from(">i", data, i)
        return i + 4 + n * 8
    if kind == TAG_LIST:
        element = data[i]
        (n,) = struct.unpack_from(">i", data, i + 1)
        i += 5
        for _ in range(n):
            i = skip_payload(data, i, element)
        return i
    if kind == TAG_COMPOUND:
        while data[i] != TAG_END:
            kind2 = data[i]
            (namelen,) = struct.unpack_from(">H", data, i + 1)
            i = skip_payload(data, i + 3 + namelen, kind2)
        return i + 1
    raise ValueError("unknown tag %d" % kind)


def stable_digest(nbt):
    """Hash a chunk's root compound, skipping the fields that are clocks rather than terrain."""
    # Root is a TAG_Compound with an (unnamed) name; step over the header.
    (namelen,) = struct.unpack_from(">H", nbt, 1)
    i = 3 + namelen
    parts = []
    while nbt[i] != TAG_END:
        kind = nbt[i]
        (namelen,) = struct.unpack_from(">H", nbt, i + 1)
        name = nbt[i + 3:i + 3 + namelen]
        start = i + 3 + namelen
        end = skip_payload(nbt, start, kind)
        if name not in VOLATILE:
            parts.append(name + bytes([kind]) + nbt[start:end])
        i = end
    parts.sort()
    return hashlib.sha256(b"".join(parts)).hexdigest()


def read_region(path, digest=None):
    """{(chunk_x, chunk_z): digest} for one .mca."""
    digest = digest or stable_digest
    name = os.path.basename(path).split(".")
    rx, rz = int(name[1]), int(name[2])
    with io.open(path, "rb") as handle:
        data = handle.read()
    if len(data) < 4096:
        return {}
    out = {}
    for index in range(1024):
        entry = struct.unpack_from(">I", data, index * 4)[0]
        offset, sectors = entry >> 8, entry & 0xFF
        if not offset or not sectors:
            continue
        base = offset * 4096
        if base + 5 > len(data):
            continue
        (length,) = struct.unpack_from(">i", data, base)
        compression = data[base + 4]
        payload = data[base + 5:base + 4 + length]
        try:
            if compression == 1:
                nbt = gzip.decompress(payload)
            elif compression == 2:
                nbt = zlib.decompress(payload)
            elif compression == 3:
                nbt = payload
            else:
                continue
        except (zlib.error, OSError):
            continue
        out[(rx * 32 + index % 32, rz * 32 + index // 32)] = digest(nbt)
    return out


def read_world(world, digest=None):
    region = os.path.join(world, "region")
    chunks = {}
    if os.path.isdir(region):
        for name in sorted(os.listdir(region)):
            if name.endswith(".mca"):
                chunks.update(read_region(os.path.join(region, name), digest))
    return chunks


def main(a, b, limit, digest):
    left, right = read_world(a, digest), read_world(b, digest)
    shared = sorted(set(left) & set(right))
    if not shared:
        print("no chunks in common -- nothing was compared")
        return 2
    differing = [pos for pos in shared if left[pos] != right[pos]]
    print("%s: %d chunks\n%s: %d chunks\nshared: %d, differing: %d"
          % (a, len(left), b, len(right), len(shared), len(differing)))
    for pos in differing[:limit]:
        print("  differs at chunk %d, %d" % pos)
    if len(differing) > limit:
        print("  ... and %d more" % (len(differing) - limit))
    only = (set(left) ^ set(right))
    if only:
        print("%d chunks present in only one world (not compared)" % len(only))
    return 1 if differing else 0


# ---------------------------------------------------------------------------
# Terrain-only comparison
#
# A chunk's `sections` list holds block_states and biomes -- the terrain -- but also BlockLight
# and SkyLight, which are recomputed data, not generation output. Lighting finishes
# asynchronously, so two runs of one seed routinely save different light for identical terrain.
# Hashing whole sections therefore reports a difference that is not one. This reads the section
# list and hashes block_states and biomes alone.
# ---------------------------------------------------------------------------

def parse(data, i, kind):
    """Minimal NBT reader: returns (value, next offset)."""
    if kind == TAG_BYTE:
        return data[i], i + 1
    if kind in (TAG_SHORT, TAG_INT, TAG_LONG, TAG_FLOAT, TAG_DOUBLE):
        return data[i:i + FIXED[kind]], i + FIXED[kind]
    if kind == TAG_BYTE_ARRAY:
        (n,) = struct.unpack_from(">i", data, i)
        return data[i + 4:i + 4 + n], i + 4 + n
    if kind == TAG_STRING:
        (n,) = struct.unpack_from(">H", data, i)
        return data[i + 2:i + 2 + n], i + 2 + n
    if kind in (TAG_INT_ARRAY, TAG_LONG_ARRAY):
        (n,) = struct.unpack_from(">i", data, i)
        width = 4 if kind == TAG_INT_ARRAY else 8
        return data[i + 4:i + 4 + n * width], i + 4 + n * width
    if kind == TAG_LIST:
        element = data[i]
        (n,) = struct.unpack_from(">i", data, i + 1)
        i += 5
        items = []
        for _ in range(n):
            value, i = parse(data, i, element)
            items.append(value)
        return items, i
    if kind == TAG_COMPOUND:
        out = {}
        while data[i] != TAG_END:
            kind2 = data[i]
            (namelen,) = struct.unpack_from(">H", data, i + 1)
            name = data[i + 3:i + 3 + namelen].decode("utf-8", "replace")
            out[name], i = parse(data, i + 3 + namelen, kind2)
        return out, i + 1
    raise ValueError("unknown tag %d" % kind)


def root(nbt):
    (namelen,) = struct.unpack_from(">H", nbt, 1)
    value, _ = parse(nbt, 3 + namelen, TAG_COMPOUND)
    return value


def terrain_digest(nbt):
    """Hash only block_states and biomes, per section, in Y order."""
    chunk = root(nbt)
    parts = []
    for section in chunk.get("sections", []):
        if not isinstance(section, dict):
            continue
        y = section.get("Y", b"")
        parts.append(repr((y, section.get("block_states"), section.get("biomes"))).encode())
    return hashlib.sha256(b"|".join(parts)).hexdigest()


if __name__ == "__main__":
    args = [a for a in sys.argv[1:] if not a.startswith("--")]
    if len(args) < 2:
        raise SystemExit(__doc__)
    n = 20
    for arg in sys.argv[1:]:
        if arg.startswith("--limit"):
            n = int(arg.split("=", 1)[1])
    sys.exit(main(args[0], args[1], n,
                  terrain_digest if "--terrain" in sys.argv else stable_digest))
