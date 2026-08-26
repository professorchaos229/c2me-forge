"""Check the class and member names inside Mixin annotation strings against the 1.20.1 sources.

`check_shadows.sh` covers @Shadow. This covers everything else Mixin puts in a string, which is
where the rest of the port's residue hides:

    @At(value = "INVOKE", target = "Lnet/minecraft/Util;getIoWorkerExecutor()L...;")
    @Redirect(method = "<init>(...Lnet/minecraft/world/level/chunk/LevelChunk$EntityLoader;)V")
    @Inject(method = "getUpdatedChunkNbt", ...)

Every one of those compiles. The class path can even be right while the method name is still
Yarn -- `Util` is `Util` in both mappings, but `getIoWorkerExecutor` is `ioPool`. In the same
way, tools/translate_descriptors.py rewrites class paths only, so it reports a clean pass on all
three lines above.

What is checked, per annotation string:

  * class paths (`Lnet/minecraft/...;` and @At NEW's bare form) resolve to a source file, with
    `Outer$Inner` requiring `Outer.java` to actually declare `Inner`;
  * member names after an owner (`L<owner>;<name>(`) appear in that owner or a supertype;
  * `method = "..."` names appear in the enclosing @Mixin target or a supertype;
  * every @Shadow field and method is declared in the target or a supertype.

This checks NAMES, not signatures. A @Shadow for save(ChunkHolder) passes against a target
declaring save(ChunkAccess), because the name is there -- that one reached the boot before it
was caught. Overload mismatches are the boot test's job, not this file's.

Supertypes are walked from the sources so an inherited method is not reported. Where a type
cannot be resolved at all -- a Forge class, a library, one of ours -- the reference is skipped
rather than guessed at, and the number of skips is printed, so silence is never mistaken for
coverage.

    py tools/check_mixin_targets.py [module...]
"""

import io
import os
import re
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SOURCES = os.environ.get("MC_SOURCES", os.path.join(os.path.dirname(ROOT), "mc-1.20.1-sources"))

# "Lnet/minecraft/a/B;" or "Lnet/minecraft/a/B$C;"
CLASS_REF = re.compile(r"L((?:net/minecraft|com/mojang)/[A-Za-z0-9_$/]+);")
# "Lowner;member(" or "Lowner;field:"
MEMBER_REF = re.compile(r"L((?:net/minecraft|com/mojang)/[A-Za-z0-9_$/]+);([A-Za-z0-9_$<>]+)\s*([(:])")
ANNOTATION_STRING = re.compile(r'"([^"\n]*)"')
AT_NEW = re.compile(r'value\s*=\s*"NEW"[^)]*?target\s*=\s*"([A-Za-z0-9_$/]+)"', re.S)
METHOD_ARG = re.compile(r'method\s*=\s*(\{[^}]*\}|"[^"\n]*")', re.S)
MIXIN_TARGET = re.compile(r'@Mixin\(\s*(?:value\s*=\s*)?\{?\s*([A-Za-z0-9_.]+)\.class')
# @Shadow, then any further annotations, then the declaration it applies to. A method is the
# identifier before "(", a field the one before ";" or "=".
SHADOW = re.compile(
    r"@Shadow\b(?P<mods>(?:\s*@\w+(?:\([^)]*\))?|\s*(?:public|protected|private|static|final"
    r"|abstract|volatile|transient|synchronized))*)\s+(?P<decl>[^;{]*?)"
    r"(?P<name>[A-Za-z0-9_$]+)\s*(?P<kind>[(;=])", re.S)

_source_cache = {}


def read_source(path):
    """Source text for a slash-form class path, or None when it is not Minecraft's."""
    if path in _source_cache:
        return _source_cache[path]
    outer = path.split("$")[0]
    f = os.path.join(SOURCES, outer + ".java")
    text = io.open(f, encoding="utf-8", errors="replace").read() if os.path.isfile(f) else None
    _source_cache[path] = text
    return text


def declares_inner(text, inner):
    return re.search(r"\b(?:class|interface|enum|record|@interface)\s+" + re.escape(inner)
                     + r"\b", text) is not None


