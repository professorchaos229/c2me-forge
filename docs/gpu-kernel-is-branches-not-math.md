# The kernel was not too much math. It was the same math 512 times.

A GPU should be very good at Perlin noise. The inner loop is branchless -- permutation-table
lookups, gradient dot products, lerps -- and a 32-lane RDNA wavefront runs identical work on
different coordinates with no divergence. That reasoning is sound, and it is why the GPU keeps
looking like it ought to win.

For a long time it did not describe the kernel this module generated for a modded pack. It now
does, and the answer that emerged is a different one entirely.

## Where this started

Dumped from Amarena's overworld density graph with
`-Dc2me.gpu.dumpKernelSource=kernels -Dc2me.gpu.skipKernelBuild=true`, which writes the OpenCL out
without paying the compile:

| | original | after spline tables | after outlining |
|---|---|---|---|
| size | 61.84 MB | 32.77 MB | **0.64 MB** |
| lines | 885,195 | 445,650 | **7,141** |
| declarations | 349,023 | 349,023 | **4,290** |
| `if (` | 74,517 | 32,752 | **368** |
| `else if (` | 52,658 | 25,087 | **192** |
| functions | 1 | 1 | **207** |
| driver compile | >50 min, killed | >30 min, killed | **10.1 s** |

Two changes, in that order, and only the second one mattered much.

## The first attempt: splines as data

Every `SplineNormalNode` was emitted as an unrolled chain over its segments, with the control
points as literals. Terrain splines nest -- a spline's control values are usually other splines,
here to depth 9 -- so unrolling multiplied, and 52,658 of the 74,517 branches were `else if`.

Splines whose control values are all constants now become a `__constant` table plus a short
branchless helper (`c2me_spline_tab` in `noise.cl`). Splines with sub-graph values keep the chain,
because there the branches are load-bearing: exactly one arm is evaluated, and a table would force
all of them.

That halved the kernel and **it still did not compile in thirty minutes**. Worth recording as a
negative result: kernel size was not the problem, and 14,197 splines converting to 4 distinct
tables should have been the clue that the redundancy lay somewhere else.

## The actual problem: 681 distinct expressions, emitted 349,023 times

Counting the emitted temporaries told the real story: **349,023 declarations covering 681 distinct
expression shapes**, a redundancy of about 512x.

The cause was that everything was inlined into one function. `CLGenContext` did memoise emitted
nodes, but a node first emitted inside a branch declares its variable in that branch's scope, so
it cannot be referenced from anywhere else. With the graph wrapped in nested spline chains, almost
every reuse crossed a scope boundary and the memoisation could not fire -- so the same sub-graph
was re-emitted in every arm that needed it, and nesting multiplied that.

## The fix: outline shared sub-graphs into functions

Sharing has to happen somewhere scope cannot reach, which means a function. Sub-graphs above a
size threshold are emitted as their own OpenCL function taking the sample position as parameters,
and referenced by a call. Emitted size becomes a function of the number of distinct sub-graph
*shapes* rather than of how many times the graph expands.

On Amarena's graph: **207 functions covering 829 distinct sub-graphs**, generated in under a
second, and the driver compiles it in **10.1 seconds**.

Two properties had to survive, and did:

- **Laziness.** A call inside a branch arm is still only made when that arm is taken, so
  short-circuiting min/max, range choices and non-constant splines still evaluate one side.
- **Position substitution.** The position is passed in rather than captured, so a `flat_cache`
  evaluating at a quart-aligned position calls the same function with different arguments. Under
  the old scheme that was a barrier scope forbidding reuse entirely; now it shares.

The threshold is `-Dc2me.gpu.outlineThreshold` (default 8) and `-Dc2me.gpu.outlineNoInline` forces
`noinline` if a driver ever inlines everything back.

### A bug this uncovered

Four call sites each open-coded "preamble + body + function signature" to build source, and three
of them had never been updated to emit the constant-table preamble the spline work introduced --
including `CLDensityProgram`, the production path. Those kernels referenced tables they never
declared, so they would have failed to build and dropped the graph silently back to the CPU.

Assembly now lives in one method, `CLGenContext.assemble`.

## What it cost, measured on real terrain

