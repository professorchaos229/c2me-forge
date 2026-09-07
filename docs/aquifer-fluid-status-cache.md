# The aquifer was recomputing its cells once per neighbouring chunk

With the GPU taking the interpolator grids, a fresh JFR profile asked where the CPU goes now.
The answer was not close: **45.7% of worker CPU under the Aquifer**, and 34.8% under
`getWaterLevel` alone -- with ~81% of that inside two shifted-noise stacks (erosion and
continents, evaluated pointwise for the deep-dark check and surface estimation in
`computeFluid`). On Tectonic's octave counts, one cell's fluid status is genuinely expensive.

## Why it was being paid many times

A cell's status is cached -- per chunk. The cells sit on a seed-jittered grid with 16x12x16
spacing that neighbouring chunks share, and every chunk whose aquifer probes reach a cell
recomputes it from scratch. Same story as the structure height cache, one level down.

The first fix copied the height cache's per-thread design, and its measurement is the lesson
worth keeping: **the subtree dropped only 20%.** The height cache works because structure sets
repeat queries *within one chunk's generation*, on one thread. The aquifer's redundancy is
*between chunks*, which land on different workers -- a per-thread cache catches ~1/14th of it.

So the shared version: per dimension (keyed by `PositionalRandomFactory` identity), a fixed
2^17-slot table of immutable `(packedCellPos, FluidStatus)` records in an
`AtomicReferenceArray`. No locks: a race costs at worst a recomputation of a pure function,
never a wrong answer; collisions overwrite, which is eviction by hash and suits a generation
front that moves through space. Config: `cacheAquiferFluidStatus` (default on).

Correctness is the height cache's argument again: the status is a pure function of the jittered
cell position and the world's `RandomState` (the jitter itself is derived deterministically from
the positional random factory in the mixin's own `onInit`), `FluidStatus` is immutable, and the
key is the packed jittered position, which two different cells can never share.

## Measured (Amarena, 4,225 chunks, GPU FP32)

**All numbers below are from an idle machine, paired runs.** An earlier draft of this document
reported -40% worker CPU; that figure compared JFR sample counts between a run with a Voxy
pregeneration contending for cores and a run without, and JFR sample counts are not comparable
across different machine load -- contended worker threads are descheduled, so they accumulate
fewer samples and look cheaper. The corrected figures:

| | cache off | cache on (2^20) |
|---|---|---|
| worker samples (idle, matched) | 24,505 | 22,588 (**-7.8%**) |
| `getWaterLevel` subtree | 8,106 (33.1%) | 4,505 (**19.9%**) |
| process core-seconds | 913.5 | 845.3 (**-7.5%**) |
| wall, paired runs | 50 s | 45 s |

So the cache removes **44% of the aquifer fluid work** and about **7.5% of all worldgen CPU**.
The wall-clock gain is real but smaller and noisier than the CPU saving (idle pairs measured
50/45, 52/50, 53 s) -- for the same reason the GPU work ran into: at 24 cores the generation is
not CPU-bound, so removing CPU frees capacity rather than shortening the critical path. On a
core-starved server, or with the GPU and CPU both loaded, the 7.5% is the number that matters.

## Sizing the table, and two measurement traps

The first table was 2^17 slots. The test region touches **135,200 distinct cells** -- a load
factor of 1.03 -- so it evicted live entries as fast as it filled. Instrumented hit rate at 2^20:
**80%**, against a theoretical ceiling set by the 9.6x reuse factor. 2^20 puts the load at 0.13.
Configurable via `-Dc2me.aquiferCacheSlots`.

Both traps are worth recording because both produced a confidently wrong number:

1. **JFR sample counts across differently-loaded runs** (above). Use core-seconds, or hold the
   machine state fixed.
2. **The hit-rate counters cost more than the cache saved.** Two `AtomicLong`s incremented on
   every hit across 14 workers is cache-line contention: the instrumented run took **83 s against
   50 s**. The counters are now behind a static final flag (`-Dc2me.aquiferCacheStats`) that the
   JIT folds away when unset, and any timing taken with them on is void.

## What the profile says is left

