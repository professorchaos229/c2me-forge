# Why generation stops at about ten concurrent tasks

Chunk generation on this machine plateaus well below its core count, and every optimisation that
removed CPU work stopped converting into wall-clock once it was fast enough. The number that
described this — "about twelve threads' worth of work, no matter how many workers" — came from
sampling thread states, which says workers are idle without saying why. Three explanations fitted
equally well, and they have completely different fixes:

1. **Nothing is eligible.** A chunk's step needs its neighbours at the previous step, so the count
   of simultaneously runnable tasks is bounded by the shape of the generation front, not by cores.
2. **Lock contention.** A step that writes into its neighbours locks a square of chunks — 3×3 for
   features — and a task that cannot take its locks is put back rather than run.
3. **The request front is too narrow**, i.e. too few chunks asked for at once.

## The instrument

`SchedulerStats`, behind `-Dc2me.schedStats=true`, samples the executor every 5 ms and reports per
second: mean and peak queue depth, workers inside a task body, and locks taken against locks
refused. Queue depth beside worker occupancy separates (1) from (2); nothing else does.

The counters live in `ExecutorManager` (`queueSize`, `runningTasks`, `lockStats`) and cost a few
atomic reads a second.

## What it says

Amarena, 4,225 chunks, shipped defaults, 15 workers:

| | |
|---|---|
| mean queue depth | 72 (peaks over 1,000) |
| mean workers running | **10.1 of 15 — 67% occupancy** |
| lock attempts refused | **30.1%** (57,564 taken, 24,756 refused) |
| samples with queue < 5 | **36% of the run**, and only 7.1 workers busy during them |
| samples with queue ≥ 50 | 13.3 workers busy, refusals down to 16% |

Both mechanisms are present and they are the same mechanism. The run alternates between bursts
where every worker is busy and troughs where a third of them have nothing to do. **Lock refusals
peak exactly in the troughs** — 44-47% when the queue is near empty, 10-12% when it is deep.
That is the signature of a narrow front: when few tasks are eligible they are spatially clustered,
and clustered chunks fight over overlapping lock squares.

## What does not fix it

**More workers.** Raising `globalExecutorParallelism` from 15 to 24:

| | workers | mean running | wall | starved | refused |
|---|---|---|---|---|---|
| default | 15 | 10.1 (67%) | 37.8 s | 36% | 30.1% |
| raised | 24 | 13.3 (55%) | 39.8 s | 49% | 31.3% |

Concurrency genuinely rises — so the ceiling is not a hard cap at twelve — but wall time gets
*worse*, starvation climbs to half the run, and the GPU fill slows from 5.3 to 6.6 ms per chunk on
added queue contention. Nine extra threads eat the same limited work faster and then idle.

**A wider request front.** `chunky.maxWorkingCount` at 50, 200 and 600 measured 50.7, 53.6 and
51.3 s. Twelve times as many chunks in flight changed nothing, which rules out (3).

## Generating concurrently: built, measured, and it does not help

The obvious reading of the numbers above is that if the chunks in flight were far enough apart to
share no dependency and no lock square, both the starvation and the refusals would go away. That
is testable, so `/c2me pregen` was written to test it — a pregenerator that holds the region's
chunks itself and can issue them in any order.

Same region, same seed, fresh world each pass, region files counted:

| request order | wall |
|---|---|
| Chunky (spiral) | 37.8 s |
| **reading order** | **37.4 / 36.8 s** |
| 16×16 tiles | 37.7 s |
| 32×32 tiles | 39.7 s |
| lattice, 2 apart | 41.9 s |
| lattice, 8 apart | 60.3 s |
| lattice, 4 apart | 80.4 s |

**Separation makes it worse, monotonically once you leave locality behind.** A chunk generated
away from its neighbours pulls its own pyramid of them to intermediate statuses; those unload
before the neighbours are themselves requested, and the work is done again. The 30% lock refusal
rate is real but costs less than losing that reuse. Square tiles lose too, at every tile boundary,
for the same reason. Reading order wins because a sweeping front is already the best case: each
chunk's northern neighbours finished moments ago and are still resident.

So request order is not a lever, and the built-in pregenerator's honest claim is parity with
Chunky rather than an improvement — worth having because it is built in, not because it is faster.

One measurement trap here, recorded because it nearly became a reported result. `getChunkFuture`
adds a ticket that expires within a tick, so from a background thread every future resolves almost
immediately to the *right* side of its `Either` — `UNLOADED`. The futures complete successfully;
the chunks do not generate. That reported 4,225 chunks pregenerated in 9.9 s, four times faster
than Chunky, with region files on disk to make it look real. Holding a `TicketType.FORCED` ticket
per chunk until it reaches full status is what makes the request actually mean something, and the
completion handler now inspects the `Either` rather than merely awaiting the future.

