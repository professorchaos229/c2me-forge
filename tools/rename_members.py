"""Apply the verified Yarn -> Mojmap method-call renames in tools/member_renames.txt.

Method calls only: ".name(" -> ".newname(". Declarations are untouched on purpose -- an
@Overwrite whose name changed is a decision about what it now overrides, and this is not the
place to make it silently.

    py tools/rename_members.py <module> [--apply]
"""

import io
import os
import re
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))


def load():
    pairs = []
    for line in io.open(os.path.join(ROOT, "tools", "member_renames.txt"), encoding="utf-8"):
        line = line.strip()
        if not line or line.startswith("#"):
            continue
        yarn, moj = line.split()
        pairs.append((yarn, moj))
    return pairs


def convert(module, apply_changes):
    pairs = load()
    touched = 0
    counts = {}
    for base, _, files in os.walk(os.path.join(ROOT, module, "src")):
        for name in files:
            if not name.endswith(".java"):
                continue
            path = os.path.join(base, name)
            original = io.open(path, encoding="utf-8").read()
            text = original
            for yarn, moj in pairs:
                text, n = re.subn(r"\.%s\(" % re.escape(yarn), ".%s(" % moj, text)
                if n:
                    counts[yarn] = counts.get(yarn, 0) + n
            if text != original:
                touched += 1
                if apply_changes:
                    io.open(path, "w", encoding="utf-8", newline="\n").write(text)
    print("%s: %s %d files" % (module, "rewrote" if apply_changes else "would rewrite", touched))
    for yarn in sorted(counts, key=lambda k: -counts[k]):
        print("  %-28s %d" % (yarn, counts[yarn]))


if __name__ == "__main__":
    convert(sys.argv[1], "--apply" in sys.argv)
