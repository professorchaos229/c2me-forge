# What `structure_starts` is actually doing

`structure_starts` is the largest single step in Amarena's generation profile, and "the pack has
238 structure sets against vanilla's ~40" is a cause, not an explanation. This splits it.

## Method

Full 283-mod pack, fresh world, seed `amarena-c2me-test`, 12 workers, Starlight active, GPU off.
1024 chunks force-loaded at 4096,4096 (region `r.8.8`) plus the spawn area, generated to
completion, timing dumped at shutdown with `-Dc2me.debug.stepTiming=true`.

Times are summed across workers, so they exceed wall-clock by roughly the worker count; only
shares matter. Two independent runs are quoted below and they agree to within a percentage point,
with identical chunk and call counts — the sample is deterministic for a fixed seed and region.

## Step level

| step | time | share |
|---|---|---|
| `structure_starts` | 233.3 s | **40.3%** |
| `noise` | 229.9 s | **39.7%** |
| `features` | 66.2 s | 11.4% |
| `surface` | 20.1 s | 3.5% |
| `light` | 12.7 s | 2.2% |
| `carvers` | 10.9 s | 1.9% |
| `biomes` | 5.1 s | 0.9% |
| `spawn`, `structure_references`, `initialize_light` | < 0.5 s each | 0.1% each |

Lighting is 2.3% combined. On the same measurement without Starlight it was 40.2%
(`where-generation-time-goes.md`); Starlight does not reduce that cost so much as remove it from
this path entirely.

## Phase level, inside `structure_starts`

| phase | time | share of step | calls | each |
|---|---|---|---|---|
| `generate: rejected` | 130.65 s | **56.0%** | 21,624 | 6.0 ms |
| `generate: placed` | 72.08 s | 30.9% | 10,862 | 6.6 ms |
| `placement check` | 29.25 s | 12.5% | 878,407 | 33.3 µs |
| `start pre-check` | 0.17 s | **0.07%** | 2,737,612 | 61 ns |

## The reorder idea is dead

Vanilla's `createStructures` asks, for every structure in every structure set, whether the chunk
already has a start for it — and only then tests whether the chunk is a placement candidate at
all. With 238 sets that looked like the obvious waste: 2.74 million lookups per 5,389 chunks,
all of them on chunks that mostly are not candidates for anything.

They cost **168 milliseconds**. Sixty-one nanoseconds each — it is a map lookup on a chunk that
has almost no starts yet, and it is nowhere near the top of a profile. Hoisting `isStructureChunk`
above that loop would change generation order, would need a parity argument, and would recover
0.07% of the step.

Worth stating plainly because the shape of the code invites the opposite conclusion, and a
plausible-looking optimisation with a good story is exactly the kind that gets built before it
gets measured.

## Two thirds of structure assembly is thrown away

The cost is `tryGenerateStructure`, and specifically the attempts that fail:

- 32,486 attempts across 5,389 chunks — about six per chunk
- **21,624 of them (67%) are rejected**, and a rejection costs 6.0 ms, near enough what a success
  costs (6.6 ms)
- that is **130.65 s, 56% of the step and 22.5% of all generation time**, spent producing
  structures that are then discarded

A rejection being as expensive as a success is the interesting part. It means the work is not
being abandoned early on a cheap test — it goes most of the way and then fails. Vanilla's
`Structure.generate` calls `findValidGenerationPoint` first, which locates the structure and only
then checks whether the biome there is one it accepts, so a structure in the wrong place still
pays to find out where it would have gone.

## Placement checking is not free either

29.25 s over 878,407 calls, 33.3 µs each — 12.5% of the step, ~5% of all generation. For a
`RandomSpreadStructurePlacement` this should be a couple of hash operations. 33 µs is the
signature of placements with an `exclusion_zone`, which scan neighbouring chunks' placements of
other structure sets. With 238 sets, that scan is proportionally more expensive here than in
vanilla.

### It is not the exclusion zones

Worth writing down because it looked obvious and was wrong, and the mistake was skipping the
arithmetic before writing the code.

The pack has 16 sets with an exclusion zone, radii to 16, so a scan can test 1089 chunks; six of
them point at `minecraft:villages`, so they walk overlapping squares asking the same question. An
optimisation suggested itself: a random-spread placement puts one candidate chunk per
`spacing`-sized grid cell, always inside that cell, so the placement chunks in a square can be
*enumerated* — 4 candidates rather than 1089 tests — with an identical answer. It was built,
proved equivalent by a JUnit test over 4000 randomised configurations, and measured at nothing.

