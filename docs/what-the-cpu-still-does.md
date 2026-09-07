# What the CPU still does once the device decides every block

The block fill left the noise step on the GPU and the wall clock at the scheduler's ceiling:
about twelve chunk tasks runnable at once no matter how many workers, and lock refusals that
rose exactly when the queue ran dry ([scheduler-ceiling.md](scheduler-ceiling.md)). With the
front's geometry fixed, the remaining lever is CPU work per chunk -- and that only pays if the
work removed is on the tasks that are actually running, which a fresh profile has to say.

## The profile, on the current build

4,225 chunks, shipped defaults, JFR on the worldgen workers, mapped from SRG to official names
(`tools/profile_worldgen.py` plus a step attribution over the generator entry points):

| step | share of worker CPU |
|---|---|
| features (`applyBiomeDecoration`) | **47.0%** |
| noise (`fillFromNoise`) | 13.6% |
| surface (`buildSurface`) | 12.6% |
| structure starts | 9.5% |
| saving (`ChunkSerializer.write`) | 6.4% |
| chunk-system bookkeeping | 4.9% |
| biomes | 3.2% |
| carvers | 1.9% |
| light, references, spawn | < 1% together |

Inside features, reads dominate: `WorldGenRegion.getBlockState` is 13.9% of all worker CPU on
its own, and a third of that is the lookup chain -- `getChunk(pos)` to `getChunk(x, z)` to
`getChunk(x, z, status, create)` -- rather than the read. Then sculk patches (9.3%, most of it
`MultifaceSpreader` streams), ores (6.3%), `count_on_every_layer` column scans (6.6%), and a
Lithostitched placement condition that rebuilds its density function on every test (4.4%,
3% of it `PerlinNoise.hashCode`, which the density function compiler's structural-equality
mixins made expensive).

Inside noise, the device had already decided every block and the CPU was spending 13.6% placing
them: `setBlockState` per block with its palette lookup, threading-detector semaphore, three
counters and two heightmap updates, plus a palette resize and a 4,096-entry copy per section.
And the height queries structure placement makes -- `getBaseHeight`, a whole column through the
block-state rule with the aquifer -- were 7.3%, mostly under structure starts.

## Five changes, one switch each

**Bulk section write** (`gpuBulkWrite`). `BulkFill` packs each section's palette and 4-bit
storage straight from the fill bytes and hands them to the container through the same
`read(FriendlyByteBuf)` the network uses; the two worldgen heightmaps come from a column scan
of the array, and the fluid-update marks are replayed in vanilla's cell-major order. The loop
never starts. Verified with `-Dc2me.gpu.verifyBulk=true`: every block of 4,794 chunks read back
and compared, heightmaps too.

One trap cost a run: `fillFromNoise` holds every section's threading-detector lock for the
whole of `doFill` -- that is why vanilla's loop writes with `useLocks=false` -- and
`PalettedContainer.read()` takes the same lock, which is a plain semaphore and not reentrant.
The symptom is not an exception but a worker parked forever with nothing in the log. The write
now hands the section's lock back around the read.

**Fast block access** (`fastBlockAccess`). A generation region remembers the chunk it last
read from, checked against the chunk's own position so nothing can tear; a generating chunk
remembers its build limits and section offset instead of asking the level's dimension type on
every read.

**Lithostitched wiring cache** (`cacheLithostitchedWiring`). The `sample_density` placement
condition wires its density function once per (condition, random state) instead of per test.
The wired function is what each rebuild would have produced. The mixin targets another mod's
class, which needs `@Pseudo`: without it the Mixin annotation processor refuses the build with
"target could not be found", and `disableTargetValidator` does not help. Presence is checked
in the plugin through `LoadingModList`.

**Direct section NBT** (`fastSectionNbt`). `ChunkSerializer.write` encodes each section's
block states and biomes through DataFixerUpper codecs; the same tag is now built directly --
`NbtUtils.writeBlockState` per palette entry, the registry key per biome, the packed long array
as `data`.

**Device-side aquifer cells** (`gpuAquiferCells`) and **height queries** (`gpuHeightQueries`):
see below.

## Measured

Paired and alternated, four Chunky passes of the same region on fresh worlds, the first four
switches together:

| | wall | load |
|---|---|---|
| all off | 35.6 s, 35.7 s | 16.1, 17.4 cores |
| all on | **33.3 s, 33.1 s** | 16.0, 16.6 cores |

6.6% of wall clock at the same load, on top of the 23% the fill had already taken.

