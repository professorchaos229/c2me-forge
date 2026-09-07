# System properties

Everything here is a JVM system property (`-Dname=value`), deliberately kept out of the config
file. The config file is for decisions a server owner makes; these are for development,
diagnosis and verification, and several of them will make the game slower or produce terrain you
do not want to keep. None of them need to be set for normal play.

## Precision

### `c2me.gpu.fp64` (boolean, default false)

Forces GPU kernels back to double precision.

Kernels are single precision unconditionally — the config keys that used to choose are gone,
because the divergence they guarded against was measured at 16 blocks in 233,968,719 (see
[gpu-block-fill.md](gpu-block-fill.md)) while the guarantee cost more time than the GPU saved:
77 s against 55 s for the CPU alone, since a consumer GPU runs FP64 at a fraction of its FP32
rate — 1/32 on an RX 7900 XT.

This flag exists for **verification**, and it is the reason it was not simply deleted. In double
precision the kernel and the CPU path are supposed to agree exactly, so `0 blocks differ` is a
statement about the kernel being right rather than about single precision being close enough.
Every correctness claim this module makes was established with this flag on, together with
`c2me.gpu.verifyFill`. Use it that way; do not generate a world with it.

It also serves one legitimate non-development case: a device whose FP64 is not rate-limited (a
datacenter part), where parity is affordable. The per-kernel report in the log says whether the
device is actually keeping up.

### `c2me.gpu.fp32` (boolean, default false)

Forces single precision in the standalone harnesses, which have no config system. Redundant
in-game, where single precision is already unconditional.

## Verification

| property | default | what it does |
|---|---|---|
| `c2me.gpu.verifyFill` | false | Runs the CPU path over every block the GPU decided and compares. The CPU result is what gets written, so the world is generated normally and the GPU is only checked. Roughly halves throughput. Pair with `c2me.gpu.fp64`. |
| `c2me.gpu.verify` | false | The same idea one level down: compares the interpolator corner columns rather than block states. |
| `c2me.gpu.verifyBulk` | false | After the bulk section write of a chunk the GPU decided, reads every block and both heightmaps back and compares them with the fill result. Checks the packing, not the fill. |
| `c2me.gpu.verifyColumns` | false | Answers every structure height query from the device's chunk height map *and* walks the column on the CPU, then compares. Pair with `c2me.gpu.fp64` for an exact statement; alone it measures the single-precision divergence. |
| `c2me.gpu.verifyBiomes` | false | Lets vanilla decide every chunk's biomes and compares each quart with the device's decision. |
| `c2me.gpu.verifySurface` | false | Builds every chunk's surface on the device, then lets vanilla build it, and compares every block of the chunk; the first differences are logged with their position and the device's changed range for the column. Pair with `c2me.gpu.fp64` for an exact statement. |
| `c2me.gpu.verifyAhead` | false | Dispatches the noise step's own fill for every chunk it took from the fill-ahead, with or without a structure beard, and compares the two block for block. |

## Diagnosis


### `c2me.featuresLockRadius` (int, default from `chunkSystem.featuresLockRadius`, 1)

The features step's lock radius alone: 1 is vanilla's write radius and the only safe one; 2
over-locks (the cost of the lock: 39.2 s against 31.4 s on 4,225 chunks); 0 locks the chunk
alone with the serialised write path, and breaks vanilla's tree feature -- see
`scheduler-ceiling.md`.

### `c2me.debug.stepTiming` (boolean, default false)

Per-step elapsed time and counts, the phase breakdown inside the structure step, and per-chunk
lifetimes: when a chunk's first generation step started, when its last ended, and how long its
own steps ran, with a histogram. The gap between the two is what the chunk spent waiting for
its neighbours -- 99% of it on this pack, which is why removing work from a step does not
shorten a pregeneration.

### `c2me.debug.validateChunks` (boolean, default false)

After every chunk's initialize-light step, recounts each section's block counters and
recomputes all four heightmaps from the blocks, logging the first sixteen differences and a
running total every 500 chunks. Vanilla's counters drift by design (a recount adds fluid
blocks twice, the incremental update does not), so only a section wrongly considered empty
or a count outside that range is reported.

### `c2me.verifyLayerScan` (boolean, default false)

