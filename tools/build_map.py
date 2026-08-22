"""Derive a Yarn -> Mojmap class map by pairing same-named source files between
upstream C2ME (Yarn) and the c2meF Forge port (Mojmap).

Files with the same path under com/ishland/c2me/ are the same file, so their
net.minecraft imports correspond as sets. Seeded with @Mixin-target pairs (a strong
1:1 signal), then iteratively: any pair whose unresolved imports reduce to exactly one
on each side yields a new mapping. Repeat to fixpoint.
"""
import os, re, sys, json
from collections import defaultdict

UP = r"S:\claude_code\c2me\c2me-forge-1201"
FG = r"S:\claude_code\c2me\c2meF-reference"
PKG = os.path.join("com", "ishland", "c2me")

IMPORT_RE = re.compile(r"^import\s+(static\s+)?(net\.minecraft\.[A-Za-z0-9_.]+);", re.M)
MIXIN_RE = re.compile(r"@Mixin\(\s*(?:value\s*=\s*)?\{?\s*([A-Za-z0-9_.]+)\.class")


def index(root):
    """map: relative path under com/ishland/c2me -> absolute file"""
    out = {}
    for dirpath, _, files in os.walk(root):
        for f in files:
            if not f.endswith(".java"):
                continue
            p = os.path.join(dirpath, f)
            i = p.find(PKG)
            if i < 0:
                continue
            rel = p[i + len(PKG):].replace("\\", "/").lstrip("/")
            # strip the leading module-ish segment differences: key on the rest
            out.setdefault(rel, p)
    return out


def imports(path):
    try:
        s = open(path, encoding="utf-8", errors="replace").read()
    except OSError:
        return set(), None
    imps = {m.group(2) for m in IMPORT_RE.finditer(s)}
    mx = MIXIN_RE.search(s)
    return imps, (mx.group(1) if mx else None)


up_idx, fg_idx = index(UP), index(FG)
common = sorted(set(up_idx) & set(fg_idx))
print(f"matched files: {len(common)}", file=sys.stderr)

pairs = []
mapping = {}

for rel in common:
    ui, umx = imports(up_idx[rel])
    fi, fmx = imports(fg_idx[rel])
    if not ui or not fi:
        continue
    # strong seed: @Mixin target simple names -> their fully-qualified imports
    if umx and fmx:
        uq = [x for x in ui if x.rsplit(".", 1)[-1] == umx.split(".")[0]]
        fq = [x for x in fi if x.rsplit(".", 1)[-1] == fmx.split(".")[0]]
        if len(uq) == 1 and len(fq) == 1:
            mapping[uq[0]] = fq[0]
    pairs.append((ui, fi))

# identical fully-qualified names map to themselves
for ui, fi in pairs:
    for x in ui & fi:
        mapping[x] = x

changed = True
rounds = 0
while changed and rounds < 40:
    changed, rounds = False, rounds + 1
    for ui, fi in pairs:
        ur = {x for x in ui if x not in mapping}
        fr = fi - set(mapping.values())
        if len(ur) == 1 and len(fr) == 1:
            mapping[next(iter(ur))] = next(iter(fr))
            changed = True

print(f"rounds: {rounds}", file=sys.stderr)
print(f"mappings: {len(mapping)}", file=sys.stderr)
nontrivial = {k: v for k, v in mapping.items() if k != v}
print(f"non-identity: {len(nontrivial)}", file=sys.stderr)

out = os.path.join(os.path.dirname(os.path.abspath(__file__)), "yarn2moj.json")
json.dump(mapping, open(out, "w", encoding="utf-8"), indent=1, sort_keys=True)
print(out)
for k in sorted(nontrivial):
    print(f"{k} -> {nontrivial[k]}")
