# Eight ways the wrong bytes shipped

Faults 1 to 6 and 8 passed `./gradlew build`, passed every development run, and failed on a real server.
That combination is what makes them worth writing down: a development run under ForgeGradle is
Mojang-named and loads exploded source sets, while production is SRG-named and loads jars. Nothing
in the dev path exercises naming or packaging, so the entire class of bug is invisible until a
server boots.

Fault 7 is the mirror image — the build went red and the previous jar got used anyway — and it is
here because the symptom is identical from the outside: the bytes that ran were not the bytes that
were written.

Each now has a guard that fails the build, or a check that refuses to deploy. The guards matter
more than the fixes: these faults are silent by construction, and a silent fault that only shows up
on someone else's machine is the worst kind to ship.

## 1. `@Shadow` declarations were never reobfuscated

**Symptom**

```
@Shadow field serverThread was not located in the target class net.minecraft.server.MinecraftServer
Using refmap c2me-fixes-general-threading-issues.refmap.json
```

Note the second line: the refmap was found and loaded. That is what makes this misleading — the
obvious suspect is exonerated in the same breath.

**Cause**

reobf renames member *references* using ForgeGradle's Mojang→SRG mappings. A `@Shadow` is not a
reference; `serverThread` is a field **declared on the mixin class**, and nothing in the Minecraft
mappings mentions it. A refmap does not cover it either — a refmap remaps annotation *strings*
(`method = "..."`, `target = "..."`), not declared members.

The mixin annotation processor already emits exactly the mapping needed, in CSRG:

```
com/ishland/c2me/fixes/general/threading_issues/mixin/asynccatchers/MixinMinecraftServer serverThread f_129725_
```

and `RenameJarInPlace` merges every file in `extraMappings` into the mapping set it uses:

```java
IMappingFile mappings = IMappingFile.load(getMappings().get().getAsFile());
for (File file : getExtraMappings().getFiles())
    mappings = mappings.merge(IMappingFile.load(file));
```

The two are simply never introduced. MixinGradle 0.7 wires itself to ForgeGradle 5's `project.reobf`
extension; ForgeGradle 6 does not have one, so the wiring no-ops **in silence**. `extraMappings`
stays empty, nothing warns, and the build is green.

The tell that separated this from an ordering problem: the merged `build/reobfJar/mappings.tsrg`
contained *zero* `com/ishland` lines. Not stale ones — none. Reobf had never been told.

**Fix** — wire it explicitly, filtered on existence because a module that shadows nothing gets no
such file:

```groovy
def apMappings = layout.buildDirectory.file('tmp/compileJava/compileJava-mappings.tsrg')
tasks.matching { it.name == 'reobfJar' }.configureEach {
    it.extraMappings.from(files(apMappings).filter { f -> f.isFile() && f.length() > 0 })
    it.dependsOn tasks.named('compileJava')
}
```

**Guard** — replay the AP's mappings against the shipped classes: if the AP said `serverThread`
becomes `f_129725_`, then `f_129725_` has to be in that class in the final jar. Currently 321
members across 111 classes.

A tempting shortcut that does not work is "assert the class contains SRG names". A module whose
mixins reference no Minecraft members legitimately has none, so that check has false positives —
it flagged three innocent modules on the first run.

## 2. Incremental compilation deleted the mappings

The sequel to #1, and worse, because it depends on build history rather than on the sources.

With the wiring fixed, a clean build produced a correct jar and a boot got noticeably further —
then died the same way somewhere else:

```
@Shadow method getAllLevels in c2me-notickvd.mixins.json:MixinMinecraftServer
    was not located in the target class net.minecraft.server.MinecraftServer
```

The annotation processor writes both the refmap and the reobf mappings into
`build/tmp/compileJava`, which Gradle treats as its own scratch space. An incremental recompile
stages the task through a `compileTransaction` and both files simply vanish. Two of the eighteen
modules had lost theirs — the same two whose `reobfJar` had failed oddly one build earlier.

The check from #1 could not see it. With no mappings file there is nothing to replay, and a
vacuous pass is indistinguishable from a clean one. That is exactly how those two shipped
unrenamed under a green check.

**Fix** — `options.incremental = false` for the subprojects. The AP output becomes all-or-nothing,
and, more to the point, the artifact stops depending on what the build directory happened to
contain. A full recompile of this tree costs seconds.

**Guard** — any module whose sources contain `@Shadow` must have a non-empty mappings file. This
is the check that catches an absence, which the replay by construction cannot.

## 3. Nested module jars were the pre-reobf ones

`reobfJar` rewrites the jar **in place**, which marks `jar` out of date, so `jar` runs again later
in the same build and puts the Mojang-named archive back. `jarJar` then nested whichever copy
happened to be on disk.

Two shapes that do not work:

- a `Copy` task sourced from the jar declares `jar` as an input, so Gradle re-runs `jar` — undoing
  reobf — and then copies the result;
- a `doLast` added to `reobfJar` via `configureEach` runs *before* ForgeGradle's own reobf action,
  because that action is added later during the plugin's configuration.