Runs vanilla's block-by-block column walk beside the section walk of the
count-on-every-layer placement and compares every answer; the vanilla answer is used where
they differ, and the count is logged every 200,000 walks.

### `c2me.unsafeIgnoreThreadingDetector` (boolean, default false)

Turns vanilla's threading detector into a no-op so that `-Dc2me.unsafeLockRadius=0` runs
instead of throwing. Diagnostic only; the world it produces is not a world.
| property | default | what it does |
|---|---|---|
| `c2me.gpu.profilePipeline` | false | Splits each dispatch into host stages and device stages and reports where the time goes. Enables OpenCL queue profiling, which perturbs what it measures. |
| `c2me.gpu.profileEvery` | 20000 | Dispatches between pipeline reports. |
| `c2me.gpu.reportEvery` | 512 | Chunks between the ordinary `grids on GPU` / `block fill` log lines. |
| `c2me.gpu.dumpKernelSource` | unset | Directory to write generated OpenCL into, named by source hash. The generated program is 47k characters; this is how you read it. |
| `c2me.gpu.slowKernelMargin` | 1.0 | How much faster than one CPU thread a kernel must be before the guard calls it worthwhile. |
| `c2me.gpu.cpuSamples` / `cpuSamplesMax` | 16 / 512 | CPU reference samples the guard takes before deciding, and the ceiling on them. |
| `c2me.gpu.verdictDispatches` | 8 | Dispatches required before the guard will judge. |
| `c2me.unsafeLockRadius` | -1 | **Deliberately incorrect when set.** Forces every worldgen step's lock radius, overriding the block-state write radius the lock exists to cover. At 0 it does not slow down or corrupt quietly — it throws `Accessing PalettedContainer from multiple threads`, which is the proof that the lock is load-bearing at its current size. -1 uses the real radius. Never set this on a world. |
| `c2me.schedStats` | false | Samples the chunk scheduler every 5 ms and reports queue depth, worker occupancy and lock refusals once a second. This is what identified the concurrency ceiling as the dependency pyramid rather than the executor; see [scheduler-ceiling.md](scheduler-ceiling.md). |
| `c2me.schedStatsInterval` | 1000 | Milliseconds between those reports. |
| `c2me.aquiferCacheStats` | false | Counts hits and misses in the aquifer fluid-status cache. The counters contend across workers and cost more than the cache saves — timings taken with this on are void. |

## Tuning

Measured on this project's hardware; all of them were swept and none moved the wall clock outside
run-to-run spread, so the defaults are not delicate.

