"""Give @Accessor/@Invoker annotations their Mojmap member names.

The C2ME-side method name (getWorld, invokeUpdateHolderMap, ...) is stable across the
Yarn and Mojmap trees, so it is a reliable join key: pair the upstream accessor file with
c2meF's translation, and for each shared method copy c2meF's annotation value over.
Methods with no counterpart are reported for manual resolution against the MC sources.

Usage: py fix_accessors.py [--apply]
"""
import os, re, sys, json

UP = r"S:\claude_code\c2me\c2me-forge-1201\c2me-base\src\main\java\com\ishland\c2me\base\mixin\access"
FG = r"S:\claude_code\c2me\c2meF-reference\c2me_base\src\main\java\com\ishland\c2me\base\mixin\access"

# 1.21 Yarn renamed some classes; c2meF still has the 0.2.0-era filenames.
ALIASES = {
    "IChunkLevelManager": "IChunkTicketManager",
    "IChunkLevelManagerNearbyChunkTicketUpdater": "IChunkTicketManagerNearbyChunkTicketUpdater",
}

APPLY = "--apply" in sys.argv

# @Accessor / @Invoker optionally with ("name"), then a method signature ending in ;
DECL = re.compile(
    r"@(Accessor|Invoker)(?:\(\s*(?:value\s*=\s*)?\"([^\"]*)\"\s*\))?\s*"
    r"(?:@[A-Za-z0-9_.]+(?:\([^)]*\))?\s*)*"
    r"([A-Za-z0-9_<>\[\],.?\s]+?)\s+([A-Za-z0-9_]+)\s*\(",
    re.S,
)


def parse(path):
    """method name -> (annotation kind, explicit member name or None)"""
    out = {}
    if not os.path.exists(path):
        return out
    src = open(path, encoding="utf-8", errors="replace").read()
    for m in DECL.finditer(src):
        kind, member, _ret, method = m.group(1), m.group(2), m.group(3), m.group(4)
        out[method] = (kind, member)
    return out


fixed, manual = 0, []
for f in sorted(os.listdir(UP)):
    if not f.endswith(".java"):
        continue
    name = f[:-5]
    fg_name = ALIASES.get(name, name)
    fg_path = os.path.join(FG, fg_name + ".java")
    up_path = os.path.join(UP, f)
    fg_decls = parse(fg_path)
    up_decls = parse(up_path)
    if not up_decls:
        continue

    src = open(up_path, encoding="utf-8", errors="replace").read()
    orig = src
    for method, (kind, cur) in up_decls.items():
        if method not in fg_decls:
            manual.append(f"{name}.{method}  ({kind}, yarn name: {cur or 'inferred'})")
            continue
        fg_kind, fg_member = fg_decls[method]
        # Mojmap member name: explicit in c2meF, else inferred from the method name there
        if fg_member is None:
            continue  # inference works in both trees, nothing to pin
        if cur == fg_member:
            continue
        # replace this method's annotation with the explicit Mojmap name
        pat = re.compile(
            r"@" + kind + r"(?:\(\s*(?:value\s*=\s*)?\"[^\"]*\"\s*\))?(\s*"
            r"(?:@[A-Za-z0-9_.]+(?:\([^)]*\))?\s*)*"
            r"[A-Za-z0-9_<>\[\],.?\s]+?\s+" + re.escape(method) + r"\s*\()",
            re.S,
        )
        src, n = pat.subn(f'@{kind}("{fg_member}")' + r"\1", src, count=1)
        if n:
            fixed += 1

    if src != orig and APPLY:
        open(up_path, "w", encoding="utf-8", newline="\n").write(src)

print(f"{'pinned' if APPLY else 'would pin'} {fixed} accessor/invoker names from c2meF")
print(f"\nno c2meF counterpart -- resolve against MC sources ({len(manual)}):")
for x in manual:
    print("   ", x)
