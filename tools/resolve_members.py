"""Resolve @Accessor/@Invoker member names against the real 1.20.1 Mojmap sources.

For each accessor the C2ME method name encodes the Yarn member name (getStartX -> startX)
and the signature gives the type. Candidates are the target class's fields/methods with a
matching type; among those the closest name wins. Ambiguous or typeless cases are reported
rather than guessed.

Usage: py resolve_members.py <accessor-dir> [--apply]
"""
import os, re, sys, difflib

MC = r"S:\claude_code\c2me\mc-1.20.1-sources"
APPLY = "--apply" in sys.argv
ACC_DIR = sys.argv[1]

MIXIN_RE = re.compile(r"@Mixin\(\s*(?:value\s*=\s*)?\{?\s*([A-Za-z0-9_.]+)\.class")
IMPORT_RE = re.compile(r"^import\s+(?:static\s+)?([A-Za-z0-9_.]+)\s*;", re.M)
DECL = re.compile(
    r"@(Accessor|Invoker)(?:\(\s*(?:value\s*=\s*)?\"([^\"]*)\"\s*\))?\s*"
    r"((?:[A-Za-z0-9_<>\[\],.?]|\s)+?)\s+([A-Za-z0-9_]+)\s*\(([^)]*)\)",
    re.S,
)
FIELD = re.compile(
    r"^\s*(?:public |private |protected )?(?:static )?(?:final )?(?:volatile )?(?:transient )?"
    r"((?:[A-Za-z0-9_.]|<[^;=]*>|\[\])+)\s+([A-Za-z0-9_]+)\s*(?:=|;)", re.M)
METHOD = re.compile(
    r"^\s*(?:public |private |protected )?(?:static )?(?:final )?(?:synchronized )?"
    r"((?:[A-Za-z0-9_.]|<[^;{]*>|\[\])+)\s+([A-Za-z0-9_]+)\s*\(([^)]*)\)\s*\{", re.M)


def simple(t):
    t = t.strip().split("<")[0].strip()
    return t.rsplit(".", 1)[-1]


def resolve_class(src):
    m = MIXIN_RE.search(src)
    if not m:
        return None
    target = m.group(1)
    root = target.split(".")[0]
    for imp in IMPORT_RE.findall(src):
        if imp.rsplit(".", 1)[-1] == root:
            return imp, target.split(".")[1:]
    return None


def class_body(fqn, inners):
    p = os.path.join(MC, *fqn.split(".")) + ".java"
    if not os.path.exists(p):
        return None
    src = open(p, encoding="utf-8", errors="replace").read()
    for inner in inners:
        m = re.search(r"(?:class|interface|record|enum)\s+" + re.escape(inner) + r"\b", src)
        if not m:
            return None
        i = src.find("{", m.end())
        depth, j = 0, i
        while j < len(src):
            if src[j] == "{":
                depth += 1
            elif src[j] == "}":
                depth -= 1
                if depth == 0:
                    break
            j += 1
        src = src[i:j]
    return src


results, unresolved = [], []
for f in sorted(os.listdir(ACC_DIR)):
    if not f.endswith(".java"):
        continue
    path = os.path.join(ACC_DIR, f)
    src = open(path, encoding="utf-8", errors="replace").read()
    rc = resolve_class(src)
    if not rc:
        continue
    fqn, inners = rc
    body = class_body(fqn, inners)
    if body is None:
        unresolved.append(f"{f}: target {fqn}{'.'+'.'.join(inners) if inners else ''} not found")
        continue

    fields = [(n, simple(t)) for t, n in FIELD.findall(body)]
    methods = [(n, simple(t), a) for t, n, a in METHOD.findall(body)]
    out = src
    for kind, explicit, ret, method, args in DECL.findall(src):
        ret_s = simple(ret)
        # Yarn-ish member name implied by the C2ME accessor name
        guess = explicit or re.sub(r"^(get|set|is|invoke)", "", method)
        guess = guess[:1].lower() + guess[1:] if guess else guess
        if kind == "Accessor":
            is_setter = method.startswith("set")
            want = simple(args.split()[0]) if is_setter and args.strip() else ret_s
            cands = [n for n, t in fields if t == want]
        else:
            nargs = len([a for a in args.split(",") if a.strip()])
            cands = [n for n, t, a in methods
                     if t == ret_s and len([x for x in a.split(",") if x.strip()]) == nargs]
        if not cands:
            unresolved.append(f"{f}: {kind} {method} -> no {'field' if kind=='Accessor' else 'method'} matching type")
            continue
        best = difflib.get_close_matches(guess, cands, n=1, cutoff=0.0)[0]
        if len(cands) > 1 and difflib.SequenceMatcher(None, guess.lower(), best.lower()).ratio() < 0.5:
            unresolved.append(f"{f}: {kind} {method} (yarn ~{guess}) ambiguous: {cands}")
            continue
        if best == explicit:
            continue
        pat = re.compile(r"@" + kind + r"(?:\(\s*(?:value\s*=\s*)?\"[^\"]*\"\s*\))?(\s*"
                         r"(?:[A-Za-z0-9_<>\[\],.?]|\s)+?\s+" + re.escape(method) + r"\s*\()", re.S)
        out, n = pat.subn(f'@{kind}("{best}")' + r"\1", out, count=1)
        if n:
            results.append(f"{f}: {method} -> {best}")
    if out != src and APPLY:
        open(path, "w", encoding="utf-8", newline="\n").write(out)

print(f"{'resolved' if APPLY else 'would resolve'}: {len(results)}")
for r in results:
    print("  ", r)
print(f"\nUNRESOLVED ({len(unresolved)}):")
for u in unresolved:
    print("  ", u)