| property | default | what it does |
|---|---|---|
| `c2me.gpu.fillStreams` | 6 | Fill and height-map dispatches in flight at once. Three sufficed for fills alone; the height maps are short dispatches a worker waits for, and with three streams the wait for a stream exceeded the map itself (35.7 s against 32.9 s with six). |
| `c2me.gpu.surfaceStreams` | 4 | Streams reserved for the surface step's dispatches, on top of the fill streams. A surface dispatch is short and a worker waits on it; queued behind the fills for one of their streams it waited longer for the stream than for the device. |
| `c2me.gpu.fillBatch` | 8 | Chunks decided ahead per fill dispatch: a prefetch thread drains up to this many queued chunks into one dispatch of every fill kernel, with one launch and one transfer for all of them. The device spends 2.6 ms per chunk in such a dispatch against 7 to 8 ms one chunk at a time, and a 65x65-chunk region generates in 30.2/30.4 s against 33.0/33.2 s with 1, which turns batching off. Verified block for block under `verifyAhead`: a per-member index applied to a world-level buffer is the bug class to look for. |
| `c2me.gpu.fillLingerMicros` | 1500 | How long a prefetch thread waits for more queued chunks when its batch is not full, unless a step is already blocked on one of them. The scheduler queues structure steps by the hundred, so the wait makes the batches whole: 2.6 chunks per dispatch became 4.4. |
| `c2me.gpu.fillHitchhike` | 3 | Queued chunks a step takes along when it has to decide its own chunk: its dispatch happens anyway, and the company costs the device less than their own dispatches would. |
| `c2me.gpu.prefetchRadius` | 0 | Chunks around a scheduled one whose fills are queued at once, at a lower priority, and promoted when their own scheduling comes. A structure step runs as soon as a worker is free, sooner than a dispatch takes, so a fill queued at the step's scheduling is in flight when the step asks. At 2 the steps blocked on fills fell from 4,700 waits of 8 ms to 960 of 11 ms, and 20% more chunks were filled than generated; the wall clock did not move (31.8 s against 31.3), so it stays off. |
| `c2me.gpu.surfaceAhead` | true | Whether surfaces are decided in batches on threads of their own once a chunk's fill is known, at the references step, from the fill's bytes and the biomes the device decided for the chunk and its neighbours. The surface step takes the result only when its own block classes and biome grid hash to what the batch used, and dispatches as before otherwise. |
| `c2me.gpu.surfaceBatch` | 16 | Chunks per surface dispatch when decided ahead. |
| `c2me.gpu.surfaceLingerMicros` | 2000 | How long a surface drain waits for more jobs when it holds less than a batch. |
| `c2me.gpu.surfaceAheadThreads` | 2 | Threads that drain the surface jobs; on the fill's own threads they queued behind hundreds of fill drains and a quarter of the steps arrived before their result. |
| `c2me.gpu.surfaceAheadChunks` | 16384 | Results kept per dimension until their surface step takes them. |
| `c2me.gpu.streams` | 1 | Command queues for the corner-grid program, which now serves only height queries. Raising it reduces coalescing; measured neutral. |
| `c2me.gpu.targetBatch` | 65536 | Positions at which the coalescer seals a batch. |
| `c2me.gpu.maxBatch` | 131072 | Capacity a program is built for. |
| `c2me.gpu.minBatch` / `minDispatch` | 4096 / 0 | Floors below which work stays on the CPU. |
| `c2me.gpu.lingerMicros` / `lingerMinMicros` | 300 / 0 | How long a batch waits for company before dispatching. |
| `c2me.gpu.outlineThreshold` | 8 | Sub-graph weight above which the emitter outlines a function instead of inlining. This is what took the kernel from 32.77 MB to 0.64 MB and its compile from over half an hour to ten seconds. |
| `c2me.gpu.branchlessBudget` | 24 | Expression weight under which a conditional is emitted as arithmetic instead of a branch. |
| `c2me.gpu.outlineNoInline` | false | Adds `__attribute__((noinline))` to outlined functions. Measured strictly worse — call frames pushed scratch to 1,200 bytes. |
| `c2me.gpu.fillMaxPieces` / `fillMaxJunctions` | 128 / 256 | Structure pieces and jigsaw junctions the fill buffer holds. A chunk with more stays on the CPU. |
| `c2me.gpu.fillAheadChunks` | 16384 | Chunks decided ahead and kept per dimension: blocks, cells, biomes and height maps until the noise step takes the blocks, the 2 KB height map after. A pregenerator's structure ring runs nine thousand chunks ahead of its noise steps; at 4,096 a fifth of them were evicted before their step came, and the step dispatched its own fill and its own biomes. |
| `c2me.gpu.heightPrefetch` / `heightPrefetchThreads` | true / 3 | Whether a chunk is decided on the device when its structure step is scheduled rather than when it first asks, and how many threads block on the device for it. |
| `c2me.gpu.cellCacheBits` | 21 | Log2 of the device-side aquifer cell table's slots; 8 bytes each, so 16 MiB by default. |
| `c2me.gpu.noBinaryCache` | false | Skips the compiled-kernel cache, forcing a rebuild every boot. |
| `c2me.gpu.skipKernelBuild` | false | Builds no kernels at all. |
| `c2me.gpu.clBuildOptions` | derived | Replaces the OpenCL build options outright. |
| `c2me.aquiferCacheSlots` | 2^20 | Slots in the cross-chunk aquifer fluid-status cache. 2^17 thrashed against 135,200 distinct cells; 2^22 bought one point of hit rate over 2^20. |
| `c2me.surfaceCacheSlots` | 2^19 | Slots in the cross-chunk preliminary-surface-level cache. |

## Not ours

`chunky.maxWorkingCount` (default 50) caps how many chunks Chunky keeps in flight during a
pregeneration. Worth knowing because it looks like it should be the concurrency ceiling and is
not: 50, 200 and 600 measured 50.7, 53.6 and 51.3 s on the same region.
