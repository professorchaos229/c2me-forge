# Phase 3: the chunk-system rewrite on 1.20.1

`c2me-rewrites-chunk-system` is the module that matters for throughput. It replaces vanilla's
chunk scheduler with C2ME's own, and it is what the "300+ chunks/s" figures are measured with —
not the GPU, which accelerates part of one stage of chunk generation and is currently a net loss
(see `amarena-density-function-coverage.md`).

## State

Translated. 58 files; the class map resolves all but the 1.21 generation pipeline. Not in
`settings.gradle` yet, so the tree stays green.

Two compatibility classes are written and committed:

- `compat/BoundedRegionArray` — 1.21's `StaticCache2D`. A bounded square of values addressed by
  absolute chunk coordinates. Eleven call sites, no 1.20.1 counterpart, forty lines.
- `compat/ChunkGenerationStep` — 1.21's `ChunkStep`, reading 1.20.1's `ChunkStatus`. The
  dependency table is not reinvented: 1.20.1 computes the same relation in
  `ChunkMap.getDependencyStatus`, and this reads it back out so the two cannot drift.

## What is left, precisely

The coupling is confined to eight files out of 58. The scheduler above them is untouched by the
version delta.

| file | uses | what it needs |
|---|---|---|
| `statuses/VanillaWorldGenerationDelegate` | `ChunkGenerationSteps`, `ChunkGenerationContext`, `step.run` | the real work; see below |
| `common/NewChunkHolderVanillaInterface` | `AbstractChunkHolder`, `OptionalChunk`, `ChunkLoader` | extend `ChunkHolder` directly; `Either<ChunkAccess, ChunkLoadingFailure>` for `OptionalChunk` |
| `statuses/ServerBlockTicking` | `ChunkGenerationSteps`, `AbstractChunkHolder` | same two substitutions |
| `common/ChunkLoadingContext` | `AbstractChunkHolder` | ditto |
| `statuses/ReadFromDiskAsync` | `ChunkType` | `ChunkStatus.ChunkType`, an inner class in 1.20.1 |
| `mixin/MixinChunkHolder` | `OptionalChunk` | `Either<...>` |
| `mixin/MixinServerChunkManager` | `OptionalChunk` | `Either<...>` |
| `mixin/async_serialization/MixinThreadedAnvilChunkStorage` | `ChunkType`, `StorageKey` | `StorageKey` is 1.20.5+; this mixin needs rewriting against `ChunkStorage` |

### The one piece that is not mechanical

1.21 runs a step as:

```java
step.run(chunkGenerationContext, boundedRegionArray, chunk)   // -> CompletableFuture<ChunkAccess>
```

1.20.1 has no such call. The equivalents are:

```java
status.generate(executor, level, generator, structureManager, lightEngine, task, neighbours)
status.load(level, structureManager, lightEngine, task, chunk)
// both -> CompletableFuture<Either<ChunkAccess, ChunkHolder.ChunkLoadingFailure>>
```

Three differences have to be bridged, and only the first is typing:

1. **The neighbour set changes shape.** 1.21 passes a `StaticCache2D` of holders and lets the
   step pull what it wants; 1.20.1 wants a flat `List<ChunkAccess>` in a specific order — the
   square of `status.getRange()` around the target, row-major from the north-west corner. Getting
   the order wrong does not fail loudly; it generates wrong terrain.
2. **The context is assembled by the caller.** There is no `WorldGenContext`; the level,
   generator, structure manager and light engine come off `ChunkMap` individually, which is why
   `IThreadedAnvilChunkStorage.getGenerationContext()` needs replacing with accessors for each.
3. **Failure is a value, not an exception.** 1.20.1 returns `Either<ChunkAccess,
   ChunkLoadingFailure>`; the chunk system expects a future that completes or fails. The
   `Either` has to be unwrapped at the seam, and `ChunkLoadingFailure.UNLOADED` must map to
   whatever the scheduler treats as "this chunk went away", not to a generic error.

### Order of work

1. `ChunkGenerationSteps` — the `GENERATION` and `LOADING` tables, keyed by `ChunkStatus`.
2. Replace `getGenerationContext()` with per-field accessors on the `ChunkMap` mixin.
3. Rewrite `VanillaWorldGenerationDelegate.run` around `generate`/`load`, building the neighbour
   list in vanilla's order.
4. `AbstractChunkHolder` -> `ChunkHolder`, `OptionalChunk` -> `Either` across the other seven.
5. `MixinThreadedAnvilChunkStorage` (async serialization) last: it needs the most rewriting and
   is an optimisation rather than a requirement.

### How to know it worked

Chunk generation is the one thing in this port where a silent mistake is expensive: wrong
neighbour order or a mis-mapped dependency status produces terrain that looks plausible and does
not match what vanilla would have made. The check is the same one the GPU path uses — generate
the same seed and region with the module on and off and compare block for block, not eyeball it.
`tests/world-diff` exists on `origin/ver/1.20.1` and is already written against 1.20.1.