**Fix** — `snapshotReobfJar`: a plain task with no declared inputs, depending only on `reobfJar`.
It cannot make `jar` out of date, and it runs strictly after reobf. `jarJar` depends on the
snapshots rather than on the module jars.

## 4. Mixin configs named a refmap that was not in their jar

20 of 23 configs declared `"refmap": "<module>.refmap.json"` for a file that was not packaged. The
annotation processor writes it to `build/tmp/compileJava/`, which `jar` does not read, and an
up-to-date `compileJava` does not rewrite it.

**Fix** — `compileJava.doLast` copies the refmap to `build/refmaps/`, and `jar.from(refmapDir)`
with `DuplicatesStrategy.EXCLUDE` picks it up. Surviving an up-to-date compile is the point.

**Guard** — every mixin config in every nested jar has its declared refmap present in that same
jar.

## 5. `lwjgl-opencl` carried a `module-info`

A `module-info.class` in a jar on the module path makes the server refuse to boot outright. This
one at least fails loudly — but only on the server, which has no LWJGL of its own and therefore is
the only place the nested copy is used.

**Fix** — stripped in the `reobfJarJar` post-processing step.

## 6. FlowSched was in no jar at all

Development runs hand FlowSched to the game as part of the `c2me-base` mod source set, so it is on
the classpath and everything works. The built jar contained it nowhere.

**Fix** — `c2me-base`'s jar takes `project(':FlowSched').sourceSets.main.output`.

## 7. The build failed at random, and the stale jar got used anyway

Not a packaging bug — the mirror image of one. `./gradlew build` failed roughly one run in three,
always on `reobfJar`, always on a different module:

```
Execution failed for task ':c2me-opts-chunkio:reobfJar'.
> Process 'command '...\java.exe'' finished with non-zero exit value 1
```

Gradle reports only the exit code. The cause is in `<module>/build/reobfJar/log.txt`:

```
# There is insufficient memory for the Java Runtime Environment to continue.
# Native memory allocation (mmap) failed to map 662700032 bytes. Error detail: G1 virtual space
```

Each reobf task forks a JVM, and a JVM given no `-Xmx` sets its maximum heap to a quarter of
physical RAM and reserves that address space immediately. Gradle runs these in parallel across
eighteen modules, so the machine is asked for several such reservations at once — and the test
loop in this repository runs a 12G Minecraft server next to them. Which module lost the race
varied, which is what made it look mysterious rather than mundane.

**Fix** — `jvmArgs.set(['-Xmx2g'])` on every `reobfJar`/`reobfJarJar`. Renaming one module jar
needs a small fraction of the default. Four consecutive clean builds after the change, all green.

**Why it belongs in this document.** A failed `reobfJar` leaves the *previous* jar sitting in
`build/libs`, and a script that carries on past a red build will happily copy it. That happened
here: an optimisation was deployed, benchmarked, and measured at exactly zero improvement —
because the jar under test did not contain it. The numbers looked plausible enough to believe,
and matched the baseline to three significant figures, which is precisely what a stale artifact
produces.

The lesson is the same as the rest of this file, one step earlier: check the bytes, not the
build log. The measurement pipeline now verifies the class is present in the jar before it
deploys, and stops if it is not.

## 8. The shipped refmap was one build behind the sources

Introduced by the fix for #4, and caught only because a mixin target was changed and the refmap
still named the old one.

Two refmaps exist. The annotation processor writes `compileJava-refmap.json` while compiling;
MixinGradle then puts a copy at `<module>.refmap.json`. The snapshot from #4 read the second —
and MixinGradle writes it *after* `compileJava.doLast` runs. So the snapshot captured whatever was
there from the **previous** build, and MixinGradle overwrote the source a moment later. Same
mtime, different content:

```
build/tmp/compileJava/c2me-rewrites-chunk-system.refmap.json   22200 bytes  12:36:01
build/refmaps/c2me-rewrites-chunk-system.refmap.json           22094 bytes  12:36:01
```

The shipped jar carried a refmap naming `getBaseHeight`, a method the current sources no longer
mention, while the freshly generated one correctly named `iterateNoiseColumn`.

This is nastier than #4. A missing refmap fails loudly on the first `@Shadow` that needs it. A
refmap one build old is *correct for every target that did not change*, so it works until someone
retargets a mixin — and then fails naming a method that is not in the source any more, which
sends you looking in entirely the wrong place.

**Fix** — take the newest of the two candidates rather than a fixed name, so whichever the build
wrote last is the one that ships.

**How it was caught** — by checking the shipped refmap contained the entry for the mixin just
written, before deploying. That habit came from #7 and paid for itself immediately.

## What generalises

The refmap and the reobf mappings are two different files solving two different halves of the same
problem, and the error message for the second one names the first. Reading

```
@Shadow field serverThread was not located ... Using refmap <x>.refmap.json
```

as "the refmap is wrong" costs a lot of time. It says the refmap loaded. The shadow is a separate
mechanism.

More generally: a development run proves the code is correct and proves nothing about the
artifact. Every check here inspects the **shipped jar**, not the build directory, because the
build directory is exactly where all of these looked fine.
