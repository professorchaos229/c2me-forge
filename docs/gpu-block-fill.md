# Moving the whole noise step to the device, not just the corners

Until now the GPU took one thing: the corner lattice an `interpolated` density function is
evaluated at. That is where the noise lives, and it was the right first target. But it left the
per-block half of the noise step on the CPU, and once the corners were free that half was
**half of all worldgen CPU** -- the aquifer's nearest-cell search alone, which runs for every
non-solid block above ground, was the largest single item in the profile.

So the device now decides the blocks too. One dispatch per chunk answers, for each of its
180,224 block positions, which block state goes there: it blends the corner grids, adds the
structure beardifier, evaluates the outer density arithmetic, runs the aquifer, and runs the ore
veinifier. The CPU loop keeps its shape and reads the answer out of a byte per block.

## What the kernel is

`fill.cl`, appended after the generated density code, with the chunk shape and the dimension's
settings baked in as defines -- every chunk of a dimension shares them and the program is built
per dimension anyway. Work items are one per block, column-major, so a wavefront walks up one
column: the branch a block takes changes a few times per column and then holds for long runs.

Three things are uploaded per chunk: the corner grids, the aquifer's cell table (position and
packed fluid status for every cell, computed through the same cross-chunk cache the CPU uses),
and the structure pieces. Everything else is per dimension and uploaded once.

**Lazy evaluation matters as much as the arithmetic.** The first version put all four vein
functions in the fused root, so every block paid a Perlin sample for `vein_gap` -- a value
vanilla computes only for a solid block inside the vein Y range that has already passed a random
roll. The aquifer barrier is the same story. Both are now separate functions the kernel calls
from inside the branch that wants them.

## Results

Amarena, 283 mods, Tectonic + Terralith, 4,225 chunks at (4096, 4096), quiet machine, each pass
on a freshly deleted world with the region files counted afterwards to prove it generated:

| | wall | worker cores | |
|---|---|---|---|
| CPU only | 48.3 s | 19.0 | |
| GPU, corners only | 46.5 s | 17.0 | 4% faster |
| GPU, corners + block fill | **38.1 s** | 17.4 | **21% faster** |

All three in single precision where the GPU is on. The fill kernel runs at 102 M blocks/s,
1.76 ms per chunk, and waits 82 us for a stream -- a chunk is already 180k work items, which
fills the device without any cross-chunk batching.

**Double-precision parity mode is still a loss**: 64 s against the CPU's 48 s, because this part
runs FP64 at 1/32 rate. The block fill does not change that verdict; it makes the fast mode
faster.

## Then the corners moved onto the device too, and that is where it stops

The corner lattice was still computed by a second program, downloaded to the host, and uploaded
again for the fill -- and that program ran on a single command queue every worker blocked on,
whose accumulated dispatch time was close to the whole wall clock. It looked like the
bottleneck. So the fill program now computes the lattice itself: `c2me_fill_corners` writes
straight into the buffer `c2me_fill_blocks` reads, both enqueued on one in-order queue, and the
grids never cross the bus. Chunks that take the fill path do not run the corner program at all.

**It changed the wall clock by nothing**: 44.7 and 44.8 s across two runs against 43.7 s for the
previous design in the same session. Neither did more command queues (42.6 s at two, 42.4 at
three), more fill streams (44.7 s at six), or reserving a share of chunks for the CPU
(`gpuCpuSharePercent`: 44.9 s at 20%, 43.9 at 35%, 44.6 at 25% on the fused build). Every one of
those numbers sits inside the run-to-run spread.

That flatness is the result. A fresh profile says why:

| where worker CPU goes now | share |
|---|---|
| `PalettedContainer` writes | 17.8% |
| the whole noise fill loop | 15.1% |
| surface rules | 9.4% |
| **waiting for the device** | **0.0%** |

Workers no longer wait for the GPU at all, and the noise step -- 55% of worker CPU before any of
this, 27% after the block fill -- is down to 15%. What is left is block-state storage, surface
rules, biomes and features, none of which a density-function kernel can take, on top of the
scheduler ceiling of roughly twelve simultaneously runnable chunk tasks. The device is busy
about a fifth of the run.

The fused design is kept anyway: it is bit-exact, it removes a program, a queue and 180 KB of
round-trip per chunk, and it lowers worker CPU (13.6-15.1 cores against 15.4). On a live server
that headroom is the point, even when pregeneration wall time does not move.

## The precision choice, deleted

Two config keys used to decide whether kernels ran in double precision (`gpuVanillaParity`) and
whether single precision was permitted (`gpuSinglePrecision`). Both are gone; kernels are always
single precision.

The double-precision mode existed to guarantee GPU terrain matched the CPU bit for bit, on the
assumption that anything less would show as a seam wherever a chunk fell back to the CPU. That
assumption was never measured. It is now, block for block across a region:

**16 blocks differed out of 233,968,719** -- one in fourteen million, about one block per ninety
chunks. Every one had a density within a millionth of zero, the solid-or-air threshold, which is
the only place a last-place rounding difference can change an answer. There is no seam; there are
occasional single blocks of stone or air. For scale, this pack's feature placement differs in
roughly a third of its chunks between two *identical* CPU-only runs, so the precision difference
sits four orders of magnitude below the variation the game already has against itself.

What the guarantee cost was not small: a consumer GPU runs FP64 at a fraction of its FP32 rate --
1/32 on an RX 7900 XT -- so parity mode made the device slower than the CPU it was meant to
relieve, 77 s against 55 s. `-Dc2me.gpu.fp64=true` still forces double precision, undocumented,
because the bit-exact comparison is how these kernels are verified.

