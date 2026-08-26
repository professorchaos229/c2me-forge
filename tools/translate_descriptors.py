"""Rewrite Yarn class paths inside Mixin annotation strings.

`translate.py` handles imports and the simple names that come with them. It does not touch
string literals, and Mixin puts fully-qualified class paths in strings all the time:

    @Inject(method = "getChunk(IILnet/minecraft/world/chunk/ChunkStatus;Z)L...;")
    @At(value = "INVOKE", target = "Lnet/minecraft/server/world/ChunkHolder;getLevel()I")
    @At(value = "NEW", target = "net/minecraft/util/math/random/LegacyRandomSource")

Every one of those compiles with a Yarn path in it and fails at class-transform time, on the
first world load, with a message about a target that could not be found. That is a long way from
the edit that caused it, so this closes the gap: same class map, slash form, applied to the
whole file rather than just the import block.

Only exact class paths are rewritten. A path with no mapping is left alone and reported, because
the alternative -- guessing at a prefix -- is how a descriptor ends up pointing at a class that
exists and is the wrong one.

    py tools/translate_descriptors.py <module> [--apply]
"""

import io
import json
import os
import re
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
MAP = json.load(io.open(os.path.join(ROOT, "tools", "yarn2moj.json"), encoding="utf-8"))

# Slash form of every mapping, longest first so a longer path is never partially matched by a
# shorter one that happens to be a prefix.
SLASH = sorted(
    ((y.replace(".", "/"), m.replace(".", "/")) for y, m in MAP.items()),
    key=lambda pair: -len(pair[0]),
)

# Anything under net/minecraft that still looks Yarn-shaped after rewriting.
YARN_LEFTOVER = re.compile(
    r"net/minecraft/(?:world/gen|world/chunk|server/world|util/math|util/collection|util/shape"
    r"|util/function|world/storage|world/tick|world/biome|registry|structure|nbt/scanner"
    r"|nbt/visitor|block|fluid|entity|datafixer|state)/[A-Za-z0-9_$/]*"
)


SOURCES = os.environ.get(
    "MC_SOURCES", os.path.join(os.path.dirname(ROOT), "mc-1.20.1-sources"))


def replace_path(text, yarn, moj):
    """
    Replace a class path only where it is a whole class path.

    A plain substring replace is wrong here and wrong quietly. Class paths nest: the map's
    net/minecraft/world/chunk/Chunk is a prefix of net/minecraft/world/chunk/ChunkAccess, so a
    substring replace turns the latter into .../ChunkAccessAccess -- a descriptor that names
    nothing, in a string the compiler does not check. Sorting by length does not help, because
    the longer path need not be in the map at all.

    A class path ends where an identifier character stops, so the replacement only fires when
    the next character is not one.
    """
    return re.sub(re.escape(yarn) + r"(?![A-Za-z0-9_$])", moj.replace("\\", "\\\\"), text)


def _index_sources():
    """Simple class name -> the one net/minecraft path that defines it, where there is one."""
    index = {}
    ambiguous = set()
    for base, _, files in os.walk(os.path.join(SOURCES, "net", "minecraft")):
        for name in files:
            if not name.endswith(".java"):
                continue
            simple = name[:-5]
            path = os.path.relpath(os.path.join(base, simple), SOURCES).replace("\\", "/")
            if simple in index and index[simple] != path:
                ambiguous.add(simple)
            index[simple] = path
    for simple in ambiguous:
        index.pop(simple, None)
    return index


SOURCE_INDEX = _index_sources() if os.path.isdir(SOURCES) else {}


def resolve_by_simple_name(path):
    """
    Repair a path whose class name is already Mojmap but whose package is still Yarn.

    The class map rewrites whole paths, so a descriptor naming a class the map does not carry
    comes out half-converted -- net/minecraft/server/world/ServerLevel, Yarn package, Mojang
    class. Rather than mapping package prefixes, which are genuinely many-to-many (Yarn's
    util/math holds Mojang's core.SectionPos and util.Mth), the simple name is looked up in the
    real sources. A name that resolves to exactly one file is certain; anything else is left
    alone and reported.
    """
    outer, _, inner = path.partition("$")
    simple = outer.rsplit("/", 1)[-1]
    resolved = SOURCE_INDEX.get(simple)
    if resolved is None:
        return None
    return resolved + ("$" + inner if inner else "")


def convert(module, apply_changes):
    root = os.path.join(ROOT, module, "src")
    touched = 0
    leftovers = {}
    for base, _, files in os.walk(root):
        for name in files:
            if not name.endswith(".java"):
                continue
            path = os.path.join(base, name)
            original = io.open(path, encoding="utf-8").read()
            text = original
            for yarn, moj in SLASH:
                if yarn in text:
                    text = replace_path(text, yarn, moj)
            # Second pass: paths the map did not carry, whose class name is already right.
            for hit in sorted(set(YARN_LEFTOVER.findall(text)), key=len, reverse=True):
                resolved = resolve_by_simple_name(hit)
                if resolved is not None and resolved != hit:
                    text = text.replace(hit, resolved)
            if text != original:
                touched += 1
                if apply_changes:
                    io.open(path, "w", encoding="utf-8", newline="\n").write(text)
            for hit in YARN_LEFTOVER.findall(text):
                leftovers.setdefault(hit, set()).add(os.path.relpath(path, ROOT))

    print("%s: %s %d files" % (module, "rewrote" if apply_changes else "would rewrite", touched))
    if leftovers:
        print("\nUNMAPPED class paths still in annotation strings (%d distinct):" % len(leftovers))
        for hit in sorted(leftovers):
            print("  %s" % hit)
            for where in sorted(leftovers[hit]):
                print("      %s" % where)


if __name__ == "__main__":
    convert(sys.argv[1], "--apply" in sys.argv)