## Tiling the locks: also built, also measured, also worse

The other half of the idea was to stop locking a square of chunks around each chunk and instead
lock the tiles of a fixed grid that the step's writes reach into -- one to four tokens instead of
nine, and a guarantee that no two tasks ever own the same chunk. It is safe by construction: two
overlapping write areas share a chunk, that chunk lies in exactly one tile, and both tasks lock
it, so a tile lock forbids everything the chunk lock forbids and more.

`chunkSystem.tileLocking` with `chunkSystem.tileSize`, off by default:

| | wall | mean queue | workers running | locks refused |
|---|---|---|---|---|
| per-chunk 3×3 | **40.4 s** | 74.0 | 10.31 | 30.2% |
| tile 4 | 51.9 s | 56.8 | 7.94 | 44.4% |
| tile 16 | 101.5 s | 22.5 | 3.80 | 75.6% |

"And more" is the whole story. Refusals rise rather than fall, and concurrency collapses, because
every chunk in a tile now excludes every other one — where the per-chunk lock only excludes chunks
within two of each other, so two chunks three apart in the same tile could previously run at once
and now cannot. Tiling makes the lock coarser, which is the opposite of loosening it.

The per-chunk 3×3 is already close to the loosest safe lock: it is exactly the square the features
step may write into. That was confirmed the hard way by forcing the radius to 0 with
`-Dc2me.unsafeLockRadius=0`, which does not merely slow down or produce odd terrain — it throws
`Accessing PalettedContainer from multiple threads` out of `ChunkGenerator.applyBiomeDecoration`,
which is two adjacent chunks writing the same chunk's block storage at once. The lock is
load-bearing at exactly its current size.

## Keeping the queue full: already full, at the setting that matters

The last remaining idea was to stop the queue emptying by keeping more requests outstanding. At
50 ms resolution the run turns out to have two phases: the first third has a queue of 40-400 and
12-14 workers busy, and the rest has a queue under 20 and 9-11 workers. Early on each new chunk
drags a whole fresh pyramid of work; at steady state its neighbours are already done, so one
request yields roughly one runnable task.

That predicts more outstanding requests should help, and against the *tile* ordering it appears to:
39.0 s at 64 outstanding against 31.5 s at 512, with the queue going from 66 to 367 and starvation
from 31% to 15%. That comparison is a trap. Paired against reading order, alternated so drift could
not favour a side:

| outstanding | wall | queue | workers | starved |
|---|---|---|---|---|
| 64 | 36.4 s | 106 | 12.44 | 9% |
| 512 | 35.1 s | 550 | 12.64 | 10% |
| 64 | 37.0 s | 109 | 12.78 | 11% |
| 512 | 37.0 s | 545 | 12.48 | 13% |

Sixty-four already keeps a hundred tasks queued. The queue was only emptying because the tile
ordering starved it, and a deep backlog hid that rather than fixing anything. Depth and ordering
have to be varied one at a time.

What is actually left is lock refusal: occupancy sits near 12.6 of 15 with 15-16% of lock attempts
refused, no matter how deep the queue. That is the same ~11% ceiling the earlier busy-period
measurement implied, and tile locking made it worse rather than better.

## What is left

The ceiling is the dependency pyramid. A chunk at full status requires a neighbourhood at every
lower status, those neighbourhoods overlap heavily between nearby chunks, and the independent work
that produces is bounded by the front's geometry rather than by anything in the executor. The
30% lock refusal rate is a consequence of that geometry, not an independent cost — the refused
tasks could not have run anyway, because the chunks they needed were being written.

Two directions remain untested, and both are structural rather than parameter changes:

- **Generate spatially separated batches concurrently.** Two fronts 500 chunks apart share no
  dependencies and no locks. This is a property of how chunks are requested, so it belongs in the
  pregeneration driver rather than here — Chunky's concentric iterator is what makes the front a
  single ring.
- **Shrink what the features step locks.** It takes 3×3 because vanilla's block-state write radius
  is 1. Every other step locks one chunk and never contends. Narrowing it is a correctness
  question, not a performance one, and would need the same block-for-block verification the GPU
  path got.

For a live server none of this is the binding constraint: there the point of the CPU savings is
tick headroom, and the generation front is set by player movement rather than by a pregenerator.

## Below the 3x3: the lock is the critical path, and it cannot be loosened