**FP16 was considered and rejected**, on two independent grounds. Range: worldgen feeds block
coordinates up to +-30 million into the noise lattice, and FP16 tops out at 65504 with a 10-bit
mantissa -- a coordinate of 4096 has already lost its fraction, and `wrap()`'s division by 2^25
has no room at all. Only the final blend between corner values lives in a small enough range, and
that is a rounding error's worth of the total work. And futility: the device is not the
constraint, so doubling arithmetic throughput cannot shorten a run in which waiting for the
device is 0.0% of worker CPU.

## Shipped defaults, measured out of the box

With the config file deleted and regenerated from the new defaults -- no hand edits, the state a
user gets on first boot:

| | wall | worker cores |
|---|---|---|
| GPU off | 50.3 s | 19.7 |
| shipped defaults | **37.7 / 39.8 s** | 18.1 |

**23% faster**, paired, same region, fresh world each pass with region files counted.

## What was left to move, and what was left to stop doing

With the device idle four fifths of the time, the question became what else could be sent to it.
The profile's answer was: almost nothing. All remaining CPU-side noise totals **7.7%**, scattered
across surface rules, the aquifer's cell table and the climate sampler, each too entangled with
CPU-side logic to move on its own. The largest single item is `PalettedContainer` at **30%**, and
82% of that is `ProtoChunk.getBlockState` -- surface rules and features reading terrain back.
That is data access, not arithmetic, and no kernel can take it.

What the profile did show was work the CPU was doing that the device had **already done**. Every
one of these came from `doFill`:

| | share | what it is |
|---|---|---|
| `updateForZ` and friends | 3.2% + 1.1% | the per-block interpolator lerps |
| `List.forEach` in `selectCellYZ` | 1.3% | dispatching those lerps |
| the cell caches | | final density recomputed for all 64 blocks of every cell |

Once the fill covers a chunk, nothing reads any of it: the block state rule that would have
consulted an interpolated value is bypassed, and so is the aquifer behind it. `updateForZ` alone
runs once per block -- 180,224 times a chunk, nine lerps each -- to produce numbers that are
discarded. All four are now cancelled at the head when the fill covers the chunk.

They are cancelled and their field writes reproduced, rather than wrapped around the loop, for a
reason worth recording: `c2me-opts-dfc` `@Overwrite`s three of them to iterate an array instead
of a list, so the `List.forEach` a `@WrapOperation` would target does not exist at runtime. The
reproduced assignments are the price -- they set `inCellX/Y/Z`, which is how `blockX/Y/Z` answer,
and the fill result is looked up by exactly those coordinates.

Measured: wall unchanged (37.9 s against 37.7/39.8), worker CPU **18.1 down to 17.1 cores**.
Another saving that lands as headroom rather than speed, for the same reason as the rest.

**Verification could not cover this one**, because the skip is disabled whenever `verifyFill` is
on -- the CPU reference needs the interpolators the skip removes. So the risk is a block the fill
result does not cover being interpolated from slices nobody filled: silently wrong terrain, not a
crash. `GpuFill.reportUncoveredBlock` now checks it on every block and says so loudly. Across
4,797 chunks it fired zero times, which is the argument the fill's y range is built from the same
`cellNoiseMinY` and `cellCountY` the loop iterates. The check stays in.

## Correctness

Verified with `-Dc2me.gpu.verifyFill=true`, which runs the CPU path over the same blocks and
compares every one: **329,347,114 blocks, 0 states differ, 0 fluid ticks differ**, in bit-exact
parity mode, with every chunk of the region taking the GPU path.

Getting there found three real defects, none of which a wall-clock measurement would have shown:

1. **The ore random was seeded with the packed block position** instead of `Mth.getSeed`'s
   coordinate hash. Every block in a column drew the same first random number.
2. **A cache race made fourteen copies of one program.** `InterpolatorGrids` optimised each
   graph under a get-then-put, and the program cache downstream keys on the identity of the
   result -- so a cold start with fourteen workers built fourteen identical kernels, each with
   its own device context, while every chunk fell back to the CPU. Now `computeIfAbsent`.
3. **The bury falloff is not vanilla's.** `c2me-opts-worldgen-vanilla`'s optimised beardifier
   overwrites `getBuryContribution` with `sqrt(dx^2 + dy^2 + dz^2)`, where vanilla halves the
   vertical component. A buried structure's influence therefore reaches half as far up and down
   as vanilla's. The kernel has to agree with the CPU path, not with the game's own source;
   copying vanilla put stone where this pack puts air.

## What still stays on the CPU

- Chunks bordering pre-1.18 terrain, where blending needs neighbouring heightmaps.
- Chunks carrying a mod's own terrain adaptation. YUNG's API adds a second pair of piece
  iterators with adaptation shapes this does not implement; a chunk holding any is left alone.
- Chunks with more structure pieces than the buffer holds (128 pieces, 256 junctions).
- Anything whose graph has no OpenCL emitter, and any dimension whose rule list a mod changed.

On this pack's test region that is zero chunks: all 5,374 took the GPU path.

## Two traps, both of which cost a measurement

**Reading the beardifier means walking iterators the game is about to walk itself**, so the read
has to put them back. `back()` on fastutil's list iterator rewinds correctly **and returns a
count one short**; treating that as a failure sent every structure chunk to the CPU. Judge the
iterator's position, not the return value.

**The timing harness must own the server and the world.** Two separate runs were void: one where
a server left over from the previous step answered RCON, so the "CPU baseline" was really being
generated by a still-running verification server; and one where the world name in
`server.properties` had been reset to `world` while the harness deleted `w_gu`, so Chunky
"generated" 4,225 chunks in one second against a world that already had them. The harness now
kills every test server first, sets the world name itself, and prints the pid it booted and the
region files written -- a pass that generated nothing is now obvious instead of fast.
