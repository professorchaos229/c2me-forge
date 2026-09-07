# What the GPU is worth once the workers are fed

Every performance claim in this repository before today was measured against a generator that
could not keep its workers busy. That makes the GPU numbers in the older documents true and
useless: offloading work from a CPU that is idle 40% of the time buys idle time, not wall time.
Two things changed -- the mapping mod that took a fifth of the machine is gone, and the
pregenerator now keeps 512 requests outstanding instead of 64 -- and with both in place the
question was worth asking again from scratch.

## The GPU is worth 2.1x

Same region, same build, same seed, alternated passes, `/c2me pregen 4096 4096 512 1 512`:

| | generation time | workers running | process CPU |
|---|---|---|---|
| GPU off | 39.9 s, 41.1 s | 14.9, 15.0 of 15 | 15.3, 15.1 cores |
| GPU on | 19.6 s, 19.7 s | 11.0, 11.7 of 15 | 10.4, 10.3 cores |

Half the wall clock **and** five fewer cores. Not one line of GPU code changed to earn this; the
same build measured 38-45 s against 48-55 s a few days ago, a ratio of 1.25. What changed is that
the CPU-only arm now saturates -- fifteen of fifteen workers running -- so work removed from it
converts into time instead of into idleness.

Read that asymmetry carefully, because it is the whole lesson. The wider front sped the GPU arm
up by about 2x and the CPU-only arm by only 1.2x. A deeper queue cannot help an arm that is
already compute-bound. It can only help one that was waiting.

Other GPU-on passes the same evening, for the spread: 17.2 s, 17.8 s, 18.0 s, 18.5 s, 18.7 s,
19.6 s, 19.7 s. Passes carrying diagnostics are slower and are not comparable: 22.0 and 22.9 s
with thread dumps, 22.1 s with OpenCL queue profiling on.

### A warning about the older numbers

The pregenerator's in-flight ladder -- 22.2 s at 64 outstanding, 18.7 s at 512, 19.0 s at 2048 --
was measured **with the GPU on in every pass**. It varies queue depth and nothing else. It is easy
to misread one of those as a CPU-only baseline and conclude the CPU path has regressed; it has
not. On this 283-mod pack the CPU-only figure has been 48-55 s every time it has been measured,
and today's 40 s is the wider front helping that arm too.

Likewise `gpu-why-it-loses.md` closes with "234 chunks/s peak on CPU alone", which is 4,225 chunks
in 18 s. That is a twelve-worker measurement from before this pack became the test subject. It is
not a number this pack has ever produced on CPU alone.

Turning the GPU off disables only the OpenCL module. The density function compiler, the aquifer
cell cache, the preliminary surface cache and the structure height cache all stay on, which was
verified in the logs of the CPU-only passes.

## The same comparison under one driver, and in chunks per second

The pregenerator only exists inside C2ME, so a baseline without C2ME needs a driver both
sides have. Chunky is that driver. It also starves C2ME's front -- its spiral asks for
chunks in an order that keeps the eligible set small -- so these rows understate C2ME and
are the conservative version of the claim:

| arm | driver | region time | chunks/s | against vanilla |
|---|---|---|---|---|
| C2ME, GPU on | `/c2me pregen`, 512 in flight | 17.2-19.7 s | 226 | **47x** |
| C2ME, GPU on | Chunky | 28 s, 27 s | 154 | 32x |
| C2ME, GPU off | `/c2me pregen`, 512 in flight | 39.9, 41.1 s | 105 | 22x |
| C2ME, GPU off | Chunky | 43 s, 45 s | 96 | 20x |
| **no C2ME at all** | Chunky | **877 s (14:37)** | **4.8** | 1x |

The GPU-on average is over nine clean passes spanning 214 to 246 chunks/s; the GPU-off
average is over two, at 106 and 103.

Read the two driver rows against each other. Changing the driver moves the GPU-off arm by
9% and the GPU-on arm by 47%. That is the asymmetry of this whole round restated: a wider
front is worth nothing to an arm that is already compute-bound, and worth a great deal to
one that is waiting. It also means a quoted "C2ME is N times faster" depends as much on who
asks for the chunks as on what generates them.

The vanilla row is one pass rather than two. At a twentyfold gap a repeat would not change
anything, but it is n=1 and should be read that way.

Vanilla's rate is also wildly unsteady: 385 progress reports spanning 0.2 to 28.8 chunks/s,
median 4.3. Do not quote its instantaneous rate -- the run ends on a fast stretch reading
19.7 chunks/s while its actual average over the region is 4.8. The overall figure, total
chunks over total time, is the only one that compares to anything.

Note also what the 20x column is *not*. The gap from vanilla to C2ME-with-the-GPU-off is the
whole mod -- the parallel chunk system, the density function compiler, the aquifer, surface
and height caches, the feature-step rewrites. The GPU is the step from 96 to 154 under one
driver, or 105 to 226 once the pregenerator is also feeding it. The device multiplies what
the rest of the mod already built; it does not carry the comparison.

### The vanilla arm needs its own harness