The arithmetic that should have come first: `isStructureChunk` tests `isPlacementChunk` **before**
consulting the exclusion zone, and for random spread that passes for exactly one chunk per `S²`
cell. With `S ≈ 32` the zone is reached about one call in a thousand. Over 5389 chunks and 16 sets
that is on the order of 84 scans, a few milliseconds against 29 s. The optimisation was real,
correct, and aimed at 0.01% of the cost.

It has been reverted. The equivalence argument is sound and may be worth reviving for a pack built
differently — small spacings, or many more exclusion zones — but on this one it cannot pay.

### It is one mod writing a million log lines

Breaking the timer down by placement class answered it immediately:

| placement class | time | calls | per call |
|---|---|---|---|
| `createstructuresarise…DynamicRandomSpreadStructurePlacement` | **32.99 s** | 118,558 | **278.3 µs** |
| vanilla `RandomSpreadStructurePlacement` | 0.28 s | 732,904 | **383 ns** |
| `BetterJungleTemplePlacement` | 57 ms | 5,389 | 10.6 µs |
| `BetterDesertTemplePlacement` | 38 ms | 5,389 | 7.0 µs |
| `ConcentricRingsStructurePlacement` | 20 ms | 10,778 | 1.8 µs |
| `BetterStrongholdsPlacement` | 9 ms | 5,389 | 1.6 µs |

One class, 726× vanilla's cost for the same job, 99.1% of the total.

`DynamicRandomSpreadStructurePlacement` extends vanilla's and overrides `spacing()`,
`separation()` and `getPotentialStructureChunk()` so the values can be reconfigured. Each override
re-reads its `ForgeConfigSpec` values on **every call**, and each read passes through:

```java
LOGGER.debug("CSA config read: {} = {}", path, value);
```

Forge captures DEBUG to `logs/debug.log` by default. So every placement check writes about eight
formatted lines to disk, through log4j's synchronised file appender, from twelve worldgen threads
at once:

- `debug.log` after one 1024-chunk run: **160 MB**
- lines in it that are CSA config reads: **948,616 of 1,000,584 — 94.8%**
- 118,558 placement checks × 8 ≈ 948,464, which is the same number

**Confirmed by removing it.** Same jar, same seed, same region, one added log4j logger override:

| | before | after |
|---|---|---|
| CSA placement check | 32.99 s @ 278.3 µs | **0.34 s @ 2.8 µs** |
| `structure_starts` | 248.06 s | 220.00 s |
| total generation | 617.93 s | **584.25 s** |

A 98× drop on that phase and **5.4% off all chunk generation**, from one line of logging
configuration. See `mod-conflicts.md` for the mitigation.

Two honest notes on attribution. This is a mod-side problem, not a C2ME one — but C2ME does
amplify it, because vanilla's single-threaded generation never has twelve threads contending on
one appender. And the remaining 2.8 µs is still 9× vanilla's 312 ns: that is the per-call config
reading itself, which the logging was hiding. It costs about 0.3 s, so it is real but not worth
pursuing.

## Is it density evaluation in disguise? Yes -- corrected

The first attempt to answer this wrapped `getFirstOccupiedHeight` at its call sites in
`Structure`'s shared helpers and measured 1.11 s over 108 calls, concluding the helpers were not
where the time went. That was true and useless: the pack's structures are jigsaw structures that
reach the generator through their own code, so a wrap on one caller could not see the others, and
the conclusion drawn from it -- "the GPU arithmetic is unchanged" -- was reached on a sample of
0.3% of the calls.

Sampling profiles settled it properly. Under `createStructures`, **77.1% of the CPU is Perlin
noise**, which is 28.8% of all worker CPU -- *more* density evaluation than the `noise` step does
(21.5%). It arrives via `getBaseHeight` -> `iterateNoiseColumn`, and 82% of it is inside
`Aquifer.computeFluid`.

So the answer is yes, and the earlier "no" was an artifact of measuring one call path. What does
*not* follow is that the GPU can address it: these are single-column queries of a few hundred
positions each, scattered across the world, which is worse for dispatch economics than the
interpolator grids that already lose (`gpu-why-it-loses.md`). The right fix for this half was
reuse on the CPU, below; the GPU's reachable slice remains the density work inside
`fillFromNoise`, about 31.7% of worker CPU.

## What was done: caching terrain-height queries

