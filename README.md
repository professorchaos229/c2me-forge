<img width="180" src="src/main/resources/assets/c2me/icon.png" alt="C2ME icon" align="right">

# C^2M-Engine — Forge 1.20.1

**A Minecraft Forge 1.20.1 port of [C2ME](https://github.com/RelativityMC/C2ME-fabric) by
RelativityMC / ishland**, plus one original module written for this fork.

C2ME — Concurrent Chunk Management Engine — improves the performance of chunk generation, I/O
and loading by taking advantage of multiple CPU cores in parallel.

This is an **unofficial** port. It is not affiliated with RelativityMC, and it is not the Fabric
mod you get from upstream's Modrinth or CurseForge pages. Anything that goes wrong here is far
more likely to be this port's fault than upstream's — please do not take Forge bugs to upstream's
issue tracker.

| | |
|---|---|
| Minecraft | 1.20.1 |
| Loader | Forge 47+ — built against **47.4.20**, run in production on **47.4.16** |
| Upstream base | C2ME `0.4.0-alpha.0`, branch `backports/1.21.1` |
| Build JDK | **17** toolchain; the artifact runs on 17 (client) and 21 (server) |
| Licence | MIT — see [Licence and attribution](#licence-and-attribution) |

## Status

18 of upstream's modules are ported, build, pass both mixin checkers, and boot. The port has been
run on a 283-mod production pack — Tectonic, Terralith, Starlight, ~30 structure mods —
generating a fresh world with zero C2ME errors
([`docs/amarena-production-profile.md`](docs/amarena-production-profile.md)).

It is nonetheless a port of an **alpha** upstream, carrying a chunk-scheduler rewrite. Back up
your worlds.

<details>
<summary>The 18 shipped modules</summary>

`c2me-base` · `c2me-opts-dfc` · `c2me-rewrites-chunk-system` · `c2me-opts-accel-gpu` ·
`c2me-opts-math` · `c2me-opts-worldgen-general` · `c2me-opts-src` ·
`c2me-fixes-chunkio-threading-issues` · `c2me-fixes-general-threading-issues` ·
`c2me-threading-lighting` · `c2me-opts-chunkio` · `c2me-fixes-worldgen-vanilla-bugs` ·
`c2me-opts-allocs` · `c2me-fixes-worldgen-threading-issues` · `c2me-opts-worldgen-vanilla` ·
`c2me-opts-scheduling` · `c2me-notickvd` · `c2me-server-utils`

Each is a separate mod with its own `mods.toml` and mixin config, nested into one distributable
jar. The authoritative list is `moduleProjects` in [`build.gradle`](build.gradle) — a module
directory existing in this tree does **not** mean it ships.

</details>

### What is not ported

Four upstream modules are present in the tree as untouched Fabric source but are **not built and
not shipped**, and one was removed outright:

| module | why |
|---|---|
| `c2me-rewrites-chunkio` | Built on the 1.20.5 storage refactor (`StorageKey`, `ChunkPosKeyedStorage`). 1.20.1 has nothing to rename these onto. `c2me-opts-chunkio` **is** ported and carries the parts that do have 1.20.1 shapes. |
| `c2me-rewrites-chunk-serializer` | Written against 1.21's `SerializedChunk`. Re-deriving a raw NBT byte-writer against 1.20.1 risks corrupt saves that fail quietly, for a step that is not where the time goes. |
| `c2me-client-uncapvd` | Needs 1.20.2+ `SyncedClientOptions`, and its Sodium/VulkanMod mixins target Fabric-only mods that do not exist on Forge. |
| `c2me-opts-natives-math` | The JNI/CMake half of upstream. **Deferred, not ported** — which is why this build has no Clang dependency. |
| `c2me-opts-accel-opencl` | **Removed for licensing.** Upstream's OpenCL module is All Rights Reserved, not MIT. See [Licence and attribution](#licence-and-attribution). |

Full reasoning for the first three: [`docs/modules-not-ported.md`](docs/modules-not-ported.md).
None of them sits in the server-side generation path, which is what the port is for.

## Performance

Measured on this port, not inherited from upstream's claims.

The single largest win was sizing the worldgen write lock from vanilla's *write* radius rather
than its dependency radius. Before, every generation step held a 17×17 exclusion where vanilla
permits a 1×1 or 3×3, and 2 of 12 worker threads ran at a time:

```
before    35-40 chunks/s    4096 chunks in ~130s     2 of 12 workers running
after    135-231 chunks/s   4096 chunks in  ~31s    12 of 12 workers running
```

Where the remaining time goes has been measured rather than guessed, both on a vanilla dev run
and on the production pack — and the two profiles do not agree:

| step | vanilla dev run | 283-mod pack (Starlight active) |
|---|---|---|
| `structure_starts` | 0.5% | **40.3%** |
| `noise` | 32.6% | 39.7% |
| `initialize_light` + `light` | 40.2% | 2.3% |
| `features` | 8.3% | 11.4% |

Starlight does not so much reduce lighting cost as remove it from this path entirely, and what
fills the gap is structure assembly: two thirds of structure generation attempts are *rejected*,
at 6.0 ms each — near enough what a success costs. Nothing in C2ME targets that today.

- [`docs/where-generation-time-goes.md`](docs/where-generation-time-goes.md) — the vanilla profile, and the ceiling it puts on density offload
- [`docs/structure-starts-cost.md`](docs/structure-starts-cost.md) — `structure_starts` split by phase, and one plausible-looking optimisation that measures 0.07%
- [`docs/amarena-production-profile.md`](docs/amarena-production-profile.md) — the same measurement on the real pack

## GPU acceleration

`c2me-opts-accel-gpu` evaluates density functions on the GPU through OpenCL. It is **original
work written for this fork** — upstream's OpenCL module is proprietary and was deleted from this
tree — written against the MIT-licensed `c2me-opts-dfc` density-function AST and vanilla worldgen
semantics.

**It ships disabled by default, because at this integration point it is a measured loss.**
Spawn-area generation on a Ryzen 9 5900X with an RX 7900 XT: 16 s on, 12 s off. Re-tested after
the chunk system got 4.4× faster — on the theory that offload could only help once the CPU was
genuinely saturated — it still lost, 25-26 s against 22 s.

The reason is batch size, and it is not tunable. Worldgen hands the device one chunk's
interpolator grid at a time, ~1200 positions against a `TARGET_BATCH` of 65536; a 42-CU card
spends that dispatch on latency rather than arithmetic. Making the batches bigger by lingering
works — and makes wall time monotonically worse, because the wait sits on a worker thread's
critical path. Winning would mean dispatching a whole region's noise as one unit, driven by the
pregenerator: a different integration seam, not a config value.

What *does* hold up: the kernels are bit-exact against the CPU path (19.9 M density-function
values compared, 0 differing), and the graceful fallback works — anything the compiler cannot
express as a kernel stays on the CPU and generates identical terrain.

Whether it is worth enabling is a per-machine question, so the mod measures it rather than
guessing:

```bash
./gradlew :c2me-opts-accel-gpu:benchmarkGpu
```

or, on a loaded world, `/c2me gpubench` (permission level 2). Both report the dispatch-size
curve, the per-thread CPU rate times the worker count, and a verdict with the numbers behind it.
To turn it on anyway, set `vanillaWorldGenOptimizations.useGpuAcceleration = true` in
`config/c2me.toml`.

A dedicated server ships no LWJGL, so OpenCL is unavailable there by design and the verdict is
always OFF. GPU acceleration is effectively client-side unless you supply LWJGL yourself; the log
says which of the two situations you are in.

- [`docs/gpu-why-it-loses.md`](docs/gpu-why-it-loses.md) — the measurement, the batch-size analysis, and what would have to change
- [`docs/gpu-benchmark.md`](docs/gpu-benchmark.md) — how to decide for your machine, and what the report's two numbers mean

## Vanilla parity

C2ME does not sacrifice vanilla functionality or behaviour, or alter vanilla world generation in
the name of raw speed, by default.

Do not expect terrain to be reproducible run-to-run, and do not read a difference as a bug in
this port. Two runs of the same seed in the same configuration differ in about a third of
chunks — and **vanilla's own scheduler is no more reproducible than C2ME's** (3120 differing
chunks against C2ME's 2930, of 10125 shared). That is
[MC-55596](https://bugs.mojang.com/browse/MC-55596) territory, measured here rather than assumed:
[`docs/generation-determinism.md`](docs/generation-determinism.md).

The practical consequence is that a whole-world block diff cannot verify anything — the
run-to-run noise dwarfs any signal it could show. Parity is established where the computation is:
density values compared directly, CPU against GPU, with an assertion that the GPU path was
actually taken.

Bugs are unavoidable regardless. If you find behaviour that deviates from vanilla, it is worth
reporting.

### Undefined behavior sanitization

C2ME includes `CheckedThreadLocalRandom` for world random plus a few other checks. These
detections exist to prevent mods from corrupting Minecraft internals and causing undebuggable
problems. They should almost **never** produce false positives, and should be taken seriously and
reported to the corresponding mod author rather than worked around.

## Mod and datapack compatibility

World generation datapacks that run on vanilla Minecraft are fully supported. Custom world
generators implemented in mods usually run well, but *may* hit compatibility problems where a mod
author's design assumptions have been broken in the course of making world generation scale.

A density function with no compiler binding does **not** fail the graph — it is wrapped in a
`DelegateNode` that calls the original implementation, so the compiler emits code for what it
knows and delegates the rest per node. It logs once per type:

```
warn_once: Generating DelegateNode for type: <class>
```

That line is what to grep for after a first boot with a new worldgen mod: it names exactly which
density functions are not being compiled. On the 283-mod production pack, exactly one function in
the entire pack fell back.

- [`docs/tectonic-bindings-verified.md`](docs/tectonic-bindings-verified.md) — all four Tectonic 3.0.17 density functions, checked against the shipped jar rather than assumed
- [`docs/amarena-density-function-coverage.md`](docs/amarena-density-function-coverage.md) — density-function coverage across the target pack's worldgen mods
- [`docs/mod-conflicts.md`](docs/mod-conflicts.md) — conflicts observed at runtime, notably `betterchunkloading` losing its view-distance patch to `c2me-notickvd`

## Usage notice

**Back up your worlds and practise good game modding skills.** This is an alpha upstream,
back-ported, with a replaced chunk scheduler.

## Downloads

There is no published release yet — build from source (below). This port is not on Modrinth or
CurseForge, and upstream's pages there host the **Fabric** mod, which is a different artifact.

## Building

Requires a JDK that Gradle can use to provision a **Java 17** toolchain. No Clang, no CMake, no
submodules — the C sources belong to `c2me-opts-natives-math`, which is not built here, and
FlowSched is vendored in-tree rather than consumed as a submodule.

```bash
./gradlew clean build
```

The distributable is the `-all` jar in `build/libs/` — the aggregate that nests all 18 module
jars plus the shaded libraries. The thin jar beside it is not the mod.

The Java 17 toolchain is load-bearing rather than incidental: compiling at 17 means
`java.lang.foreign` is unavailable at compile time, which keeps FFM usage on a `ByteBuffer`-backed
shim instead of a preview API, and the resulting bytecode runs unmodified on both the client (17)
and the server (21).

Build plugins: ForgeGradle 6 (`[6.0.16,6.2)`) and MixinGradle 0.7.

### Development runs

```bash
./gradlew runClient
./gradlew runServer
```

Every ported module is added to the run as its own mod, matching its `mods.toml` modId. Useful
properties:

| property | effect |
|---|---|
| `-PquickPlayWorld=<name>` | boot the client straight into a world — the main menu exercises none of this |
| `-PlogLevel=info -Pc2meDebug=false` | quiet the run down for a measurement |
| `-Dc2me.debug.stepTiming=true` | dump per-step generation timings at shutdown |

### Verification

A development run proves the code is correct and proves **nothing about the artifact**. Dev runs
are Mojang-named and load exploded source sets; production is SRG-named and loads jars, so a whole
class of packaging fault is invisible until a real server boots. Six such faults have been hit,
and each now has a guard that fails the build by inspecting the *shipped* jar:
[`docs/production-packaging-traps.md`](docs/production-packaging-traps.md).

Alongside the build guards:

```bash
py tools/check_mixin_targets.py
```

```bash
tools/verify_generation.sh
```

```bash
./gradlew :c2me-opts-accel-gpu:checkNoiseParity
```

The first checks class and member names inside mixin annotation strings; the second boots the dev
server, force-generates a region and counts the chunks that reached disk; the third compares the
OpenCL noise implementation against vanilla, bit for bit. `checkNoiseParity` and `benchmarkGpu`
need LWJGL natives on the classpath, and the configuration currently pins `natives-windows`.

## Repository layout

| path | |
|---|---|
| `c2me-*/` | modules — one Forge mod each; only those in `moduleProjects` are built |
| `FlowSched/` | ishland's scheduling library, vendored (upstream uses a submodule), shaded into `c2me-base` |
| `docs/` | measurements and post-mortems from the port — index below |
| `tools/` | Yarn→Mojmap port tooling and the mixin checkers ([`tools/README.md`](tools/README.md)) |
| `tests/`, `libs/`, `Jenkinsfile`, `.github/` | upstream leftovers, not wired into this build |

### Documentation index

| document | |
|---|---|
| [`production-packaging-traps.md`](docs/production-packaging-traps.md) | six ways this jar built green and did nothing |
| [`gpu-why-it-loses.md`](docs/gpu-why-it-loses.md) | why GPU offload is a net loss at this seam |
| [`gpu-benchmark.md`](docs/gpu-benchmark.md) | deciding whether to turn it on for your machine |
| [`where-generation-time-goes.md`](docs/where-generation-time-goes.md) | per-step generation profile, vanilla |
| [`structure-starts-cost.md`](docs/structure-starts-cost.md) | what `structure_starts` is actually doing |
| [`amarena-production-profile.md`](docs/amarena-production-profile.md) | the port on a 283-mod pack |
| [`generation-determinism.md`](docs/generation-determinism.md) | run-to-run terrain variation, and what parity testing can mean |
| [`modules-not-ported.md`](docs/modules-not-ported.md) | the modules left out, and what each would need |
| [`tectonic-bindings-verified.md`](docs/tectonic-bindings-verified.md) | Tectonic density-function bindings, checked against the jar |
| [`amarena-density-function-coverage.md`](docs/amarena-density-function-coverage.md) | density-function coverage across the target pack |
| [`phase-3-chunk-system.md`](docs/phase-3-chunk-system.md) | the chunk-system rewrite on 1.20.1 |
| [`mod-conflicts.md`](docs/mod-conflicts.md) | conflicts observed on the real pack |

## Licence and attribution

**C2ME is ishland's work.** This repository is a port of it, and the great majority of the code
here is upstream's, translated from Yarn/Fabric to Mojmap/Forge. Copyright (c) 2021-2026 ishland;
[MIT](licenses/LICENSE-MIT.txt). `FlowSched/` is likewise ishland's, MIT, copyright (c) 2023.

Everything in this repository is MIT licensed — see [`LICENSE.md`](LICENSE.md) — including the one
module that is not a port.

**The OpenCL module.** Upstream's `c2me-opts-accel-opencl/` is *not* MIT: it is proprietary, "All
Rights Reserved. Do not redistribute." (Copyright (c) 2025-2026 ishland). It has therefore been
**removed from this repository** and is not ported here. `c2me-opts-accel-gpu/` is independent
work, written against the MIT-licensed `c2me-opts-dfc` density-function AST and vanilla
Minecraft's worldgen semantics, and carries no code from that module.

Libraries nested into the distributable via JarJar — LWJGL, RxJava, exp4j, JCTools, asyncutil,
MixinExtras, mixin-tools — keep their own licences.

## Support

For this Forge port, use this repository's issue tracker.

Upstream's [issue tracker](https://github.com/RelativityMC/C2ME-fabric/issues) and
[Discord](https://discord.gg/Kdy8NM5HW4) are for the Fabric mod. They are the right place for
questions about C2ME's design and for bugs you can reproduce on Fabric — and the wrong place for
anything specific to this port.
