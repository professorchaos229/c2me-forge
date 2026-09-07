"""Say WHAT differs between two copies of a chunk, not just that something does.

diff_regions.py answers "are these worlds the same". When they are not, the useful question is
which part of generation disagreed -- base terrain, ores, features, structures -- because that
names the step to suspect. This reports, for differing chunks: whether the difference is inside
or outside a given chunk-coordinate box, which section Y levels differ, and which block types
appear in one copy and not the other.

    py tools/diff_detail.py <worldA> <worldB> [--box x0,z0,x1,z1] [--chunks N]

A difference confined to feature-placed blocks (ores, plants, structure pieces) points at
placement order. A difference in the stone/deepslate shell points at the density path.
"""

import io
import os
import struct
import sys
import zlib
import collections

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from diff_regions import root, TAG_COMPOUND  # noqa: E402


def read_region_chunks(path):
    """Yields (cx, cz, decompressed_nbt) for every present chunk in a region file."""
    name = os.path.basename(path).split(".")
    rx, rz = int(name[1]), int(name[2])
    with io.open(path, "rb") as fh:
        header = fh.read(4096)
        if len(header) < 4096:
            return
        for i in range(1024):
            (loc,) = struct.unpack_from(">I", header, i * 4)
            offset, count = loc >> 8, loc & 0xFF
            if not offset:
                continue
            fh.seek(offset * 4096)
            blob = fh.read(count * 4096)
            if len(blob) < 5:
                continue
            (length,) = struct.unpack_from(">i", blob, 0)
            scheme = blob[4]
            payload = blob[5:4 + length]
            try:
                if scheme == 1:
                    data = zlib.decompress(payload, 47)
                elif scheme == 2:
                    data = zlib.decompress(payload)
                elif scheme == 3:
                    data = payload
                else:
                    continue
            except Exception:
                continue
            yield rx * 32 + (i % 32), rz * 32 + (i // 32), data


def load(world):
    out = {}
    region = os.path.join(world, "region")
    for entry in os.listdir(region):
        if entry.endswith(".mca"):
            for cx, cz, data in read_region_chunks(os.path.join(region, entry)):
                out[(cx, cz)] = data
    return out


def palette_names(section):
    states = section.get("block_states")
    if not isinstance(states, dict):
        return []
    names = []
    for entry in states.get("palette", []):
        if isinstance(entry, dict):
            name = entry.get("Name")
            if isinstance(name, (bytes, bytearray)):
                names.append(name.decode("utf-8", "replace"))
    return names


def main():
    args = [a for a in sys.argv[1:] if not a.startswith("--")]
    if len(args) < 2:
        raise SystemExit(__doc__)
    box = None
    limit = 6
    for a in sys.argv[1:]:
        if a.startswith("--box"):
            box = [int(v) for v in a.split("=", 1)[1].split(",")]
        if a.startswith("--chunks"):
            limit = int(a.split("=", 1)[1])

    A, B = load(args[0]), load(args[1])
    shared = sorted(set(A) & set(B))

    inside = outside = 0
    differing = []
    for key in shared:
        if A[key] == B[key]:
            continue
        ca, cb = root(A[key]), root(B[key])
        secs_a = {bytes(s.get("Y", b"")): s for s in ca.get("sections", []) if isinstance(s, dict)}
        secs_b = {bytes(s.get("Y", b"")): s for s in cb.get("sections", []) if isinstance(s, dict)}
        bad = []
        for y in sorted(set(secs_a) | set(secs_b)):
            sa, sb = secs_a.get(y, {}), secs_b.get(y, {})
            if sa.get("block_states") != sb.get("block_states"):
                yv = struct.unpack(">b", y)[0] if len(y) == 1 else "?"
                bad.append((yv, set(palette_names(sa)), set(palette_names(sb))))
        if not bad:
            continue  # differed only outside block_states (biomes, entities, bookkeeping)
        if box and box[0] <= key[0] <= box[2] and box[1] <= key[1] <= box[3]:
            inside += 1
        else:
            outside += 1
        differing.append((key, bad))

    print("shared %d, differing in block_states %d" % (len(shared), len(differing)))
    if box:
        print("  inside box  %d" % inside)
        print("  outside box %d" % outside)

    ylevels = collections.Counter()
    onlyA, onlyB = collections.Counter(), collections.Counter()
    for _, bad in differing:
        for yv, pa, pb in bad:
            ylevels[yv] += 1
            for n in pa - pb:
                onlyA[n] += 1
            for n in pb - pa:
                onlyB[n] += 1

    print("\nsection Y levels that differ (top 12):")
    for y, n in ylevels.most_common(12):
        print("  Y=%-4s %d chunks" % (y, n))

    print("\nblock types present only in A (top 12):")
    for n, c in onlyA.most_common(12):
        print("  %5d  %s" % (c, n))
    print("\nblock types present only in B (top 12):")
    for n, c in onlyB.most_common(12):
        print("  %5d  %s" % (c, n))

    print("\nfirst %d differing chunks:" % limit)
    for key, bad in differing[:limit]:
        print("  chunk %s: Y levels %s" % (key, [y for y, _, _ in bad][:8]))


if __name__ == "__main__":
    main()
