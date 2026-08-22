"""Rewrite Yarn-named Minecraft references to Mojmap in a source tree.

Rewrites `import net.minecraft.X;` via the validated map and renames the corresponding
simple names throughout the file. Files still holding unmapped net.minecraft imports are
reported -- those are either missing map entries or classes with no 1.20.1 counterpart,
and both need a human decision rather than a rename.

Usage: py translate.py <dir> [--apply]
"""
import json, os, re, sys, collections

SCRATCH = os.path.dirname(os.path.abspath(__file__))
MAP = json.load(open(os.path.join(SCRATCH, "yarn2moj.json"), encoding="utf-8"))
NO_1201 = json.load(open(os.path.join(SCRATCH, "no_1201.json"), encoding="utf-8"))

IMPORT_RE = re.compile(r"^import\s+(static\s+)?(net\.minecraft\.[A-Za-z0-9_.]+)\s*;", re.M)

MC_SRC = r"S:\claude_code\c2me\mc-1.20.1-sources"
_seen = {}


def already_mojmap(fqn):
    """True if this FQN resolves against the real 1.20.1 Mojmap sources.

    Handles inner classes and static member imports by walking prefixes, so
    net.minecraft.world.level.chunk.ChunkStatus.ChunkType resolves via ChunkStatus.
    """
    if fqn in _seen:
        return _seen[fqn]
    parts = fqn.split(".")
    hit = False
    for i in range(len(parts), 2, -1):
        if os.path.exists(os.path.join(MC_SRC, *parts[:i]) + ".java"):
            hit = True
            break
    _seen[fqn] = hit
    return hit

target = sys.argv[1]
apply_changes = "--apply" in sys.argv

unmapped = collections.Counter()
blocked = collections.defaultdict(list)
changed_files = 0

for dirpath, _, files in os.walk(target):
    for f in files:
        if not f.endswith(".java"):
            continue
        p = os.path.join(dirpath, f)
        src = open(p, encoding="utf-8", errors="replace").read()
        orig = src
        rel = os.path.relpath(p, target).replace("\\", "/")

        renames = {}
        for m in IMPORT_RE.finditer(src):
            fqn = m.group(2)
            if fqn in NO_1201:
                blocked[rel].append(fqn)
                continue
            if fqn not in MAP:
                if not already_mojmap(fqn):
                    unmapped[fqn] += 1
                continue
            new = MAP[fqn]
            if new != fqn:
                renames[fqn] = new

        for old_fqn, new_fqn in renames.items():
            src = src.replace(f"import {old_fqn};", f"import {new_fqn};")
            src = src.replace(f"import static {old_fqn}", f"import static {new_fqn}")
            old_s, new_s = old_fqn.rsplit(".", 1)[-1], new_fqn.rsplit(".", 1)[-1]
            if old_s != new_s:
                # Negative lookbehind on '.': a qualified reference such as
                # DensityFunctions.Spline names a *different* type from a bare Spline, and
                # renaming it silently produces a class that does not exist. Inner-class
                # renames are handled separately by inner_map.py.
                src = re.sub(rf"(?<![.\w]){re.escape(old_s)}\b", new_s, src)
            # Fully-qualified in-body uses. Must be boundary-anchored: a plain substring
            # replace turns net.minecraft.world.chunk.ChunkStatus into
            # net.minecraft.world.level.chunk.ChunkAccessStatus via the Chunk -> ChunkAccess entry.
            src = re.sub(re.escape(old_fqn) + r"", new_fqn, src)

        if src != orig:
            changed_files += 1
            if apply_changes:
                open(p, "w", encoding="utf-8", newline="\n").write(src)

print(f"{'rewrote' if apply_changes else 'would rewrite'}: {changed_files} files")
if unmapped:
    print(f"\nUNMAPPED net.minecraft imports ({len(unmapped)} distinct):")
    for fqn, n in unmapped.most_common():
        print(f"  x{n:<3} {fqn}")
if blocked:
    print(f"\nFILES USING CLASSES WITH NO 1.20.1 COUNTERPART ({len(blocked)}):")
    for rel, fqns in sorted(blocked.items()):
        print(f"  {rel}")
        for q in sorted(set(fqns)):
            print(f"      {q}   [{NO_1201[q]}]")
