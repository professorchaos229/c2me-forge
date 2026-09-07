"""Count blocks of chosen kinds in a generated world, from its region files.

An approximate feature has to be judged on what it produces, not on whether the server stayed
up: ore placed per chunk, blobs of stone, patches of vegetation. This walks the region format
and the section palettes, counting the blocks whose id matches a substring, so two worlds
generated with a switch on and off can be compared on the thing the switch is supposed to keep.

Palette counting is exact and cheap: a section stores a palette and a packed index per block,
so the count per state is the histogram of the packed indices. Sections with a single-entry
palette carry no indices and are 4,096 of that state.

    py tools/count_blocks.py <world> [--match ore] [--top 30] [--per-chunk]

Prints the total per matching block id, and optionally the average per chunk.
"""

import collections
import os
import struct
import sys
import zlib

import numpy

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from diff_regions import root  # noqa: E402


def chunks(path):
    """Yields each chunk's decompressed NBT from one region file."""
    with open(path, "rb") as f:
        header = f.read(4096)
        if len(header) < 4096:
            return
        for i in range(0, 4096, 4):
            (entry,) = struct.unpack_from(">I", header, i)
            offset = entry >> 8
            if offset == 0:
                continue
            f.seek(offset * 4096)
            head = f.read(5)
            if len(head) < 5:
                continue
            (length,) = struct.unpack_from(">I", head, 0)
            compression = head[4]
            payload = f.read(length - 1)
            try:
                if compression == 2:
                    yield zlib.decompress(payload)
                elif compression == 1:
                    import gzip
                    yield gzip.decompress(payload)
            except Exception:
                continue


def section_counts(section, counts, match):
    states = section.get("block_states")
    if not isinstance(states, dict):
        return
    palette = states.get("palette")
    if not palette:
        return
    names = []
    for entry in palette:
        name = entry.get("Name", b"") if isinstance(entry, dict) else b""
        names.append(name.decode("utf-8", "replace") if isinstance(name, bytes) else str(name))
    data = states.get("data")
    if not data:
        # A single-entry palette fills the section.
        if match in names[0]:
            counts[names[0]] += 4096
        return
    if not any(match in n for n in names):
        return
    bits = max(4, (len(names) - 1).bit_length())
    per_long = 64 // bits
    mask = (1 << bits) - 1
    words = numpy.frombuffer(data, dtype=">i8").astype(numpy.uint64)
    shifts = numpy.arange(per_long, dtype=numpy.uint64) * numpy.uint64(bits)
    indices = ((words[:, None] >> shifts[None, :]) & numpy.uint64(mask)).reshape(-1)[:4096]
    hist = numpy.bincount(indices.astype(numpy.int64), minlength=len(names))
    for index, name in enumerate(names):
        if match in name and index < len(hist):
            counts[name] += int(hist[index])


def main(argv):
    world = argv[1]
    match = "ore"
    top = 30
    per_chunk = "--per-chunk" in argv
    for arg in argv[2:]:
        if arg.startswith("--match"):
            match = arg.split("=", 1)[1] if "=" in arg else argv[argv.index(arg) + 1]
        if arg.startswith("--top"):
            top = int(arg.split("=", 1)[1]) if "=" in arg else int(argv[argv.index(arg) + 1])
    region = os.path.join(world, "region")
    counts = collections.Counter()
    n_chunks = 0
    for name in sorted(os.listdir(region)):
        if not name.endswith(".mca"):
            continue
        for nbt in chunks(os.path.join(region, name)):
            try:
                chunk = root(nbt)
            except Exception:
                continue
            n_chunks += 1
            for section in chunk.get("sections", []):
                if isinstance(section, dict):
                    section_counts(section, counts, match)
    print("%s: %d chunks" % (world, n_chunks))
    total = sum(counts.values())
    for name, n in counts.most_common(top):
        line = "  %10d  %s" % (n, name)
        if per_chunk and n_chunks:
            line += "   (%.2f per chunk)" % (n / n_chunks)
        print(line)
    print("  %10d  TOTAL matching %r%s" % (total, match,
          "   (%.2f per chunk)" % (total / n_chunks) if per_chunk and n_chunks else ""))


if __name__ == "__main__":
    if len(sys.argv) < 2:
        raise SystemExit(__doc__)
    main(sys.argv)
