"""Count the chunks actually written in a world's region files.

Region-file size is a poor proxy for progress: a .mca is created at 8 KB the moment its first
chunk is touched, and grows in 4 KB sectors, so a directory listing says little about how many
chunks are really there.

The first 4096 bytes of a .mca are 1024 location entries, one per chunk in the 32x32 region:
three bytes of sector offset and one of sector count, big-endian. A zero entry means the chunk
was never written. Counting the non-zero entries is exact, needs no NBT parsing, and is safe to
run against a live server -- a torn read costs at most one chunk of accuracy in a number that is
already in the thousands.

    py tools/count_chunks.py run/c2me-test          -> total
    py tools/count_chunks.py run/c2me-test --watch  -> a sample every 10s, with the rate between
                                                       samples, until the count stops moving
"""

import io
import os
import struct
import sys
import time


def count(world):
    region = os.path.join(world, "region")
    if not os.path.isdir(region):
        return 0
    total = 0
    for name in os.listdir(region):
        if not name.endswith(".mca"):
            continue
        path = os.path.join(region, name)
        try:
            with io.open(path, "rb") as handle:
                header = handle.read(4096)
        except OSError:
            continue
        if len(header) < 4096:
            continue
        for i in range(0, 4096, 4):
            offset = struct.unpack(">I", header[i:i + 4])[0] >> 8
            if offset:
                total += 1
    return total


def watch(world, interval=10.0, quiet_samples=3):
    start = time.time()
    previous, unchanged = count(world), 0
    print("%6.1fs  %7d chunks" % (0.0, previous))
    while unchanged < quiet_samples:
        time.sleep(interval)
        now, current = time.time() - start, count(world)
        delta = current - previous
        print("%6.1fs  %7d chunks  %+7d  %8.1f chunks/s"
              % (now, current, delta, delta / interval))
        unchanged = unchanged + 1 if delta == 0 else 0
        previous = current
    print("quiescent at %d chunks after %.1fs" % (previous, time.time() - start))
    return previous


if __name__ == "__main__":
    args = [a for a in sys.argv[1:] if not a.startswith("--")]
    target = args[0] if args else os.path.join("run", "c2me-test")
    if "--watch" in sys.argv:
        watch(target)
    else:
        print(count(target))