With the kernel compiling, the throughput question could finally be asked. `/c2me gpubench` on the
live Amarena overworld, gfx1100, FP64:

    1,024 pos     0.015 M pos/s    69,291 us/dispatch
    4,096 pos     0.050 M pos/s    81,351 us/dispatch
    16,384 pos    0.115 M pos/s   142,335 us/dispatch
    65,536 pos    0.154 M pos/s   426,346 us/dispatch
    262,144 pos   0.173 M pos/s  1,511,829 us/dispatch

against a CPU aggregate of about 0.1 M pos/s across 14 worldgen threads. So **0.12x at the ~1,200
positions worldgen actually dispatches**, and about **1.7x only at 262,144 positions** -- a batch
218 times larger than the one in use.

Compare the synthetic-graph sweep that every earlier estimate in this repository rested on:

    16,384 pos   93.2 M pos/s   175.8 us/dispatch

**540 times faster per position on a graph with no noise in it.** The old reading that "a fixed
~170 us per dispatch, so throughput is nearly linear in batch size" is an artefact of that
synthetic graph. On real terrain the per-dispatch cost is not fixed at all -- it grows almost
linearly with batch size, which is the signature of a kernel that is compute-bound rather than
launch-bound. Batch size was never the whole problem, and the conclusion drawn from that sweep in
`where-the-cpu-goes-now.md` does not survive contact with a real graph.

One qualification in the GPU's favour, stated because it does not rescue it: the CPU baseline is
vanilla's interpreted density-function tree with a fresh `SinglePointContext` per position, not
C2ME's DFC-compiled path. The real CPU is *faster* than the number the GPU is losing to. (That
baseline is also noisy -- it read 0.1 M pos/s on one run and 0.2 M on the next, so treat the
ratios as approximate and the order of magnitude as the finding.)

### Most of the loss is FP64, and that is a hardware fact

Re-run with `-Dc2me.gpu.fp32=true`, which is a diagnostic and nothing else -- it voids every
parity guarantee in the module, and a world generated with it will not line up with one generated
without:

| positions | FP64 | FP32 | ratio |
|---|---|---|---|
| 1,024 | 69,291 us | 16,237 us | 4.3x |
| 262,144 | 0.173 M pos/s | 1.1 M pos/s | 6.3x |

gfx1100 is a consumer RDNA 3 part and runs FP64 at 1/32 of its FP32 rate, so this is the expected
shape. Vanilla density functions are double and bit-exactness with CPU-generated chunks requires
staying double, which means **the single largest cost on this class of GPU is not one the code
generator can address**. Better emission cannot buy back a hardware ratio.

And FP32 does not rescue it anyway: still **0.45x at the batch size worldgen uses**, winning only
at 262,144 positions. Both precisions give the same verdict; FP32 just loses by less.

## Generating actual terrain with FP32, which is the measurement that counts

A microbenchmark ratio does not carry across to worldgen, which also does structures, surface,
carvers, features and lighting. So: Chunky, 4,225 chunks, square radius 512 at 4096,4096, seed
`amarena-c2me-test`, fresh world each run, `-Dc2me.gpu.reportEvery` raised so the stats logging
does not bias the run it is measuring.

| run | time | chunks/s |
|---|---|---|
| CPU (`useGpuAcceleration = false`) | 57 s, 58 s | 74.1, 72.8 |
| GPU FP32 | 66 s, 66 s | 64.0, 64.0 |

**GPU FP32 is 14% slower**, repeatably. The GPU path was fully engaged -- `100.0% of grids on GPU,
0 on CPU, 0 declined, 0 failed`, nine kernels, each compiled in about 20 ms.

### The per-kernel numbers, which are the real finding

With `gpuReportSlowKernels` on, the module times each kernel against the same positions on the
CPU and says so:

| GPU | one CPU thread |
|---|---|
| 0.4 M pos/s | 0.1 M pos/s |
| 0.5 M pos/s | 3.0 M pos/s |
| 0.6 M pos/s | 3.9 M pos/s |
| 0.8 M pos/s | 1.7 M pos/s |
| 1.1 M pos/s | 4.4 M pos/s |
| 1.4 M pos/s | 3.5 M pos/s |
| 1.4 M pos/s | **29.0 M pos/s** |
| 1.6 M pos/s | 9.8 M pos/s |
| 1.7 M pos/s | **29.2 M pos/s** |