A first attempt to fold "no C2ME at all" into the same script reported a boot failure. It was
a timeout: vanilla needs roughly 300 s to prepare the spawn area where C2ME needs about 5, so
it was still at 42% when the harness gave up at 270 s. `run_vanilla_benchmark.sh` in the
scratchpad runs that arm with waits sized for it, streams Chunky's progress live, and puts the
C2ME jar back on any exit path including Ctrl-C.
## Which steps the device actually took

Elapsed inside the step, per chunk:

| step | CPU only | with the GPU |
|---|---|---|
| noise | 79.0 ms | 7.7 ms |
| surface | 10.4 ms | 3.2 ms |
| structure starts | 9.9 ms | 7.1 ms |
| biomes | 2.5 ms | under 1.9 ms |
| features | 24.4 ms | 34.3 ms |

Features gets *slower* with the GPU on. It is the same CPU-only work compressed into half the
wall, so it runs against more contention -- a step time rising while the wall falls is what
that looks like, and it is not a regression to chase.

## Nothing is left to hand back to the CPU

`gpuCpuSharePercent` keeps a fraction of chunks on the CPU so both can compute at once. On this
front depth it is a dead end:

| chunks kept on the CPU | generation time |
|---|---|
| none | 19.6 s, 19.7 s |
| 25% | 20.4 s |
| 50% | 19.6 s |

Half the chunks on the CPU is a wash and a quarter is slightly worse. The CPU has no spare
capacity to donate and the wall is not set by either compute path.

The same conclusion arrives from the opposite direction. BlueMap's texture-atlas load burns a
full core for the whole of every pass, because each pass boots a fresh server and the load takes
longer than the pregeneration. Removing it changes nothing:

| BlueMap | generation time |
|---|---|
| present | 17.2 s, 19.5 s |
| removed | 18.0 s, 18.5 s |

A whole stolen core is invisible. That is what "not CPU-bound" means, stated as an experiment
rather than as an inference.

## The device is 75% busy

`-Dc2me.gpu.profilePipeline=true` with `-Dc2me.gpu.profileEvery=400` reports often enough to
bracket the pregeneration and difference two reports, which is the only honest way to read this:
the cumulative figure counts from the first dispatch during spawn preparation and comes out at
38-42%, diluted by a long idle head.

Between the reports either side of the pregeneration, **12.7 s of device work in 17 s of wall**.

Per dispatch, the device's own clock:

| stage | fill | surface |
|---|---|---|
| surface columns | | 2161 us |
| biomes | 556 us | |
| corners | 422 us | |
| blocks | 396 us | |
| cells finish | 347 us | |
| cells prelude | 282 us | |
| corner prelude | 220 us | |
| readback | 214 us | 177 us |
| climate prelude | 119 us | |
| cells walk | 85 us | |
| surface corners | | 176 us |
| cells lookup | 5 us | |
| upload | 0 us | 0 us |
| **total busy** | **2646 us** | **2514 us** |
| host wall for the dispatch | 6525 us | 5635 us |

The host waits about 2.5x the device's own time, which is queueing: fifteen workers share six
streams on one device. Surface columns alone is 86% of surface device time, roughly 5.5 s of the
region, and is the first place to look if the device becomes the limit.

## What is next: one thread does the lighting

Starlight runs on a single thread here. C2ME has a mixin that would spread its work over the
worker pool, but it targets `ca.spottedleaf.starlight.common.thread.SchedulingUtil`, a class only
ScalableLux has; the pack ships plain Starlight, so the mixin does not apply and lighting is
serial.

Measured across the whole pregeneration, with `jcmd Thread.print -e` at the first and last chunk:

| | light thread CPU | busy | pregeneration |
|---|---|---|---|
| pass 1 | 13.6 s | 64% | 22.0 s |
| pass 2 | 14.1 s | 65% | 22.9 s |

Against 38-39% busy in the CPU-only passes. The thread is not idle-waiting: sampled mid-run it is
RUNNABLE inside `BlockStarLightEngine.getSources` and `StarLightEngine.destroyCaches` every time.
And the queue in front of it is deep -- a chunk's light step completes 1.3 to 1.5 s after it
starts, against 11-12 ms when the GPU is off and chunks arrive slowly enough for it to keep up.

So roughly fourteen seconds of a twenty second pregeneration is single-threaded lighting. That is
the floor now, and there are two independent ways at it:

1. **Skip sections that cannot hold a light source.** Decompiled, `getSources` skips a section
   only when `hasOnlyAir()`, then walks all 4,096 blocks calling `getLightEmission(level, pos)`
   on each. A section whose palette holds no light-emitting block cannot contain a source, and
   `PalettedContainer.maybeHas` answers that in one test -- the same trick the layer scan already
   uses. Forge lets a block override emission per position, so the predicate has to exclude
   blocks that do, exactly as `FastBlobs.interchangeable` already does for its own writes.
2. **Put lighting on the worker pool.** The machinery exists -- `LockTokenImpl.Usage.LIGHTING`
   and `SimplePrioritizedTask` -- and the attachment point for plain Starlight is the light
   mailbox in `ThreadedLevelLightEngine`, not ScalableLux's scheduler.

Neither has been built or measured. They are named here so the next round starts from the
measurement rather than from a guess.
