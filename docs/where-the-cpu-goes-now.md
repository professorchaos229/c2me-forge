# The profile after the height cache, and what is left

Measured on the full 283-mod pack, fresh world, seed `amarena-c2me-test`, 1024 chunks force-loaded
at 4096,4096, Starlight active, Structures Arise logging silenced, GPU off. JFR sampling via
`tools/profile_worldgen.py`. Times are summed across workers; shares are what matter.

## Steps

| step | share | note |
|---|---|---|
| `noise` | **48.8%** | was 39% before the height cache |
| `structure_starts` | **22.3%** | was 40%; the cache took most of it |
| `features` | 15.3% | |
| `surface` | 6.5% | |
| `light` | 3.0% | Starlight |
| `carvers` | 2.4% | |
| `biomes` | 1.3% | |

`noise` did not get slower. Everything around it got faster, so it is now the dominant step by a
wide margin.

## Self time

| leaf frame | share |
|---|---|
| `ImprovedNoise.sampleAndLerp` | 28.8% |
| `ImprovedNoise.noise` | 9.8% |
| `SplineSupport.findRangeForLocation` | 4.9% |
| `Aquifer.refreshDistPosIdx` | 4.6% |
| `PalettedContainer.set` | 3.5% |
| `PerlinNoise.getValue` | 3.2% |
| everything else | < 2.4% each |

Perlin sampling is **41.8%** of worker CPU, down from 53.1% before the cache.

## Why the CPU is close to done

Each of the top items is already optimised, which is the point worth recording -- the next person
looking at this profile should not spend a day rediscovering it:

- **`sampleAndLerp` and `noise` (38.6%)** are already `@Overwrite`n by `c2me-opts-math` with
  upstream's tuned versions -- flattened gradient table, type conversions removed. What is measured
  here *is* the optimised implementation.
- **`findRangeForLocation` (4.9%)** is already a binary search, not a linear scan. For the small
  arrays a spline actually holds, a branch-predictable linear scan might beat it, but the ceiling
  is a fraction of 4.9%.
- **`Aquifer.refreshDistPosIdx` (4.6%)** carries C2ME's own `aquiferExtracted$` optimisation.
- Nothing else exceeds 3.5%.

Further scalar gains need **SIMD**, and that is closed off by a deliberate earlier decision: the
Java 17 bytecode target was chosen to remove `java.lang.foreign`, which is what upstream's
`c2me-opts-natives-math` uses to reach its C SIMD library. The Vector API is not a way around it
either -- incubator on both 17 and 21, requires `--add-modules` in the user's launcher, and code
compiled against one release's incubator is not guaranteed to link against another's. That leaves
JNI, which is the plan's Phase 7 and explicitly optional.

## What the GPU is worth now, corrected

The GPU attaches to the interpolator inside `fillFromNoise`. Under that root, density-function work
is about 78% of the step:

| under `fillFromNoise` (52.6% of CPU) | share of it |
|---|---|
| Perlin | 48.9% |
| aquifer | 13.4% |
| splines | 7.2% |
| DFC nodes, shim, interpolator | ~7% |
| Beardifier | 3.0% |

So roughly **42% of worker CPU is GPU-addressable** -- up from 31.7% before the height cache, not
because the GPU got better but because the cache removed work the GPU could never have touched.

**Two corrections to the earlier arithmetic**, both of which cut the estimate:

1. `where-generation-time-goes.md` computes the CPU aggregate from **12** worldgen threads. This
   machine runs **24** (`GlobalExecutors` reports it, and `benchmarkGpu` prints it). That doubles
   the CPU side and halves the GPU's edge: ~184 M pos/s against ~96 M, so **1.9x on that slice**,
   not 3.8x.
2. Applied to 42%: 42% -> 22%, giving **~1.25x overall**, not 1.45x.

## The honest state of the GPU option

For it: 42% of CPU is addressable, the kernels are bit-exact and compile, and the dispatch-scaling
sweep on gfx1100 shows the hardware is not the limit --

    1,024 pos      5.9 M pos/s   173.6 us/dispatch
    16,384 pos    93.2 M pos/s   175.8 us/dispatch
    65,536 pos   173.8 M pos/s   377.1 us/dispatch
    262,144 pos  273.4 M pos/s   959.0 us/dispatch

A fixed ~170 us per dispatch, so throughput is nearly linear in batch size until it saturates.
Worldgen currently hands over ~1,200 positions, landing at 7.0 M pos/s. Batch size is the whole
problem and the only lever.

> **Superseded.** This sweep is on the synthetic graph, which has no noise samplers in it. The
> same sweep on Amarena's real overworld graph is **540 times slower per position**, and its
> per-dispatch cost is not fixed -- it grows with batch size, the signature of a kernel that is
> compute-bound rather than launch-bound. Batch size was therefore never "the whole problem and
> the only lever": on real terrain the GPU reaches 1.7x the CPU only at 262,144 positions, and
> most of the shortfall is FP64 running at 1/32 rate on this consumer part, which no amount of
> code generation can recover. See `gpu-kernel-is-branches-not-math.md` for the real-terrain
> numbers. The reasoning below that leans on this sweep should be read with that in mind.

Against it:

- **~1.25x for an architectural change.** The scheduler would have to group many chunks' noise
  steps into one unit, which is a different integration seam, not a parameter.
- **Lingering already failed.** Waiting for concurrent callers to accumulate was measured across
  three settings and made wall time monotonically worse -- the wait sits on a worker's critical
  path. Region batching is not the same mechanism, but it shares the hazard of holding chunks back.
- **It cannot be verified here.** A dedicated server ships no LWJGL, so real-terrain GPU numbers
  need a client. The sweep above is on a *synthetic* graph with no noise samplers, which inflates
  both sides -- CPU per-thread reads 22.1 M pos/s here against ~4 M on real terrain.

Anything built without closing that last point would be built blind, and this repository has
already spent one optimisation that way (`structure-starts-cost.md`, the exclusion-zone attempt).

## If the GPU is to be pursued, in order

1. **Make it measurable.** Either add LWJGL core plus natives to the *test server's* classpath --
   a harness change, kept out of the shipped jar, which would not have the two-cores-on-a-client
   hazard that stopped it being bundled -- or drive `/c2me gpubench` on a real world from a client.
2. **Re-measure the ratio on a real graph** at 4x4 and 8x8 equivalent batch sizes. The 1.9x above
   is read off a synthetic sweep and is the number the whole case rests on.
3. Only then decide whether the scheduler change is worth it.