The GPU wins **one of nine**, and loses the rest by up to 20x -- against a *single* CPU thread,
with 14 of them running.

This also condemns the benchmark's own CPU baseline. `gpubench` compares against vanilla's
interpreted tree with a fresh `SinglePointContext` per position and reads ~0.1 M pos/s aggregate;
the DFC-compiled path these kernels actually replace reaches **29 M pos/s on one thread**. The
benchmark's reference is roughly two orders of magnitude too slow, which is why it reported "1.7x
at large batches" for something that is nowhere near competitive. Its verdict should be read as a
lower bound on how badly the GPU loses, not as an estimate.

### And the terrain does not match

`diff_regions.py` on the two worlds, same seed: **5,064 of 9,594 chunks differ (52.8%)**. Not a
rounding shift -- over half the world is different terrain. So FP32 is not a mode a world can be
moved into or out of, and any chunk that falls back to the CPU will not line up with its
GPU-generated neighbours.

Both facts point the same way, and the second one would matter even if the first went the other
way.

## Where a dispatch actually spends its time

`-Dc2me.gpu.profilePipeline=true` enables command-queue profiling and splits a dispatch into
stages. Amarena overworld, FP32, ~2,600 positions per dispatch, Wallpaper Engine killed first so
nothing else held the device:

| host thread stage | us/dispatch | share |
|---|---|---|
| wait for a free stream | 0.2 | 0.0% |
| stage positions in | 3.9 | 0.4% |
| enqueue (non-blocking) | 17.1 | 1.6% |
| **wait for result** | **1062.6** | **97.8%** |
| copy result out | 3.0 | 0.3% |
| total | 1086.9 | |

| device stage (OpenCL event timestamps) | us/dispatch | share |
|---|---|---|
| upload positions | **0.0** | 0.0% |
| kernel | 353.3 | 99.1% |
| download results | 3.1 | 0.9% |
| total busy | 356.4 | |
| queued -> start latency | **564.2** | |

Three things fall out, and two of them retire standing theories.

**Transfers are free.** A dispatch moves about 31 KB up and 21 KB down; the upload does not
register at all and the download is 3 us. Any plan premised on PCIe cost, pinned memory or
zero-copy is solving a problem that does not exist here.

**Feeding the GPU costs almost no CPU.** Staging, enqueueing and copying out total **24 us per
dispatch -- 2.2%**. The other 97.8% is a *blocking* wait, and it really does block rather than
spin: the same 4,225 chunks cost 0.166 core-seconds each with the GPU on against 0.230 with it
off, so the GPU run burns **28% less CPU per chunk**. The offload is real.

**The device is busy for only a third of what the worker waits for.** 564 us of queued-to-start
latency is larger than the kernel itself. At ~2,600 work items a dispatch occupies a fraction of
42 CUs, so dispatches from 14 workers serialise on the device instead of overlapping. That is the
largest single line in the profile and it is not the kernel.

## CPU utilisation, and why a hybrid is the interesting idea

Sampled with `tools/cpu_sampler.py` over the same generation:

| | cores busy during gen | core-seconds/chunk | wall |
|---|---|---|---|
| CPU only | 18.5 (peak 19.4) | 0.230 | 57-58 s |
| GPU FP32 | 15.0 (peak 16.3) | 0.166 | 64-66 s |

Worldgen never saturates 24 cores either way. With the GPU on it uses three and a half fewer,
because fourteen worker threads spend 97.8% of their density time asleep on a queue.

So the current design converts a CPU saving into a latency cost and banks neither. The change
that would make the two run *together*, rather than trading against each other, is to stop the
worker blocking -- submit and continue, or hand the queue to a dedicated feeder thread. Only then
is GPU throughput additive instead of substitutive, and the profile says the ingredients are
there: 2.2% CPU to feed it, and 5-9 spare cores.

## Tick time, which is the question a live server asks

`tools/tps_sampler.py`, overworld, sampled every 5 s across the same 4,225-chunk generation:

| | mean ms/tick | worst | TPS |
|---|---|---|---|
| CPU only | 1.84 | 5.14 | 20.00 |
| GPU FP32 | **1.26** | **1.99** | 20.00 |

