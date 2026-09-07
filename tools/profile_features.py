"""Attribute the features step's CPU time to the features that spend it.

profile_worldgen.py answers "which leaf frame" and "who calls X"; the features step needs a third
cut: for every sample taken under the features step, which feature was running. The production
runtime carries SRG member names (m_123456_), so nothing here keys on a method name: a feature is
identified by its *class*, the outermost frame under the step whose class is not one of the
plumbing classes every feature passes through. The share of the step each class takes is what
decides what is worth optimising, and the leaf frames under each say what it does with the time.

Usage:
    py tools/profile_features.py <recording.jfr | jfr-print-dump.txt> [--top 40] [--leaves 5]
                                 [--thread c2me-worker] [--root ChunkGenerator.m_213609_]

The root defaults to applyBiomeDecoration's SRG name in 1.20.1; pass --root applyBiomeDecoration
for a mapped runtime. A text file produced by `jfr print --stack-depth 64 --events
jdk.ExecutionSample` is accepted in place of the recording, which saves the minute the tool takes.
"""

import argparse
import collections
import os
import re
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from profile_worldgen import read_samples, short  # noqa: E402

FRAME = re.compile(r"^\s+(?:at\s+)?([\w$.<>]+\.[\w$<>]+)\(")
THREAD = re.compile(r'^\s*sampledThread\s*=\s*"([^"]*)"')

# Classes every feature's placement passes through; a sample's group is the first frame under the
# root whose class is none of these. Mixin handler frames are skipped too.
PLUMBING = (
    "ChunkGenerator", "PlacedFeature", "ConfiguredFeature", "Feature", "BiomeGenerationSettings",
    "WorldGenRegion", "PlacementContext", "PlacementModifier", "RepeatingPlacement",
    "StructureManager", "StructureStart", "ChunkStatus", "Registry", "Holder", "HolderSet",
    "Stream", "ReferencePipeline", "Spliterators", "ArrayList", "Iterator", "Optional",
    "Consumer", "Function", "MappedRegistry", "SectionPos", "ChunkPos", "BlockPos",
    "MutableBlockPos", "ForgeHooks", "EventBus", "ObjectArrayList", "Objects",
)


def read_dump(path, thread_filter):
    """Same shape as profile_worldgen.read_samples, from a saved `jfr print` dump."""
    frames = []
    thread = None
    in_stack = False
    with open(path, encoding="utf-8", errors="replace") as f:
        for line in f:
            if line.startswith("jdk.ExecutionSample"):
                if frames and (not thread_filter or (thread and thread_filter in thread)):
                    yield frames
                frames, thread, in_stack = [], None, False
                continue
            m = THREAD.match(line)
            if m:
                thread = m.group(1)
                continue
            if "stackTrace" in line:
                in_stack = True
                continue
            if in_stack:
                m = FRAME.match(line)
                if m:
                    frames.append(m.group(1))
                elif line.strip() in ("]", "}"):
                    in_stack = False
    if frames and (not thread_filter or (thread and thread_filter in thread)):
        yield frames


def class_of(frame):
    name = frame.rsplit(".", 1)[0]
    return name.rsplit(".", 1)[-1]


LIBRARY_PACKAGES = ("java.", "jdk.", "sun.", "com.google.common.", "it.unimi.", "org.apache.",
                    "net.minecraftforge.eventbus.", "com.mojang.datafixers.", "com.mojang.serialization.")


def is_plumbing(frame):
    if "$" in frame and ("handler$" in frame or "modify$" in frame or "redirect$" in frame):
        return True
    if frame.startswith(LIBRARY_PACKAGES):
        return True
    cls = class_of(frame)
    base = cls.split("$")[0]
    return base in PLUMBING


def group_of(frames, root):
    outer = list(reversed(frames))
    try:
        start = next(i for i, f in enumerate(outer) if root in f)
    except StopIteration:
        return None
    for f in outer[start + 1:]:
        if not is_plumbing(f):
            return f.rsplit(".", 1)[0]
    return "(plumbing only)"


def main(argv):
    ap = argparse.ArgumentParser()
    ap.add_argument("recording")
    ap.add_argument("--thread", default="c2me-worker")
    ap.add_argument("--root", default="ChunkGenerator.m_213609_")
    ap.add_argument("--top", type=int, default=40)
    ap.add_argument("--leaves", type=int, default=5)
    args = ap.parse_args(argv[1:])

    source = read_dump if args.recording.endswith(".txt") else read_samples
    total = 0
    under = 0
    groups = collections.Counter()
    leaves = collections.defaultdict(collections.Counter)
    for frames in source(args.recording, args.thread):
        total += 1
        name = group_of(frames, args.root)
        if name is None:
            continue
        under += 1
        groups[name] += 1
        leaves[name][frames[0]] += 1

    if total == 0:
        raise SystemExit("no samples on threads matching %r" % args.thread)
    print("thread filter %r: %d samples; under %r: %d (%.1f%% of worker time)"
          % (args.thread, total, args.root, under, 100.0 * under / max(1, total)))
    print()
    for name, n in groups.most_common(args.top):
        print("%6.2f%%  %6d  %s" % (100.0 * n / max(1, under), n, name))
        for leaf, m in leaves[name].most_common(args.leaves):
            print("             %5.1f%%   %s" % (100.0 * m / n, short(leaf, 100)))
    print()


if __name__ == "__main__":
    main(sys.argv)
