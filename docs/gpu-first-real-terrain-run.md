# The first time the GPU path met real terrain

Every previous GPU measurement in this repository was taken either in a development run or against
a synthetic density graph with no noise samplers in it. This is the first time the module has been
pointed at an actual world's density functions on an SRG-named server. It did not get as far as a
throughput number, and what it found instead matters more.

## Getting a server to run OpenCL at all

A dedicated server ships no LWJGL, which is why `gpubench` had only ever reported "OpenCL is
unavailable" there. For testing -- not for the shipped jar -- LWJGL core and its Windows natives
were added to the test server:

1. copy `lwjgl-3.3.1.jar` and `lwjgl-3.3.1-natives-windows.jar` into `libraries/org/lwjgl/...`;
2. **strip `module-info.class` from both**, exactly as the build already does for
   `lwjgl-opencl` -- a `module-info` on the module path makes the server refuse to boot
   (`production-packaging-traps.md`, trap 5);
3. append both to `-DlegacyClassPath=` in a *copy* of Forge's `win_args.txt`, saved as
   `win_args_lwjgl.txt`, and launch with `@win_args_lwjgl.txt`.

The server boots normally and selects the device:

    Selected OpenCL device: gfx1100 (Advanced Micro Devices, 42 CU, 20464 MiB, fp64=true)

This is deliberately a harness change. Bundling LWJGL core in the mod would put a second copy into
every *client* JVM alongside the one Minecraft already loaded, sharing the `org.lwjgl.system`
package across two module layers -- the hazard that stopped it being nested in the first place.

## Finding 1: the module could never have worked in production

`CLNoiseTable` and `CLBlendedTable` read Minecraft's noise internals reflectively, by their Mojang
field names -- `getDeclaredField("first")` and nine others. reobf renames those fields and
reflection by name does not follow, so this works in a development run and nowhere else.

Nothing warned. The module compiled, loaded, selected a device, and threw on the first real graph:

    IllegalStateException: No field first on class NormalNoise

which the benchmark reported as **"the device could not run the benchmark kernel"** -- a sentence
about hardware that has nothing to do with hardware. Every "the GPU loses" conclusion in this
repository was measured either in development or on a synthetic graph, so none of them was
affected; but the shipped module had never once evaluated real terrain.

This is the same development-versus-production split as the eight entries in
`production-packaging-traps.md`, arriving through a mechanism none of those guards cover:
reflection is invisible to reobf, to the refmap, and to the mixin checker.

### Three fixes, two of which do not work

- **Access transformer** -- the natural fit. Adding the fields changes `c2me-base`'s AT hash, and
  ForgeGradle then will not regenerate the access-transformed Minecraft artifact for the new one:
  `Could not find net.minecraftforge:forge:...-at_<hash>`, with or without
  `--refresh-dependencies`.
- **`@Accessor` interfaces** -- Mixin refuses a direct classload of any class named in a mixin
  config: `IllegalClassLoadError: ... cannot be referenced directly`. Nested or top-level makes no
  difference.
- **Duck interfaces** -- works. A plain interface is not a mixin, so it can be referenced freely;
  the mixin implements it on the target and reads the fields through `@Shadow`, which the
  annotation processor remaps. This is the pattern `c2me-opts-dfc` already uses for
  `IFastCacheLike`, now mirrored in `common/ducks/INoiseInternals`.

Verified after the change: the shadows reobfuscate (`first` -> `f_75374_`, cross-checked against
`createMcpToSrg`). Note that `@Shadow` renames live in the AP's reobf mappings, **not** the refmap
-- checking the refmap for them is checking the wrong mechanism (trap 1).

## Finding 2: the kernel takes at least 50 minutes to compile

With the accessors fixed, the graph converted and the kernel generator ran. Then the benchmark
produced nothing for fifty minutes. A thread dump says it is working, not deadlocked:

    "C2ME GPU benchmark" RUNNABLE  cpu=3006250ms  elapsed=3012s
      at org.lwjgl.opencl.CL10.clBuildProgram
      at CLContext.buildFromSource(CLContext.java:200)

Fifty minutes of CPU inside AMD's OpenCL compiler on one kernel, still going when it was killed.

**An important qualification.** The benchmark compiles the *whole* `finalDensity` graph as a single
kernel. The production path does not: it compiles one kernel per interpolator, from the smaller
sub-graph recorded for that marker, and caches the binary per graph and driver in
`config/c2me-gpu-kernels/*.clbin`. So this figure is an upper bound on a shape the real path does
not use, and it is not evidence that production compilation takes 50 minutes.

What it *is* evidence for: a heavily modded density graph produces an OpenCL kernel large enough
that this driver's compiler struggles at a scale worth respecting. Region batching -- the change
that would make the GPU worth using at all -- points toward evaluating more of the graph per
dispatch, which is the direction that makes kernels bigger, not smaller.

## Where this leaves the GPU

Unchanged in its arithmetic, worse in its risk:

- The addressable slice is about 42% of worker CPU (`where-the-cpu-goes-now.md`).
- At 8x8 batching the ratio is roughly 1.9x on that slice -- against **24** worldgen threads, not
  the 12 the older estimate assumed -- giving about **1.25x** overall.
- To that, add: the module has never been validated on real terrain, and the first attempt to do so
  hit a compile that had not finished in fifty minutes.

The honest position is that the GPU is further from working than the earlier documents implied.
They measured a real thing -- dispatch economics -- but they measured it on a module that could not
have run in production at all.

## What would come next, in order

1. **Benchmark one interpolator's graph, not `finalDensity`.** That is the workload the device
   actually gets, and it should compile in a sane time. It needs a generated chunk first so
   `InterpolatorGrids` has recorded a graph, which is a plumbing job in the command.
2. **Only then** the throughput ratio on real terrain, which is the number the whole case rests on
   and which still does not exist.
3. **Only then** decide about region batching.