**The GPU run holds the tick loop 32% cheaper and less than half as spiky**, and both sustain a
full 20 TPS with enormous headroom -- 50 ms is the budget and neither exceeds 5. This is the one
measure on which the GPU path wins, and it wins for exactly the reason above: the worker threads
that would be competing with the server thread for cores are asleep instead.

It is a real result and a small one. Nothing here was near the tick budget to begin with, so the
saving buys margin that was not scarce. It would start to matter on a machine with fewer cores, or
with generation running alongside a populated server -- neither of which is what was measured.

## Branch removal: no measurable effect

`MinShortNode`/`MaxShortNode` now emit `fmin`/`fmax` unconditionally when the right operand is
cheap. That one is provably free: `rightMin` bounds the right operand, so when the guard fails
`l < rightMin <= r` and `fmin(l, r)` *is* `l` -- the branch only ever avoided work, never changed
an answer. `RangeChoiceNode` and splines with computed control values go branchless when every arm
is cheap, gated by a weight function that counts a noise sample as 60 nodes so branches guarding
noise are kept.

Source got smaller: 615,975 -> 556,762 chars, 207 -> 184 functions.

Kernel time did not move:

| | branchy | branchless |
|---|---|---|
| kernel | 381.0 us | 378.7 us |
| per position | 0.1678 us | 0.1688 us |

Within noise, and marginally worse per position. So **the kernel is not branch-bound**, and the
"conditionals become math" idea -- correct in general, and the reason `c2me_spline_tab` exists --
has already been spent where it paid. What is left is bound by ALU throughput and the dependent
memory access in the noise lookups, neither of which a `select` addresses. Kept anyway: it is
bit-exact (`checkCodegen` passes at all six thresholds), the source is 10% smaller, and it costs
nothing.

## Why the kernel itself is slow, decomposed

The tools that answered it: `tools/amdgpu_meta.py` parses the compiler's own metadata out of a
cached `.clbin` (registers, spills, machine-code size); `timeKernel` runs a dumped kernel against
synthetic-but-shape-faithful noise tables, so the same instruction stream can be timed under
different conditions. Neither needs the game.

What the compiler made of the big interpolated-density kernel (production FP32 binary):

| | big kernel | the healthy small ones |
|---|---|---|
| machine code | **551 KB** (L0 I$ is 32 KB) | 5.8 KB |
| VGPRs | 248 | 45 |
| scratch (spills) | 208 B/work-item | 0 |
| **occupancy** | **5 waves/SIMD of 16** | 16/16 |

And the timing matrix, same kernel, 262,144 positions (device saturated), varying one thing at a
time:

| experiment | result | verdict on the factor |
|---|---|---|
| zero vs random perm tables, FP64 | 1.12 -> 0.99 M pos/s | memory scatter: **12%** -- not the problem |
| zero vs random, FP32 | 8.34 -> 6.69 M pos/s | 25% -- still not the problem |
| FP64 -> FP32, random tables | 0.99 -> 6.69 M pos/s | **~7x -- the dominant factor** |
| 1 -> 8 octaves (8x the math, same code size) | 25.0 -> 3.58 M pos/s | ~linear: **compute-bound**, so the 551 KB stream / I$ is NOT the limiter |
| 2,560 -> 262,144 positions | 0.85 -> 6.69 M pos/s | dispatch size: **~8x** at the sizes worldgen uses |
| branch removal (measured earlier) | 381 -> 379 us | divergence: **~0** |

So the causal chain, in order:

1. **FP64 arithmetic at 1/32 rate (~7x).** Not just FMAs: `c2me_wrap` is vanilla's own formula
   and performs a correctly-rounded double *division* per axis per octave -- on this graph on the
   order of a thousand double divides per position, each a long software sequence of 1/32-rate
   ops. Bit-exactness with the CPU requires all of it; this cost is intrinsic and unfixable in
   the emitter.
2. **Occupancy 5/16** from 248 VGPRs plus spills. Perlin's lerp tree is a dependent chain; with
   five waves per SIMD there is little else to run while it stalls. The only real fix is smaller
   kernels with less live state -- splitting the graph into passes with intermediate buffers --
   which is a large change and at best worth a small integer factor.