Sampling profiles (`tools/profile_worldgen.py`, JFR) put **26.6% of all worker CPU** inside
`iterateNoiseColumn` reached from structure placement -- more density evaluation than the `noise`
step itself does. 82% of it sits in `Aquifer.computeFluid`, because the height predicate asks "is
this opaque" and water is not opaque, so the aquifer genuinely has to run. The work cannot be
skipped. It can only be reused.

A counter modelling a 64-entry per-thread cache, added **before** writing any optimisation, said
15,737 height queries with **61.3% repeating** one the same thread had just answered. That is what
justified building it; the previous attempt in this area was built on an unchecked premise and
recovered nothing.

`c2me-opts-worldgen-vanilla`'s `height_cache` memoises the `getBaseHeight` path of
`iterateNoiseColumn`, scoped so it cannot change generation: per generator instance (dimensions
cannot share entries, a reload starts fresh), keyed by predicate identity (`WORLD_SURFACE_WG` and
`OCEAN_FLOOR_WG` stay separate; vanilla passes a per-enum-constant field, so identity is stable),
and per thread (nothing shared, nothing to synchronise). The `getBaseColumn` path, which fills a
`MutableObject` instead of returning its result, is left alone.

### Measured, same jar, only the config flag differing

| | cache off | cache on | change |
|---|---|---|---|
| total worker CPU | 613.88 s | **480.44 s** | **−21.7%** |
| `structure_starts` | 243.61 s | **99.52 s** | **−59.1%** |
| `generate: rejected` | 157.17 s @ 7.3 ms | 77.26 s @ 3.6 ms | −50.8% |
| `generate: placed` | 72.13 s @ 6.6 ms | 19.77 s @ 1.8 ms | −72.6% |
| `noise` (not targeted) | 240.53 s | 248.25 s | +3.2% |

Two things separate this from run-to-run noise, which is around ±10% on totals here: the targeted
step more than halved while the untouched step stayed flat, and the direction of every phase is
what the change predicts.

### Why this is believed to be parity-exact

`iterateNoiseColumn` is a pure function of position, predicate, build limits and the world's
`RandomState`; it reads and writes no mutable state. Memoising a pure function returns what
recomputing it would have returned, so the only failure mode is a wrong key -- which the scoping
above addresses.

The runs corroborate it. Every count is identical across the pair:

| | off | on |
|---|---|---|
| `generate: rejected` calls | 21,624 | 21,624 |
| `generate: placed` calls | 10,862 | 10,862 |
| `start pre-check` calls | 2,737,612 | 2,737,612 |
| placement checks | 732,904 | 732,904 |
| chunks generated | 5,389 | 5,389 |

A wrong cached height would move a structure's generation point, which changes whether it is
rejected -- and that split is identical to the unit while the time for the same work halved. This
matters because the usual evidence is unavailable: vanilla generation is not reproducible run to
run (MC-55596, `generation-determinism.md`), so a block-for-block terrain diff cannot distinguish
a real change from the noise.

### End-to-end verification

The A/B measured throughput; this checks the change is safe to keep. Full 283-mod pack, fresh
world, 1024 chunks at 4096,4096.

| | generate | reload |
|---|---|---|
| boot | 43.7 s | **21.7 s** |
| chunks | 1024/1024 | read from disk |
| bedrock at y=-64 / air at y=300 | pass | pass |
| region bytes | 44.5 MB written | unchanged in kind |
| POI mismatches | 50 | **0** |

The halved boot and the passing block test on the second run mean the chunks came back from disk
rather than being regenerated, which is also the check that the cache does not leak across
sessions -- it lives on the generator instance, so a reload starts empty by construction.

The fifty `POI data mismatch` errors are pre-existing and not from this change: 50 with the cache
on, 49 with it off, on the same seed and region. See `mod-conflicts.md`.

## What is left

1. **Nothing about the pre-check loop.** 0.07%.
2. **The remaining `generate: rejected` cost, 77 s.** Still the largest single item, now that the
   height queries behind it are cached. Two thirds of structure assembly attempts are still
   discarded; whether what remains is irreducible jigsaw work has not been profiled since the
   cache landed.
3. **The placement checks are no longer interesting** -- 0.3 s once the Structures Arise logging
   is silenced (`mod-conflicts.md`).

## Reproducing

```bash
java -Xmx12G -Dc2me.debug.stepTiming=true @libraries/.../win_args.txt --nogui
```

Then force-load and let it finish; the table prints at shutdown. The debug mixins are not applied
at all unless that property is set — they wrap `getStartForStructure` with `method = "*"`, and on
a pack with structure mods that is an extra injection into methods other mods also patch.