After the cache: `refreshDistPosIdx` 8.5% (C2ME's own per-block nearest-cell search),
ImprovedNoise leaves ~22% (spread across surface rules, features, remaining aquifer sampling),
`PalettedContainer.set` 4%, spline search 4%. Nothing above 10% in one place; the next win is
either the remaining aquifer per-block machinery or accepting that the floor is near.

## The intermittent boot "hang" is not this mod

Roughly two boots in ten froze during mod loading -- log stopping mid-stream, no Server thread,
`main()` already returned, only daemon threads left. It looked like a silent death, and an
earlier note in this repository guessed "pack-side". Both halves are now identified from
`crash-reports/` (which Forge writes independently of a redirected stdout, and which the earlier
guess never checked):

1. **The crash**: `ExtendedAE (expatternprovider)` throws `NullPointerException` in
   `EAERegistryHandler.initPackageList` during `commonSetup`, because `EPPConfig.tapeWhitelist`
   is null. The value is present in `config/expatternprovider-common.toml` (the `whitelist` key),
   so this is a race: Forge runs mod lifecycle events in parallel, and ExtendedAE's setup can win
   against its own config load. Intermittent for exactly that reason, and more likely on a busy
   machine -- which is why a test box also running a Voxy pregeneration hit it and a quiet
   dedicated server may never.
2. **Why it hangs instead of exiting**: after Forge dumps the crash report and `main()` returns,
   `luckperms-scheduler` is still alive and is **not** a daemon thread, so the JVM cannot exit.
   The process sits forever with nothing running.

C2ME appears in those crash reports only in the mod inventory table, never in a stack frame.
Both recorded occurrences (16:15:45 and 18:10:04) are the same ExtendedAE failure.

## What worldgen does while the CPU is idle

Removing CPU work stopped shortening the wall clock, so the question became what the workers do
when they are not computing. `tools/thread_states.py` samples thread state and, for parked
threads, the first frame below the locking machinery -- which is the frame that says *what* is
being waited for.

At the shipped settings (14 workers), during a 4,225-chunk generation:

| state | share |
|---|---|
| RUNNABLE | 78.3% |
| WAITING | 21.1% |

and of the waiting:

| waiting on | share of all worker time |
|---|---|
| `Semaphore.acquireUninterruptibly` | **17.0%** |
| `BatchCoalescer.awaitDone` (GPU result) | 2.7% |
| `BatchCoalescer.gather` (GPU linger) | 1.8% |

That semaphore is `ExecutorManager.waitObj` -- FlowSched's **worker idle loop**, released once per
task enqueued. So the workers are not blocked on the GPU, on I/O, or on a lock: **they are idle
because no task is eligible to run.** Chunk generation is a dependency pyramid -- a chunk's step
needs its neighbours at the previous step -- so the number of simultaneously runnable tasks is
bounded by the shape of the generation front, not by the number of cores.

Raising `globalExecutorParallelism` from 14 to 22 confirms it:

| | 14 workers | 22 workers |
|---|---|---|
| RUNNABLE | 78.3% | 56.4% |
| idle on the scheduler semaphore | 17.0% | **30.7%** |
| effective busy threads | ~11.6 | ~12.4 |
| wall | 50 s | 53 s |

Eight more threads bought 0.8 of a busy thread and no throughput. **The pipeline can keep about
twelve threads' worth of work eligible, and that is the ceiling** -- which is why both the GPU
work and the CPU work stopped converting into wall-clock once they were fast enough.

The practical reading: for *pregeneration* throughput the lever is a wider request front (more
independent chunks in flight), not more cores and not less CPU per chunk. For a *live server* the
CPU savings are still the point -- they show up as tick-time headroom, which is where the GPU
path was measured at 1.26 ms/tick against 1.84 ms.

## Terrain in this pack is not reproducible, with or without any of this

Two identical runs of one seed produce different terrain, so no terrain diff here means anything
until an A-vs-A baseline is taken first. The numbers and the cause are in the verdict section
below; the short version is that it is feature-placement order, it is pre-existing, and it is not
FP32-specific (an earlier note in this repository blamed FP32; the variance is the same with the
GPU off entirely).

Two traps inside this one, both of which cost a wrong conclusion here:

1. **Diff without `--terrain` and you are also hashing lighting**, which finishes asynchronously
   and legitimately differs between runs. The tool's own docstring says so.
2. **Read a diff without an A-vs-A baseline** and every number looks alarming.

## Verdict on the cache, and one abandoned optimisation

**The fluid-status cache is exonerated.** Terrain-only diffs (`--terrain`, which excludes the
asynchronously-computed lighting), GPU off, radius-256 region:

| comparison | chunks differing in block states |
|---|---|
| cache off vs cache off (A-vs-A baseline) | **1690** |
| cache off vs cache on | **1687** |

The cache-toggled run differs slightly *less* than two identical runs of the same config. Its
effect is not distinguishable from run-to-run noise.

What the noise actually is: `tools/diff_detail.py` shows the differing blocks are feature-placed
decoration -- sculk, coal ore, glow lichen, leaves, vines, modded ores -- and 1,328 of 1,687
differing chunks have **identical heightmaps**, i.e. identical surface shape with different
decoration on it. The FEATURES step's block-state write radius is 1, vanilla's own value, so this
is not a lock that is too small; it is order-dependence among features that legitimately write
into their neighbours, which parallel generation exposes and single-threaded vanilla does not.
Pre-existing, unrelated to anything in this document.

**An optimisation that was tried and is not shipped.** `refreshDistPosIdx` (8.7% of worker CPU)
recomputes the same twelve candidate cell positions for every block in a 16x12x16 grid cell, so
caching them per grid cell looked free. It measured 92 s against a ~50 s baseline -- but the
machine had acquired a background Vulkan upscaling job competing for CPU *and* GPU, and a revert
measured 72 s, so the comparison was void in both directions. The change is reverted rather than
shipped: an unmeasured change is not an optimisation. If it is retried, note the structural
argument against it -- the original keeps twelve candidates in registers, while the cached version
must round-trip them through a heap array, which can cost more than the index arithmetic it saves.

**Measurement hygiene, third instalment.** Machine state must be verified *at the time of the
run*, not assumed from earlier in a session: this session has now lost measurements to a Voxy
pregeneration, to Wallpaper Engine holding the GPU, and to a Vulkan upscaler holding both. A quick
`Get-Process | Sort CPU` before and after a timing run is cheaper than the wrong conclusion.