3. **Dispatch size (~8x at worldgen's ~2,600 positions)** -- already known from the pipeline
   profile, confirmed here from the other side.
4. Everything else -- memory scatter, code size, divergence -- is minor and measured to be so.

Two negative results worth keeping. Forcing the outliner's functions to stay calls
(`outlineNoInline`) barely shrinks the code (597 -> 512 KB), keeps VGPRs at 248, and *triples*
scratch to 1,200 B/work-item as call frames spill -- it is strictly worse; the driver inlining
147 of the 184 functions back was the right call on its part. And the instruction-cache theory,
plausible with 17x the I$ in code, is disproved by the octave scaling: work scales time, code
size does not.

The bottom line arithmetic: FP64 bit-exact terrain on consumer RDNA3 runs the dominant math at
1/32 hardware rate and cannot hide its latency at 5 waves. The CPU runs the same math at full
rate on 12 Zen 3 cores with the DFC's compiled code. The gap measured in game -- one kernel win
out of nine -- is not an implementation defect left to find; it is the silicon's pricing of
double precision. A datacentre part (1/2 rate FP64) or a relaxed-precision mode with vanilla
parity abandoned would each change the answer; nothing in the emitter will.

## The turnaround: one program for all nine graphs

Everything above measured a design that launched one kernel per interpolator: ~1,225 positions a
dispatch, nine dispatches a chunk, and the dispatch-size penalty (~8x) paid nine times over. But
a chunk's interpolators all sample the *same corner lattice*, and their graphs are cut from the
same router -- so they were merged into one program: `c2me_generated(graph, x, y, z, ...)`
switches on a graph index, the batch kernel runs one work item per (graph, position) pair
graph-major (so wavefronts do not diverge on the switch), and one dispatch carries a chunk's
whole noise stage. The shared outlining plan emits common sub-graphs once across all nine --
nine programs' worth of source became 610,813 chars, barely more than the old big kernel alone.

Correctness first: in full parity mode with `-Dc2me.gpu.verify=true`, **82.7 million values
compared against the CPU, zero differ**. The merged layout is bit-exact.

Then the numbers (Amarena, 4,225 chunks, seed `amarena-c2me-test`; the merged runs took place
under heavy CPU contention from a Voxy pregeneration, which makes them conservative):

| | 9 programs, blocking | merged, FP64 parity | merged, FP32 |
|---|---|---|---|
| work items/dispatch | 2,600 | 46,000-48,000 | 33,000-34,000 |
| callers/dispatch | 1.1-1.5 | 3.3 | 1.9 |
| coalescer throughput | 0.6-1.3 M pos/s | 2.4-2.5 M | **8.2-8.3 M** |
| wall, 4,225 chunks | 66 s (idle machine) | -- | **53 s (contended)** |
| SlowKernelGuard verdict | loses 8 of 9 | -- | **"GPU 5.8 M vs 1.2 M on one CPU thread; keeping it"** |

The guard's verdict flipped for the first time: the GPU now beats the single-thread CPU
reference on the whole merged noise stage by ~5x, and the FP32 merged run generated real terrain
faster on a contended machine than the CPU-only path managed on an idle one. An idle-machine A/B
is still owed; the direction is not in doubt.

Two smaller changes rode along. The coalescer gained an async API
(`submitAsync`/`await`, leaders on a helper-thread pool) -- measured alone it lifted batches to
~3,700 and beat the old blocking path, and it remains available, but the merged program made the
nine-way fan-out moot. And lingering (`c2me.gpu.lingerMicros`, now defaulting to 300) stopped
being a cost once the wait moved off the worker's critical path; it is what carries the
cross-chunk merging (1.9-3.3 callers) on top of the nine-way merge.

### The config that decides what runs

Two new keys in `c2me.toml` under `vanillaWorldGenOptimizations`:

- **`gpuVanillaParity`** (default `true`): the master safety. On, terrain is bit-identical to
  the CPU's (the 82.7 M-value verification above is this mode). Off, kernels may fuse
  multiply-adds -- still double, last-ulp differences.
- **`gpuSinglePrecision`** (default `false`): honoured only with parity off; FP32 kernels, ~7x
  the arithmetic rate, measurably different terrain (52.8% of chunks on this pack). The mode
  every number in the table above that says "FP32" used.

Both default safe: an existing world is untouched until someone flips them, the log announces
the active mode loudly, and the kernel binary cache keys on the build options so modes do not
contaminate each other.

## Cheap math, redundancy, and the limit both ran into

Two further optimisation rounds, both measured on the merged program.

**Approximate math** (the "use cheaper divisions and rounding" idea), standalone `timeKernel` on
the dumped merged kernel, FP32, random tables, 262k positions:

| build | M items/s | vs baseline |
|---|---|---|
| baseline (`-cl-fp32-correctly-rounded-divide-sqrt`) | 64.0 | -- |
| drop correctly-rounded divide | 67.0 | +5% |
| + `-cl-fast-relaxed-math` | **75.7** | **+18%** |
| hand-written wrap as multiply by 2^-25 | 61-63 | ~0 |

The wrap result is worth keeping: `wrap()` divides by 3.3554432E7, which is exactly 2^25, and
the compiler already strength-reduces power-of-two division -- the hand optimisation was already
done for us, and the same goes for the blended-noise `/scale` loops. The divides that remain
(spline spans, rarity, the gap path) are what the two build options relax. FP32 mode now builds
with both relaxations by default: correct rounding of division only served parity, which that
mode has already given up. Parity mode can take none of this, by definition.

**Cross-root redundancy.** Static analysis of the merged source: the nine roots reach 207
outlined functions, 88 of them from more than one root, and the switch-dispatch design evaluated
**13,222 statements of function work per position where 4,737 would do -- 2.79x**. Roots 3-5 are
near-identical ~2,850-statement subtrees. So emission was rebuilt *fused*: all nine roots in one
function body sharing one memoisation scope, so a sub-graph another root already computed is
reused, one work item per position writing all nine results. Verified bit-exact in parity mode:
82.66 M values against the CPU, 0 differ. Registers unchanged (248 VGPRs, 192 B scratch).

**And it changed nothing**: 53 s wall both ways, 4,275 vs 4,065 us per dispatch. The explanation
is the finding. At ~3,700 positions a dispatch, the fused kernel launches ~116 waves onto a
device with 420 resident-wave slots -- the GPU is *latency-bound*, and the dispatch-switch
version's 2.8x redundant work was being executed by SIMDs that had nothing else to do. **The
redundancy was free.** Fusion stays (same measured cost, 2.8x less arithmetic and energy, and it
wins whenever batches grow), but it could not pay at today's batch sizes.

**Where that leaves kernel optimisation**: the wall clock is no longer GPU-bound at all. Two
kernels differing 2.8x in arithmetic produced identical generation times, which means the noise
stage's GPU wait is not what limits chunks/s any more -- the CPU-side stages (structures,
features, carvers) are. Further kernel work has no wall-clock payoff until either batches grow
by an order of magnitude (arrival-rate-limited: same-kernel requests arrive ~14 ms apart, so no
linger setting reaches 50k+ positions) or the CPU stages get faster and worldgen starts asking
for noise faster than the device answers.