## Moving the aquifer's cells onto the device

The last per-chunk input the host computed for the fill was the aquifer cell table: one cell
per 16 x 12 x 16 block region, placed at a random point inside it, with a fluid level and type
decided from the terrain surface at up to thirteen columns around it. The host computed it
through a cross-chunk cache and uploaded 4.9 KB per chunk; 1.85% of worker CPU, and the same
walks again behind every height query.

It is pure density-function work -- the initial density without jaggedness, then the
floodedness, spread and lava noises and the erosion and depth of the deep-dark test -- so the
fill program now emits those six graphs as functions and decides the cells itself. What was not
obvious was the shape. The first version gave each cell one work item that walked its thirteen
columns in sequence, as vanilla does, and a dispatch took most of a second: a single GPU lane
chaining a hundred dependent evaluations of a large graph is about a hundred times slower than
a CPU core doing the same. Vanilla's early exit and its cache had been doing the real work.

The version that stays is three kernels. `lookup` derives each cell's random point and reads
its status out of a device-resident table keyed by grid coordinates, or marks it pending;
`walk` gives every (pending cell, column, row) its own work item -- one evaluation of the
initial density, folded into the column's surface level by atomic max, since the first row from
the top to clear the threshold is simply the highest row that does; `finish` runs vanilla's
`computeFluid` over the thirteen levels and writes the status to the cell and the table. The
table is 16 MiB of 64-bit entries written with plain stores: an entry is a pure function of its
key, so racing writers agree and a collision is an eviction.

The random point is exact -- it is Xoroshiro integer arithmetic. The level is a threshold
decision over noise, so in single precision it can differ where the noise sits within a
rounding error of 0.390625 at one of the rows: measured at 1,107 levels in 2,999,250 cell
comparisons (0.04%), which through the fill became 53,584 differing blocks in 967,215,185 -- one
in eighteen thousand, against the 16 in 234 million of the fill alone, because one cell's level
sets a whole pocket's water. The random points matched in every one of the three million. In
double precision the cells matched exactly for as long as that run was allowed to go on.

## Height queries as a chunk's height map

With the cells on the device, `iterateNoiseColumn` is a column of the fill. The first design
answered it as one: a work-group per query, the interpolated graphs at the query's four corner
columns into local memory, one work item per row through the shared aquifer function, and an
atomic max for the highest accepted row. It was exact -- 10,421 queries compared against the
CPU walk in single precision, 0 differed -- and it was slower than the CPU: 50 ms a dispatch,
one query per dispatch, because a query's caller cannot issue its next query until this one
returns, so the batch window never had company, and each query paid for its chunk's cells,
corners and a round trip alone.