def class_exists(path):
    """True if the path resolves, False if it does not, None if it is not ours to judge."""
    if not path.startswith(("net/minecraft/", "com/mojang/")):
        return None
    # An anonymous class -- CompoundTag$1 -- has no declaration in the sources to look for, and
    # its number depends on compilation order, so nothing here can confirm or deny it.
    if any(part.isdigit() for part in path.split("$")[1:]):
        return None
    text = read_source(path)
    if text is None:
        # com.mojang covers both classes decompiled with Minecraft (math, blaze3d) and separate
        # libraries that are not (brigadier, datafixerupper). A missing source under net.minecraft
        # is a real failure; under com.mojang it just means the class ships elsewhere.
        return None if path.startswith("com/mojang/") else False
    for inner in path.split("$")[1:]:
        if not declares_inner(text, inner):
            return False
    return True


def supertypes(path, seen=None):
    """Slash paths of a class and everything it extends or implements, as far as sources go."""
    seen = seen if seen is not None else []
    if path in seen or len(seen) > 24:
        return seen
    seen.append(path)
    text = read_source(path)
    if text is None:
        return seen
    # The innermost name, not the outer one: for DistanceManager$ChunkTicketTracker the extends
    # clause that matters is the inner class's (it extends ChunkTracker), and reading the outer
    # class's clause instead makes every inherited member look absent.
    simple = path.split("/")[-1].split("$")[-1]
    decl = re.search(r"\b(?:class|interface|enum|record)\s+" + re.escape(simple)
                     + r"\b[^{]*", text)
    if not decl:
        return seen
    names = re.findall(
        r"(?:extends|implements)\s+([A-Za-z0-9_.,<>\s$]+?)(?=\s*(?:implements|\{|$))",
        decl.group(0))
    simples = set()
    for group in names:
        for part in group.split(","):
            part = re.sub(r"<[^>]*>", "", part).strip()
            if part:
                simples.add(part.split(".")[-1])
    for simple in simples:
        imp = re.search(r"^import\s+([a-z0-9_.]+\." + re.escape(simple) + r");", text, re.M)
        if imp:
            supertypes(imp.group(1).replace(".", "/"), seen)
        else:  # same package, or an inner type of this file
            pkg = path.rsplit("/", 1)[0]
            if os.path.isfile(os.path.join(SOURCES, pkg, simple + ".java")):
                supertypes(pkg + "/" + simple, seen)
            elif declares_inner(text, simple):
                supertypes(path.split("$")[0] + "$" + simple, seen)
    return seen


def member_exists(owner, name, kind="method"):
    """True/False, or None when nothing in the hierarchy could be read.

    The anchoring matters more than it looks. check_shadows.sh accepts any occurrence followed by
    one of `;=(),`, which passes on a *call* as readily as on a declaration -- and a mixin target
    has to be declared in the class, not merely called from it. DistanceManager.update got
    through that way: 1.20.1 calls it runAllUpdates, but the file calls some other .update(), so
    the loose anchor found a match and reported nothing.

    So a method must be followed by a parameter list and then `{` or `throws` -- the shape only a
    declaration has. A call is followed by `;`, `.`, `,` or `)`.
    """
    if name in ("<init>", "<clinit>") or name.startswith("lambda$"):
        # A synthetic lambda body has no declaration in the sources to compare against; the only
        # authority for those names is the compiled class file.
        return None
    if kind == "method":
        pattern = (r"(?<![.\w$])" + re.escape(name)
                   + r"\s*\((?:[^;(){}]|\([^()]*\))*\)\s*(?:\{|throws\b)")
    else:
        pattern = r"(?<![.\w$])\w[\w.<>\[\]$]*\s+" + re.escape(name) + r"\s*(?:=|;)"
    resolved = False
    for path in supertypes(owner):
        text = read_source(path)
        if text is None:
            continue
        resolved = True
        if re.search(pattern, text):
            return True
        simple = path.split("/")[-1].split("$")[-1]
        if kind == "method":
            # An interface or abstract method has no body, so it ends at `;` instead of `{`.
            if re.search(r"(?<![.\w$])" + re.escape(name)
                         + r"\s*\((?:[^;(){}]|\([^()]*\))*\)\s*;", text):
                return True
            # A record's components are its accessors, and they are declared only in the header:
            # `record NoiseRouter(DensityFunction barrierNoise, ..., DensityFunction finalDensity)`
            # declares finalDensity() with nothing that looks like a method anywhere in the file.
            header = re.search(r"\brecord\s+" + re.escape(simple) + r"\s*\(([^)]*)\)", text, re.S)
            if header and re.search(r"[\w>\]]\s+" + re.escape(name) + r"\s*(?:,|$)",
                                    header.group(1)):
                return True
        else:
            # A record's components are its private final fields, and like its accessors they
            # are declared only in the header. @Shadow on one works at runtime; only this
            # checker could not see it.
            header = re.search(r"\brecord\s+" + re.escape(simple) + r"\s*\(([^)]*)\)", text, re.S)
            if header and re.search(r"[\w>\]]\s+" + re.escape(name) + r"\s*(?:,|$)",
                                    header.group(1)):
                return True
            # An enum constant is a bare name in the constant list, with no type before it.
            if re.search(r"\benum\s+" + re.escape(simple) + r"\b", text) and re.search(
                    r"(?<![.\w$])" + re.escape(name) + r"\s*[;,({]", text):
                return True
    return False if resolved else None