## Status

The code-generation defect is fixed and the compile is no longer a blocker: 0.64 MB, 10 seconds,
cached per graph and driver thereafter. GPU acceleration remains **off by default**, now for a
measured reason rather than an unreachable one.

For it to become worth enabling, two things would have to be true at once: dispatches of order
100,000 positions instead of 1,200, which is a scheduler change rather than a parameter; and a
device whose FP64 rate is not 1/32 -- a workstation or datacentre part. On this machine, with this
requirement, the answer is no, and the arithmetic above says so rather than a guess.

One thing the production numbers change about the earlier story. The 0.64 MB kernel is the *whole*
`finalDensity` graph, which only the benchmark compiles. Production compiles one small kernel per
interpolator -- 2,494 chars, one function, eleven sub-graphs, about 20 ms -- so kernel size was
never what stopped the production path. Outlining fixed the benchmark path and would matter for
any future whole-graph or region-batched compilation; what it fixed *in production* was the
missing constant-table preamble, which would have failed the build outright.

What is worth keeping from all of it is the code generator, which is now 96x smaller on output and
has a test that runs in seconds.

Verification runs without the game now: `./gradlew :c2me-opts-accel-gpu:checkCodegen` generates the
test graph at six outlining thresholds -- including one that outlines every node with a child --
and checks every one against the Java evaluation, bit for bit. `compileKernel -Pkernel=<file>`
times the driver on a dumped kernel. Both take seconds, where the previous way to ask either
question was to generate a world.