Two measurements settled what the earlier rounds left open (2026-09-04, 4,225 chunks, the
GPU build with batched dispatches and the surface decided ahead).

How much the lock costs: `-Dc2me.featuresLockRadius=2` locks a 5x5 instead of the 3x3.

| features lock | wall | workers running | refused |
|---|---|---|---|
| 3x3 (vanilla's write radius) | 31.4 s | 8.5 of 15 | 33.6% |
| 5x5 | 39.2 s | 5.7 of 15 | 59.0% |

One ring more costs a quarter of the run. So the features step's lock hold time -- its
duration, 33 ms per chunk -- is what the front waits on, and everything that shortens the
features step buys wall time at that exchange rate, which nothing else measured this week did.

Whether it can be loosened: the diagnostic that forces radius 0 with the threading detector
silenced (`-Dc2me.unsafeIgnoreThreadingDetector=true`) does not produce a timing; the run
wedges at 95% of the spawn area with no exception, which is what corrupted palette hash tables
do. So the real thing was built: with `chunkSystem.featuresLockRadius` at 0 the features step
locks only its own chunk, every block write is serialised per section and every heightmap,
post-processing, block-entity and tick update per chunk, the bulk section access no longer
holds the detector across a whole ore feature, and initialize-light takes the 3x3 so that no
neighbour writes into a chunk while its light sources are read. A validator
(`-Dc2me.debug.validateChunks=true`) recounts every section and recomputes all four heightmaps
of every chunk after that step: 0 of 128,000 columns wrong, so the write path holds.

The run still wedges, and this time with a stack trace: vanilla's own `TreeFeature.updateLeaves`
reads a leaf it has just placed and sets its distance property on whatever it reads; a tree of
the neighbouring chunk had put a log there in between, `oak_wood` has no distance, the feature
throws, the chunk is marked broken and the spawn wait never ends. Feature code assumes that
nothing else writes near it while it runs, vanilla's included, and the 3x3 is the smallest lock
that makes that true for adjacent chunks. It stays at 1; 0 is kept as the switch that
reproduces the failure, with the write-path serialisation it needs.

What is left in this direction is narrower: exclusive tokens on the chunk itself and shared
ones on the neighbours would let chunks two apart run together (three apart today) while
keeping adjacent ones exclusive; it needs shared locks in the scheduler and still races on a
block that two features more than eight blocks across a border both reach. Not built.

One more trap from the attempt: raising a step's dependency above vanilla's ladder (making
initialize-light wait for the neighbours' features) stalls the pyramid at its edge, because a
neighbour never reaches a status past what its ticket level allows. A lock can ask for that;
a dependency cannot.

## What a chunk is actually doing: 99% of its life is waiting

Three rounds of work removed CPU without moving the wall clock, which is a statement about
the schedule rather than about the work. `-Dc2me.debug.stepTiming=true` now also records, per
chunk, when its first generation step started, when its last one ended, and how long its own
steps ran. Over a 65x65 region:

| | |
|---|---|
| chunks | 4,754 |
| from a chunk's first step to its last | 7.0 s |
| the chunk's own steps, ten of them | 74.8 ms |
| so, waiting | 99% of its life |

A chunk exists for seven seconds and works for seventy-five milliseconds. With 4,754 chunks
finishing in twenty-five, about thirteen hundred chunks are in flight at any moment -- and
nine of fifteen workers have something to do. The concurrency is there; what is missing is
*eligible* work, because almost every one of those thirteen hundred chunks is waiting for a
neighbour to reach the status its own next step requires.

That is the answer to "what are we waiting on": not the CPU, not the device, not the disk.
Each of the ten steps of a chunk needs its neighbourhood one step further along, and the
generator sweeps a front through the region, so the number of chunks whose next step is
runnable at any instant is a property of the front's geometry. A step that becomes cheaper
frees a worker that then waits longer. Only two things change the wall: more chunks eligible
at once, or fewer steps in the chain each chunk has to climb.

The step table, from the same run, is elapsed time inside the step rather than CPU -- the
light step hands its work to the light thread and waits for it, and the noise step waits on
the device:

| step | elapsed across workers | per chunk |
|---|---|---|
| features | 129.5 s (32.0%) | 25.3 ms |
| light | 125.2 s (30.9%) | 26.3 ms |
| structure starts | 72.4 s (17.9%) | 7.5 ms |
| noise | 44.8 s (11.1%) | 8.2 ms |
| surface | 16.7 s (4.1%) | 3.0 ms |
| carvers | 8.1 s (2.0%) | 1.5 ms |

Light is a third of it, and the light thread is busy less than one core: those 26 ms are
mostly a queue. Neither it nor the features step is a wall on its own.

## The mod that was a fifth of the machine

Sampling every running thread of the server showed the fifteen generation workers at 56% of
the process and Distant Horizons, building level-of-detail data for each generated chunk, at
21%. Removing that one jar from the test server, same region, same build:

| | generation time |
|---|---|
| with Distant Horizons | 27 to 30 s, over eleven passes |
| without it | 24, 24 and 24 (25 with the instrumentation on) s |

About four seconds, and the per-step numbers say where they came from: the features step fell
from 32.8 ms to 25.3 ms per chunk and the light step from 39.3 ms to 26.3 ms without a line
of generation code changing. A background thread pool that keeps twelve cores warm does not
only cost its own cores; it lengthens every step it competes with. Worth knowing before
optimising a generator on a machine that is also doing something else.

The jar is gone from the test server and from the pack it is built against; the project it
belongs to ships a Voxy backport for the same job instead. Every timing in this document taken
before that removal was measured against it, and the ones after are four seconds shorter for
that reason alone.

## Which lock, exactly, and what it costs

Nine of a chunk's ten generation steps lock one chunk: their own. Only the features step locks
more, because it is the only step vanilla allows to write outside its chunk, and it locks the
three-by-three square it may write into. So two chunks three apart never conflict, adjacent ones
conflict only while both are in their features step, and at most one chunk in nine can be in that
step at any instant.

A refused lock does not block a worker. `ExecutorManager.tryLock` puts the task on the holder's
listener list and the worker takes the next task; when the holder releases, every parked task is
rescheduled. That is why counting refusals was misleading for two rounds -- a refusal costs
nothing unless there is no other work. The instrument that settles it records how long tasks sit
parked, and the per-second lines show the mechanism plainly:

| queue depth | workers running | refused | parked in that second |
|---|---|---|---|
| 268 | 15.0 of 15 | 6.5% | 7.5 s |
| 39 | 14.1 | 23.3% | 15.2 s |
| 14 | 10.0 | 33.8% | 14.6 s |
| 2.0 | 8.6 | 41.5% | 18.4 s |
| 1.6 | 5.5 | 38.9% | 10.4 s |

When the queue is deep the workers are full and almost nothing is refused. When it drains, half
the attempts are refused and a third of the workers idle: what is left in the front is a set of
features tasks that all conflict with each other.

So the answer to which lock is: the features 3x3, and it binds only when the front is too thin to
offer fifteen mutually non-conflicting chunks. Filling fifteen workers under a one-in-nine packing
needs on the order of a hundred and thirty chunks standing eligible.

### The fix is more eligible work, not fewer conflicts

The tempting move is to ask for chunks on a lattice three apart so that nothing conflicts. It
does not work, and the reason is worth stating: requesting a sparse set does not make the work
sparse. A chunk reaches full only once its neighbours have passed features, so every chunk
between the lattice points still runs its own features step, under its own lock, pulled in as a
dependency. Request order decides when chunks are asked for, not which steps must run. Measured
on this project's own pregenerator, lattice orderings lose badly: 42 s at two apart and 80 s at
four apart against 37 s in reading order, because the separation costs more in locality than the
conflicts cost.

What does work is keeping the front wide, so that the eligible set is large enough to contain a
non-conflicting subset for every worker. Same region, same build, reading order:

**The GPU is on in every row of this table.** It varies queue depth and nothing else, so no
line of it is a CPU-only baseline -- for that comparison see `what-the-gpu-is-worth.md`,
where the same region takes 40 s with the GPU off and 20 s with it on.

| driver | chunks in flight | generation time | workers running | refused |
|---|---|---|---|---|
| Chunky (spiral) | its own | 24 to 26 s | 8.6 of 15 | 31.8% |
| `/c2me pregen` | 64 | 22.2 / 21.8 s | 10.6 | 17.0% |
| `/c2me pregen` | 512 | 18.7 s | 11.0 | 17.1% |
| `/c2me pregen` | 2048 | 19.0 / 18.4 s | 11.4 | 20.0% |

Sixteen percent from the queue depth alone, and about a quarter against the spiral. Note that the
refusal rate *rises* on the faster runs. Parked time rises with it, from 241 s to 391 s, while the
wall falls -- exactly what the mechanism predicts once a parked task is understood as free so long
as its worker has something else to run. The win saturates by five hundred, so the pregenerator's default is now 512 rather
than the sixty-four it was.