The queries cluster by chunk: a chunk's structure starts ask about its own columns, several
times over, before the chunk has any terrain. So the device now answers a whole chunk at once.
`c2me_fill_heights` is the fill's per-block body with a different ending -- instead of a state
per block it keeps, per column, the highest row each predicate accepts, by atomic max: not-air
for `WORLD_SURFACE` (and `MOTION_BLOCKING`, the same test over the fill's states) and solid for
`OCEAN_FLOOR`. One dispatch per chunk -- cells, corners, heights, 2 KB back -- cached host-side
per dimension, computed once however many workers ask at once, and every later query for the
chunk is an array read. It is the same numbers the column walk would produce: the column's
one-cell NoiseChunk interpolates between the same lattice corners, its aquifer is the chunk's
grid, and vanilla passes the empty beardifier, so the height map is computed with no pieces.

Verified with `-Dc2me.gpu.verifyColumns=true`, which answers from the height map *and* walks
the column on the CPU.

## The shape that made the device work cheap: hoisting the flat caches

The three-kernel cells were exact and still too slow: 45 ms per height map under
verification, a run of 73 s against 33 s with the switches off. The walk gives every (cell,
column, row) a work item, 386k per fresh chunk, and each one evaluated the whole initial
density -- whose continents, erosion and ridge noises and the splines over them sit under
`flat_cache` markers and depend on the column alone. Vanilla evaluates those once per quart
column at y = 0; the walk was evaluating them 97 times per column.

So the host lifts every flat-cached sub-graph out of the walk graph before it is compiled, into
a separate "column" function with one slot per sub-graph, and the walk graph reads the slot
where the sub-graph stood -- through the same interp array the fill uses for its corner blends,
since a flat cache is the same kind of thing: a value decided before the graph runs. A prelude
kernel runs the column function once per (pending cell, column); the walk then costs each row
only the arithmetic that actually depends on y. A flat cache nested inside another's sub-graph
takes the lower slot, and the column function reads earlier slots through the very array it
writes. No change to the emitter: the transformation is on the AST, and the emitter already
knew how to read a slot.

That took a height map from 45 ms to 6.8 ms, with the cell and block verification counts
unchanged to the last digit. The same lift applied to the nine interpolated corner graphs --
the offset, factor and jaggedness splines appear in several of them and are now computed once
per corner column for all -- is what every fill and every height map pay for the lattice.

Two more things mattered, both about latency rather than work. The height maps share the
fill's stream pool, and each is a short dispatch a worker waits for: with three streams the
wait for a free stream was longer than the map itself, so six is the default now. And a
structure step's first query still waited for its chunk's map -- a few milliseconds on the
critical path of every chunk, which is exactly the shape of cost the scheduler ceiling
amplifies. A profile of that configuration showed the CPU work had gone -- structure starts
down from 9.5% to 4.6% of worker CPU, noise from 13.6% to 7.8% -- while the wall clock stood
still. So the chunk system now says when it has *scheduled* a structure step
(`GenerationHooks.structureStartsScheduled`, fired from the scheduler's thread when the
dependencies are met and the task is queued), and the map is computed on a prefetch thread in
the gap before a worker picks the task up; the query then finds it waiting.

## Deciding chunks ahead, and giving the CPU back what it had

Even with the map waiting, the "on" configuration did not beat "off", and a profile of it said
why: the CPU work had moved, not gone. With the cells decided on the device, the CPU aquifer's
cross-chunk cache was no longer warmed by the noise step -- and the carvers probe the aquifer
for every block they carve, so they went from 1.9% to 5.2% of worker CPU, recomputing the cells
the device had just decided. So the device's cells now come back with every dispatch (4.9 KB)
and are written into the CPU cache, `AquiferCellCache` in c2me-base, which the optimised aquifer
reads and the GPU module seeds. One trap there: the two shared statuses -- the water at sea
level and the lava below the cutoff -- are compared by *reference* throughout the optimised
aquifer, and seeding equal copies made every seeded cell look different from its CPU-computed
neighbours: 936,028 fluid ticks scheduled in one region that vanilla would not schedule. The
seed uses the generator's own picker objects.

And since the prefetch already decides every block of the chunk to answer the height
queries, it keeps the blocks. The noise step of a chunk with no structure pieces -- the beard
is the one input the prefetch cannot know -- takes them as they are and dispatches nothing;
72% of the region's chunks did. The height maps are derived from the same bytes on the host,
the way the bulk write derives its heightmaps, so there is no height kernel any more.

## Biomes as part of the same decision

The biome step samples six climate functions of the router at every quart position of the
chunk and finds the nearest biome in the dimension's parameter list -- 1,705 entries on this
pack. Both halves are the device's kind of work. The six graphs are compiled into the fill
program like the others, five of them hoisted to their quart column since vanilla flat-caches
them, and a kernel per quart quantises the six values exactly as `Climate.target` does and
tests every entry of the uploaded table in the same 64-bit integer fitness, the earliest of
the best winning a tie (vanilla's R-tree, seeded with each thread's last result, is not
deterministic on ties either). The result rides along with the chunk decided ahead; the biome
step writes it into the chunk through vanilla's own loop, behind a resolver that reads it.

Only a plain `MultiNoiseBiomeSource` qualifies, and only chunks that neither blend with old
terrain nor carry below-zero retrogen -- both wrap the resolver with logic the device does not
have. `-Dc2me.gpu.verifyBiomes=true` lets vanilla decide and compares every quart: 16,299,008
compared, 30,747 differ (0.19%), and every reported one is the same pair, `deep_caves` on the
device against `frostfire_caves` on the CPU. Their boxes are adjacent in depth -- one ends at
1.2, the other starts at 1.3, with offsets 0.1 and 0.015 -- and between them their fitnesses
cross within a single quantum of depth, which is where a last-place difference in a
single-precision `depth` lands. The boundary moves by a quart; the search is the same.

A second thing the first verification run showed was that not one chunk's biomes had been
decided ahead. The prefetch queue runs thousands deep when a pregenerator drives the front,
and a step whose chunk was still queued dispatched its own copy while the prefetch later did
the same chunk again. Each chunk's slot in the cache now carries a claim: the queued prefetch
and any step that needs the chunk race for it, whoever wins computes, the other waits for that
one dispatch or, for the prefetch, finds nothing left to do.

## Surface rules as a compiled kernel

The surface step is the last of the chunk's shaping steps that vanilla does block by block:
every column is walked from the block above its highest non-air block to the bottom, three
numbers are kept as it goes -- how many stone blocks are above, where the water above began,
how deep the stone below runs -- and for every block that is still the default block the
dimension's rule tree is asked what it should become. The tree is a sequence of conditions
over those numbers, over the biome at the block, over threshold noises sampled once per
column, over positional randoms and over the terrain's preliminary surface; a sequence tries
its rules in order until one yields a state. That structure is nested `if` blocks with early
returns, so `CLSurfaceRules` compiles the tree -- the very `RuleSource` objects vanilla would
interpret, read through accessors -- into one OpenCL function, and `surface.cl` carries the
walk, the conditions and the biome lookup around it. Terralith's tree compiles to 68 noises,
82 biome lists, 50 states and 5 positional randoms in 68 KB of source; the program's compile
went from three seconds to twenty-eight.

The pieces vanilla reaches from the tree are reproduced where they run, not approximated:

* The biome at a block is `BiomeManager.getBiome` -- the fiddled zoom over the stored quart
  biomes, eight candidate corners scored with a linear congruential hash of the zoom seed --
  over a six-by-six grid of quart columns the host gathers from the chunk and its neighbours'
  bordering quarts, which the region holds at biome status or better.
* The noises are density-function roots of their own, each sampled at (x, 0, z) by its own
  generated function and only when a condition first asks; a column's rules typically reach a
  handful of the 68.
* The positional randoms are the same Xoroshiro factories, seeded from the same coordinate
  hash, drawn the same number of times in the same order: the surface depth's quarter draw and
  the vertical gradients' float.
* The preliminary surface level at the chunk's four surface-cell corners is the same walk the
  aquifer cells use, so the surface needs the cells on the device.
* The `temperature` condition is `Biome.coldEnoughToSnow`: the biome's temperature through
  its frozen modifier and the height cooling above y 80, with the three two-dimensional
  simplex noises behind them uploaded from the game's own permutation tables, in float where
  vanilla is float.

The host's part is reading and writing. The chunk's blocks are read as four classes -- air,
the default block, a fluid, anything else -- through each section's serialised palette and
packed ids, since that is all the walk distinguishes; the result is one palette code per block
or a mark for unchanged, with the changed range of each column. Writing is where the vanilla
step's CPU time mostly went: every block placed went through the chunk's block setter with
its heightmap updates, and the deepslate gradient alone places sixty-odd blocks in every
column. A section with few changes now takes them one by one without locking, a section with
many is repacked and read in whole, and the two heightmaps the step maintains are primed once
at the end; fluids placed are marked for post-processing as the block column would have.

Vanilla's walk has two biome-specific extensions, and they are carried too, because a first
run left 28% of the region's chunks to the CPU for them. A column whose top is in eroded
badlands gets the pillar treatment before the walk: where the pillar noises say a pillar
stands, the air from its height down to the first block becomes the default block, kept as a
range the walk reads through and written where no rule replaces it. A column in a frozen
ocean gets the iceberg after the walk: the berg's height from the iceberg noises, trimmed
where the biome is warm at sea level, then a top-down pass over the column as the rules left
it, turning air below the berg's top and water above its root into packed ice, or snow near
the top, each with the same random draws in the same order, including the ones vanilla's
short-circuit tests skip. The chunk-level flag the kernel could raise is kept for a case the
kernel cannot handle; nothing raises it today.

`-Dc2me.gpu.verifySurface=true` builds every chunk on the device, lets vanilla build it, and
compares every block. In double precision, over a 257-chunk-radius region: 182,386,688 blocks
compared, 0 differ, all 1,019 chunks on the device.

The same check on the last build of this round, with the fill, the cells and the heights
verified alongside: 182,566,912 blocks compared, 0 differ. In single precision, the build
that ships, over a 65x65-chunk region and its border: 976,994,304 blocks compared, 686 differ,
one block in 1.4 million, the near-ties at noise thresholds that single precision resolves the
other way. The fill in the same pass: 977,071,844 blocks, 247 states differ, 0 fluid ticks;
the cells 35 levels in 3,028,824; the heights 0 in 10,447; the biomes 30,748 quarts in 16.4
million (0.19%, the climate ties). `-Dc2me.gpu.fp64=true` makes all of it exact.

## Where the GPU's time went, and giving it back

With the surface on the device the sampler put the game at 58% of the GPU's compute engine,
next to the 18-22% a desktop wallpaper takes on this machine at all times, and every fill
dispatch waited about 2.5 ms for one of the six streams. Three things about that were waste.

The surface dispatch is short and a worker waits on it, and queued behind the fills for one
of their streams it waited longer for the stream than for the device: 6.4 ms per chunk against
0.4 ms to read the chunk's blocks and 0.3 ms to gather its biomes. The surface now has streams
of its own (`c2me.gpu.surfaceStreams`, four).

Writing the surface back cost 1.9 ms per chunk, most of it repacking the sections the
deepslate gradient rewrites almost whole. The repack no longer looks every block up: the
section's own palette stays as it is, by id, the states the rules placed are appended, and only
the changed blocks are looked up.

The largest waste was the fill itself. A chunk decided at its structure step is decided without
a structure beard, which is right for the height queries and for the two chunks in three that
have no pieces; the third had its noise step dispatch a second fill of its own, so 28% of all
fill dispatches were repeats. The references step is the first that knows a chunk's pieces, so
the beard is built there the way the noise step builds it and a fill with it is queued two
steps ahead; the noise step takes it, or waits for the one dispatch in flight, and the cells and
heights of the beard-free decision stand. `-Dc2me.gpu.verifyAhead=true` dispatches the step's
own fill for every chunk taken and compares block for block.

What the profiler measured. With `-Dc2me.gpu.profilePipeline=true` every kernel of every
dispatch carries a timing event. Over 9,000 fill dispatches: 5,696 us of host wait per
dispatch, of which the device worked 1,861 us -- cells lookup 5, cells prelude 153, cells walk
56, cells finish 278, corner prelude 192, corners 308, blocks 191, climate prelude 132, biomes
471, readback 75 -- a third of the wait. Over 3,685 surface dispatches: 5,371 us of host wait,
2,238 us of device time (corners 163, columns 1,998, readback 77), 42%. The device was busy 48%
of the wall clock from the first dispatch on. Two thirds of every fill's wait was queueing and
launch rather than kernel time, and the device idled half the run: the case was for launching
less often, not for faster kernels.

The three remedies, measured. The streams of the surface's own did not shorten its wait: 6.2
to 6.5 ms per chunk before and after, because the wait is the dispatch's own device time, its
two transfers of the chunk's column codes and the launch latency, not the queue behind the
fills. The repack by id writes a chunk in 1.2 to 1.8 ms against 1.9 ms, inside run-to-run
spread. The beard prefetch did what it was built for: of 5,120 chunks, 1,007 were decided ahead
with their beard and 927 of those taken by their noise step; with the 3,704 taken without
pieces, 90% of noise steps now take a fill decided ahead and 10% dispatch their own (verified
under `verifyAhead`: 134,266,880 blocks compared, 0 differ).

Batching the fill-ahead (`c2me.gpu.fillBatch`, default 8). A prefetch thread drains up to
eight queued chunks into one dispatch of every fill kernel: one launch of each, one upload, one
readback. The buffers a member owns are indexed by the member; the world-level ones are read
once -- and a member index applied to one of those (the ore random's seed halves, read as
`seeds[m * 2]`) was right for member 0 and wrong for every other: 7,733 of 134 million blocks
differed under `verifyAhead`, tens to hundreds per chunk in the ore veins, invisible one chunk
at a time. Fixed, the batched fill is exact (134,266,880 blocks compared, 0 differ, at 3.4
chunks per dispatch on a 17x17 region, where the queue is rarely full). The device time per
chunk decided ahead fell from 7 to 8 ms to 2.6 ms, and on the 65x65 region, alternated:

| pass | chunks per dispatch | wall | fill dispatches | wait for a stream | GPU share (java) |
|---|---|---|---|---|---|
| B1 | up to 8 | 30.2 s | 4,523 | 1.4 ms | 45% |
| U1 | 1 | 33.0 s | 10,835 | 2.3 ms | 71% |
| B2 | up to 8 | 30.4 s | 4,490 | 1.1 ms | 35% |
| U2 | 1 | 33.2 s | 10,837 | 2.5 ms | 71% |

Eight percent of the wall clock, with the device's share of the run down by a third, for
the same blocks. The surface on the device, measured again with batching as the default:

| pass | surface | wall | surface per chunk: read / biomes / dispatch / write | GPU share (java) |
|---|---|---|---|---|
| S6 | device | 30.1 s | 0.28 / 0.25 / 6.04 / 1.57 ms | 44% |
| N6 | CPU | 32.9 s | -- | 41% |
| S7 | device | 30.4 s | 0.41 / 0.35 / 6.43 / 1.72 ms | 40% |
| N7 | CPU | 32.9 s | -- | 42% |

The surface on the device is worth 2.5 to 2.8 s of the 33 s region. S5, U1 and U2 -- the same
configuration with batching off, spread over the night -- agree at 33.0 to 33.2 s, which is
the run-to-run spread these pairs were taken in.
The 35.6 and 40.0 s of the round before were taken with a wallpaper holding a fifth of the
device and one fill in three repeated; they are not comparable with these.

Fewer dispatches. The inventory after batching, for 5,120 chunks: 4,483 fill dispatches,
5,115 surface dispatches -- one per chunk, with a worker waiting six milliseconds on each -- and
some 530 of the biome kernels alone. Three changes take that down.

The fill batches averaged 2.6 chunks with eight allowed, because the three prefetch threads
drained the queue as fast as the scheduler filled it. A drain that holds less than a batch now
waits up to 1.5 ms for company (`c2me.gpu.fillLingerMicros`), unless a step is already blocked on
one of its chunks; and a step that has to decide its own chunk takes three queued chunks along
(`c2me.gpu.fillHitchhike`), since its dispatch happens anyway. The cache of chunks decided ahead
grew from 4,096 to 16,384: a pregenerator's structure ring runs nine thousand chunks ahead of its
noise steps, and a fifth of them were evicted before their step came, which then dispatched its
own fill and its own biomes. Together: 3.4 chunks per fill dispatch, 3,300 fill dispatches, and
94% of noise steps taking a fill decided ahead against 90%.

The surface is decided ahead (`c2me.gpu.surfaceAhead`). The references step is the first that
knows whether the noise step will fill a chunk with a beard, so it queues the chunk's surface
behind the fill the noise step will take. Two threads of their own drain the jobs in batches
(`c2me.gpu.surfaceBatch`, sixteen), from the fill's bytes -- each fill code maps to a surface
class -- and from the biomes the device decided for the chunk and its eight neighbours, which the
biome step writes into the chunks unchanged. The surface step reads its chunk as before, hashes
the classes and the biome grid it gathers, and takes the result only if both hashes equal the
job's: the same inputs to the same kernel are the same blocks, and the dispatch is the one thing
it skips. Anything else -- a job not yet decided, a neighbour whose biomes the device did not
decide, a chunk whose blocks differ -- and it dispatches as it did. Two things kept the hit rate
down at first: the surface drains queued behind hundreds of fill drains on the fill's threads,
and the biome table used to be uploaded by the first biome step, so the thousand chunks decided
before it carried no biomes; the fill-ahead uploads the table itself now. In double precision the
surfaces taken ahead are exact: 186,171,392 blocks compared, 0 differ, 475 of the chunks taken
ahead. On the 65x65 region 89% of surface steps take their result ahead (4,547 of 5,113; 297
arrived first, 423 had a neighbour without device biomes), the surface dispatches fall from
5,115 to 576 by the step plus 1,850 batches, and the step's own cost per chunk from 8.3 ms to
2.4 ms.

The third change queues fills before their scheduling. The instrumentation added for this round
counts what a step does when it needs a chunk: on the previous build, 1,371 steps dispatched their
own chunk (10 ms each) and 4,897 waited on a dispatch in flight (7 ms each), 48 worker-seconds a
region, because a fill queued when the step is scheduled is rarely done when the step runs a
moment later. The chunks around a scheduled one are scheduled next, so their fills are queued at
once at a lower priority (`c2me.gpu.prefetchRadius`, two) and promoted when their own scheduling
comes. It does what it was built for -- 960 waits of 11 ms and 326 own dispatches against 4,681
and 822 -- and fills a fifth more chunks than the region generates, for the same wall clock;
it ships off (`c2me.gpu.prefetchRadius`, zero).

What did not move is the wall clock:

| pass | dispatch batching, surface ahead | prediction | wall | fill dispatches | surface dispatches by the step | steps waiting on a fill | GPU share |
|---|---|---|---|---|---|---|---|
| A1 | on | off | 31.4 s | 3,317 | 572 | not yet counted | 39% |
| O1 | off | off | 31.4 s | 4,374 | 5,118 | 4,897 x 7.1 ms + 1,371 own x 10.1 ms | 45% |
| A2 | on | off | 31.3 s | 3,303 | 576 | 4,681 x 7.9 ms + 822 own x 12.0 ms | 38% |
| P1 | on | on | 31.8 s | 2,524 | 614 | 960 x 10.8 ms + 326 own x 13.5 ms | 35% |

Half the dispatches and thirty worker-seconds of waiting gone, for the same thirty-one seconds.
That is the ceiling measured on 2026-09-02 and written up in `scheduler-ceiling.md`: on this
pack the pregenerator keeps about twelve tasks eligible at a time, the front alternates between
bursts and troughs, and work removed from a step does not shorten the run once the step is no
longer what the front waits on. The dispatch count and the device's share of the run are what
these changes buy -- headroom for a live server, whose ticks share the cores and the device with
generation -- and they are kept on for that.

## The features step, by feature

With the dispatches gone the features step is where the worker CPU is -- 49% of it -- and
the lock it runs under is what the front waits on (`scheduler-ceiling.md`, the 5x5 measurement).
A JFR recording of the region attributed the step's samples to the feature running, by class,
since the runtime carries SRG member names (`tools/profile_features.py`):

| share of the step | what | where its time goes |
|---|---|---|
| 17.1% | `OreFeature` (vanilla ores; Mekanism, Immersive Engineering and Create ores add 3%) | the ellipsoid loop, section lookups, palette ids on write |
| 14.2% | `CountOnEveryLayerPlacement` | block reads: a column walked block by block, once per layer |
| 14.0% | `ReplaceBlobsFeature` (+2.3% through a random selector) | block reads and writes over a Manhattan blob |
| 13.7% | `SculkPatchFeature` | the multiface spreader's streams, state property lookups |
| 10.2% | `PlacementFilter` (block predicates, biome filter) | block reads |
| 4.6% | `VegetationPatchFeature` | noise, block reads |
| 3.7% | `EnvironmentScanPlacement` | block reads |
| 1.9% | structure pieces (`PoolElementStructurePiece`) | template processing |

The read path itself is already two lookups and a bit-storage read (`block_access`), so what
is left is the number of reads and the machinery around them, feature by feature. Two were done:

The layer placement walks a column from the heightmap down for every layer it places on, and
a ground transition needs an empty block above a non-empty one, so a section can be passed in
one step when its palette says it holds only air, or no empty block and no bedrock at all
(`vanillaWorldGenOptimizations.fastLayerScan`). The answer is vanilla's by construction;
`-Dc2me.verifyLayerScan=true` compares every walk against vanilla's: 200,000 walks, 51,904 sections passed in one step, 0 differ.

The multiface spreader, which sculk veins and the sculk patch spread through, builds a stream
over the six directions for every spread and short-circuits on the first that works; the same
loop in the same order makes the same calls and the same random draws
(`vanillaWorldGenOptimizations.sculkSpreaderLoops`).

Neither moves the wall clock of a pregeneration, alternated on the 65x65 region:

| pass | layer scan + sculk loops | wall |
|---|---|---|
| F1 | on | 29.6 s |
| F0 | off | 29.3 s |
| F2 | on | 29.5 s |
| F0b | off | 29.2 s |

which is what the lock measurement predicts: the two take perhaps a tenth off a 33 ms step, and a
tenth of the hold time is inside the spread of a pair. They are kept for the CPU they save on a
live server, where the features of a chunk loaded near a player run between ticks.
## Buying speed with the world: stamped ores

Everything above keeps the world identical. The features step is the place where that rule is
worth questioning, because the cost there is not a computation whose result anyone can see. An
ore blob is a chain of spheres laid along a random line; the chain is drawn fresh for every blob
in the world, and two thirds of the feature's samples are that arithmetic and the build-height
check it does per position, ahead of reading and writing the blocks.

The shape is a function of the random draws alone -- nothing in it depends on where the blob is
-- so `approximateFeatures.ores` builds thirty-two shapes per blob size once, by running
vanilla's own geometry at the origin and recording the offsets it visits in the order it visits
them, and a placement then draws one number to pick one. What survives: the anchor positions,
the sizes, the shape distribution, the target rules that decide stone from deepslate, the
air-exposure discard, and vanilla's write path, which for ores goes straight into the section
without touching a heightmap. What does not: a particular blob's shape is one of thirty-two
rather than one of very many, so two blobs of a size can be identical, and the test that skips a
blob lying above the terrain is taken at the blob's centre instead of over its whole footprint.

Measured on the same 17x17 region generated twice, once with the switch and once without, by
counting every ore block in the region files (`tools/count_blocks.py`):

| | ore blocks per chunk |
|---|---|
| vanilla shapes | 307.8 |
| stamped | 309.7 |

Six tenths of a percent more ore overall, and the individual ores within a few percent either
way. The world is a different world -- the same seed with the switch on and off gives different
blobs -- but it is the same world to play in, and each is stable and reproducible on its own.

Off by default, because it is the first switch here that changes what the generator produces.

## Stone patches, without giving anything up

The patch feature that terrain mods use to scatter one stone through another
(`ReplaceBlobsFeature`, 16% of the features step on this pack) spends its time differently: two
thirds of it is in the chunk's write path, and a third of that in the loop that walks the four
heightmap types for every block written. None of that can change anything when the block going
in and the block coming out are bookkept identically -- the same heightmap classification, the
same light emission and occlusion, no fluid, no block entity, no point of interest, no
post-processing. `vanillaWorldGenOptimizations.fastBlobWrites` tests the pair once per patch and,
when they agree, writes through the section as the ore feature does; any other pair is left to
vanilla. Positions, radii, draws and order are unchanged, so the world is unchanged, and the
heightmap validator (`-Dc2me.debug.validateChunks=true`) confirms nothing was skipped: with both switches on, 128,000
columns over 500 chunks recomputed from the blocks, none differing from the heightmap that
was stored.

### What the two are worth

Together they take a third of the features step off the CPU, and the wall clock does not notice:

| pass | stamped ores | patch writes | wall | java, cores busy |
|---|---|---|---|---|
| N1 | off | vanilla | 29.3 s | 18.1 |
| Y1 | on | by section | 29.8 s | 13.9 |
| Y2 | on | by section | 29.7 s | 11.3 |
| N2 | off | vanilla | 29.5 s | 16.7 |
| D1 | off | by section | 29.5 s | 17.1 |

Four to five of the machine's cores freed, nothing gained in wall time. This is the same wall
the GPU work ran into and the lock measurement explained: the front keeps about twelve tasks
eligible, and a step that finishes sooner only waits longer for its neighbours. What the CPU
buys is a server that generates chunks while it ticks, which is where a third of the features
step is worth having.

### What the process is actually burning

A caveat that took three rounds of "the CPU went down and nothing happened" to state
properly: the cores a pregeneration occupies are not all generation. Every running thread
sampled over one recording of the 65x65 region, by what it belongs to:

| share of samples | threads |
|---|---|
| 56.4% | C2ME's fifteen worldgen workers |
| 20.9% | Distant Horizons, building level-of-detail data for each generated chunk |
| 5.8% | the server thread |
| 4.1% | the main thread |
| 3.7% | the light engine |
| 2.9% | Forge's Worker-Main pool |
| 1.4% | chunk IO |
| 0.7% | BlueMap |
| 4.1% | JIT, GC and the rest |

So of the eighteen cores the process shows, roughly ten are generation, four are a mapping
mod that scales with the chunks generated, and four are the runtime and the server itself. A
third off the features step is a sixth off the worker share and a tenth off the process,
which is the size of the move the load samples show. It also means that on this pack a
pregeneration spends a fifth of the machine on something that is not generation at all.

### Where the rest of the step is

Sampled by which feature's code is on the stack, under the features step, on the same region:

| share | feature |
|---|---|
| 20.4% | ores, vanilla and modded |
| 16.1% | stone patches |
| 14.2% | the count-on-every-layer placement |
| 13.8% | sculk patches and the multiface spreader |
| 6.5% | vegetation patches and growths |
| 0.2% | trees |

Trees are the surprise, and worth recording because they are the obvious thing to reach for:
on this pack's terrain they are two thousandths of the step, so a stamped tree would buy
nothing here. Sculk is the largest piece left, and it is a spreading simulation rather than a
shape, so approximating it means precomputed patches conformed to the cave floor -- a bigger
change in look than a blob whose shape repeats.

## What is left

Features at 47% is where the CPU is, and most of it is mod and vanilla feature code that reads
terrain and rolls dice in an order the world depends on. Reads are cheaper now; the sculk
spreader's streams, the ore feature and the per-layer column scans are each a few percent and
each a rewrite that has to keep the random sequence intact.

On the device side what is left is small: the surface step still reads its chunk and writes
the result back, 2.4 ms per chunk, which the noise step's bulk write could absorb if it wrote
the post-surface blocks in one pass; and the surface batches average under three chunks
because jobs arrive at the rate of references steps, so a longer linger would trade dispatches
for a few more steps arriving first. Neither would move the wall clock on a pregeneration; both
would on a server whose ticks share the machine.