def mixin_target_of(text):
    m = MIXIN_TARGET.search(text)
    if not m:
        return None
    simple = m.group(1).split(".")[0]
    imp = re.search(r"^import\s+([a-z0-9_.]+\." + re.escape(simple) + r");", text, re.M)
    if not imp:
        return None
    path = imp.group(1).replace(".", "/")
    rest = m.group(1).split(".")[1:]
    return path + ("$" + "$".join(rest) if rest else "")


def check_shadows(text, owner, rel, report):
    """Every @Shadow name must be declared in the target class or one of its supertypes."""
    skipped = 0
    for m in SHADOW.finditer(text):
        name = m.group("name")
        kind = "method" if m.group("kind") == "(" else "field"
        if name in ("<init>", "<clinit>"):
            continue
        verdict = member_exists(owner, name, kind)
        if verdict is False:
            report(rel, "@Shadow %s '%s' not in %s" % (kind, name, owner.replace("/", ".")))
        elif verdict is None:
            skipped += 1
    return skipped


def check_file(path, module, root, report):
    text = io.open(path, encoding="utf-8", errors="replace").read()
    rel = "%s/%s" % (module, os.path.relpath(path, root).replace("\\", "/"))
    skipped = 0

    for literal in ANNOTATION_STRING.findall(text):
        for ref in CLASS_REF.findall(literal):
            if class_exists(ref) is False:
                report(rel, "class '%s' does not resolve" % ref)
        for owner, name, sep in MEMBER_REF.findall(literal):
            if class_exists(owner) is not True:
                continue
            verdict = member_exists(owner, name, "field" if sep == ":" else "method")
            if verdict is False:
                report(rel, "'%s' not in %s" % (name, owner.replace("/", ".")))
            elif verdict is None:
                skipped += 1

    for ref in AT_NEW.findall(text):
        if class_exists(ref) is False:
            report(rel, "@At NEW target '%s' does not resolve" % ref)

    owner = mixin_target_of(text)
    if owner and class_exists(owner) is True:
        skipped += check_shadows(text, owner, rel, report)
        for group in METHOD_ARG.findall(text):
            for name in ANNOTATION_STRING.findall(group):
                name = name.split("(")[0].strip()
                # Dynamic selectors and MixinSquared handlers are not plain method names, and
                # MixinExtras' @Definition puts a fully-qualified `Lowner;member` descriptor in
                # the same `method =` slot -- which names some other class entirely, and is
                # already covered by the MEMBER_REF pass above.
                if not name or any(c in name for c in "@:*/;"):
                    continue
                if member_exists(owner, name) is False:
                    report(rel, "method = '%s' not in %s" % (name, owner.replace("/", ".")))
    return skipped


def main(modules):
    if not os.path.isdir(SOURCES):
        sys.stderr.write("Minecraft sources not found at %s; set MC_SOURCES\n" % SOURCES)
        return 2
    if not modules:
        settings = io.open(os.path.join(ROOT, "settings.gradle"), encoding="utf-8").read()
        modules = [m for m in re.findall(r"^include '([^']+)'", settings, re.M)
                   if m.startswith("c2me")]

    problems = []
    files = skipped = 0

    def report(rel, message):
        problems.append("%s: %s" % (rel, message))

    for module in modules:
        root = os.path.join(ROOT, module, "src", "main", "java")
        if not os.path.isdir(root):
            continue
        for base, _, names in os.walk(root):
            for name in names:
                if name.endswith(".java") and "mixin" in base.replace("\\", "/"):
                    files += 1
                    skipped += check_file(os.path.join(base, name), module, root, report)

    for line in sorted(set(problems)):
        print(line)
    print("checked %d mixin files, %d suspicious names, %d references unresolvable"
          % (files, len(set(problems)), skipped))
    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main([a for a in sys.argv[1:] if not a.startswith("-")]))
