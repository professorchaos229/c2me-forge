"""Rewrite `return switch (x) { case Type v -> ... }` into if/instanceof chains.

Pattern matching for switch is Java 21; we target 17 so the jar runs on both the client and
the server. Pattern matching for *instanceof* is Java 16, so the transform is local and
behaviour-preserving: each arm becomes `if (x instanceof Type v) { ... }` with `yield`
becoming `return`, and the default arm becomes the trailing statement.

Refuses to touch a switch containing a nested switch, where a bare `yield` could belong to
the inner one.

Usage: py deswitch.py <file> [<file>...] [--apply]
"""
import re, sys

APPLY = "--apply" in sys.argv
FILES = [a for a in sys.argv[1:] if not a.startswith("--")]

HEAD = re.compile(r"(?P<indent>[ \t]*)return switch \((?P<subject>[A-Za-z0-9_.]+)\) \{")
CASE = re.compile(r"^[ \t]*case (?P<type>[A-Za-z0-9_.]+) (?P<var>[A-Za-z0-9_]+) ->[ \t]*(?P<rest>.*)$")
DEFAULT = re.compile(r"^[ \t]*default ->[ \t]*(?P<rest>.*)$")


def match_brace(s, i):
    """index of the '}' matching the '{' at i"""
    depth = 0
    while i < len(s):
        if s[i] == "{":
            depth += 1
        elif s[i] == "}":
            depth -= 1
            if depth == 0:
                return i
        i += 1
    raise ValueError("unbalanced")


def yields_to_returns(body):
    return re.sub(r"\byield\b", "return", body)


def transform(src, path):
    out, pos, count = [], 0, 0
    while True:
        m = HEAD.search(src, pos)
        if not m:
            out.append(src[pos:])
            break
        open_brace = src.index("{", m.start())
        close_brace = match_brace(src, open_brace)
        block = src[open_brace + 1:close_brace]
        if "switch (" in block or "switch(" in block:
            print(f"  SKIP (nested switch) at offset {m.start()} in {path}")
            out.append(src[pos:close_brace + 2])
            pos = close_brace + 2
            continue

        indent, subject = m.group("indent"), m.group("subject")
        pieces, i, lines = [], 0, block.split("\n")
        default_expr = None
        while i < len(lines):
            line = lines[i]
            cm, dm = CASE.match(line), DEFAULT.match(line)
            if cm:
                rest = cm.group("rest").strip()
                cond = f"{indent}if ({subject} instanceof {cm.group('type')} {cm.group('var')}) "
                if rest.startswith("{"):
                    # find the matching close brace across the remaining text
                    start = block.index(line) + line.index("{")
                    end = match_brace(block, start)
                    body = block[start + 1:end]
                    pieces.append(cond + "{" + yields_to_returns(body) + "}\n")
                    consumed = block[:end].count("\n") - block[:start].count("\n")
                    i += consumed + 1
                else:
                    pieces.append(cond + "return " + rest.rstrip(";").rstrip() + ";\n")
                    i += 1
                continue
            if dm:
                default_expr = dm.group("rest").strip().rstrip(";")
                i += 1
                continue
            i += 1

        if default_expr is None:
            print(f"  SKIP (no default arm) in {path}")
            out.append(src[pos:close_brace + 2])
            pos = close_brace + 2
            continue

        replacement = "".join(pieces) + f"{indent}return {default_expr};"
        out.append(src[pos:m.start()])
        out.append(replacement)
        # skip the trailing "};"
        tail = close_brace + 1
        while tail < len(src) and src[tail] in ";\n\r \t":
            if src[tail] == ";":
                tail += 1
                break
            tail += 1
        pos = tail
        count += 1
    return "".join(out), count


total = 0
for path in FILES:
    src = open(path, encoding="utf-8").read()
    new, n = transform(src, path)
    total += n
    print(f"{path}: {n} switch(es) rewritten")
    if APPLY and n:
        open(path, "w", encoding="utf-8", newline="\n").write(new)
print(f"total: {total}")
