# Density-function coverage for Amarena Rebooted

Whether GPU acceleration does anything for a given pack comes down to one question: can the
density-function compiler compile that pack's noise router? A single unbound density function
drops the whole graph to the interpreted path, and nothing about that is visible from the
outside — it looks exactly like acceleration that is installed and not helping.

So this is the inventory for the target pack, taken from the actual jars rather than assumed.

## Custom density-function types in use

| Source | Type | Occurrences | Status |
|---|---|---:|---|
| Tectonic 3.0.17 | `tectonic:config_constant` | 23 | **bound** — `ConfigConstantBindings`, added here |
| Tectonic 3.0.17 | `tectonic:config_noise` | 7 | **bound** — upstream binding repaired here |
| Tectonic 3.0.17 | `tectonic:invert` | 1 | bound upstream, verified against 3.0.17 |
| Tectonic 3.0.17 | `tectonic:config_clamp` | 1 | bound upstream, verified against 3.0.17 |
| Lithostitched 1.4.11 | `MergedDensityFunction` | 0 (see below) | **bound** — `MergedDensityFunctionBindings`, added here |
| Terralith 2.5.4 | — | 104 files, all vanilla types | nothing to bind |
| Terralith ReStoned | — | none | — |

`tectonic:config` (6 occurrences) is a worldgen-modifier *predicate*, not a density function.

## The two that were actually broken

**`config_constant`** had no upstream binding at all, and it is the most-used custom type in the
pack. Every graph reaching one would have fallen back.

**`config_noise`** looked bound but was not. Upstream's binding requires a `smootherScaling()`
accessor that Tectonic gained *after* the 1.20.1 line; on 3.0.17 `findVirtual` throws during
class initialisation and the binding disables itself entirely. Its absence now selects the
non-smoother branch, which is what 3.0.17 computes — confirmed from bytecode:

    noise.getValue(x*scale + shiftX, 0, z*scale + shiftZ) * multiplier + offset

`invert` looked wrong at first glance — 3.0.17's record carries extra `min`/`max` fields that
upstream's binding ignores — but those are cached bounds and its `transform` is `1/x`, matching
upstream's `DivNode`.

## Beardifier

Upstream warns that datapacks referencing `minecraft:beardifier` may show slight terrain errors
on GPU, which matters for a pack with ~30 structure mods. **Tectonic's data references it
nowhere**: its `final_density` is built from add/mul/min/squeeze/interpolated/blend_density and
its own sub-functions. So no `BeardifierNode` reaches the overworld graph here, and beardifier
is not a blocker for this pack. It is still unimplemented, so a pack that does use it will fall
back.

## Lithostitched

Active in the pack — Tectonic drives its worldgen through it — but only one of its six modifiers
touches density functions, and it is config-gated:

| Modifier | Type | Active |
|---|---|---|
| `remove_islands` | `lithostitched:wrap_density_function` | only when `disable_islands` |
| `remove_frozen_ocean_ice` | `replace_climate` | gated; biome climate, not a DF |
| `river_lanterns` / `river_lichen` | `add_features` | feature placement, not a DF |
| `set_height_limits` | `tectonic:set_height_limits` | always; dimension height |

The current config has `islands.enabled = true`, so `remove_islands` does not apply and no
lithostitched density function reaches the router. Flipping that would previously have dropped
the entire overworld graph to CPU; it is now covered either way.

Note that all eleven of upstream's lithostitched bindings target the 1.21-era package layout
(`...impl.worldgen.densityfunction.*`) and self-disable on the Forge 1.20.1 build, which has a
different layout and only four density functions. Three of those four are markers that
lithostitched resolves away while applying modifiers; only `MergedDensityFunction` can reach a
finished router.

## Verifying this at runtime

`CLKernelGen.unsupportedTypes(graph)` names every node type with no OpenCL emitter. A
`DelegateNode` in that set means some mod's density function has no DFC binding — the frontend
wraps unknown types in a delegate that calls back into the original, which the CPU backend can
run and the GPU cannot. That log line is the pointer to which integration is missing.

**This inventory is static analysis, not a runtime check.** It is drawn from the jars and their
JSON. Confirming it needs the game running with the pack's datapacks loaded.

---

# Dispatch cost and the batching requirement

Measured on the RX 7900 XT (gfx1100) via `./gradlew :c2me-opts-accel-gpu:checkNoiseParity`:

| positions per dispatch | throughput | time per dispatch |
|---:|---:|---:|
| 1,024 | 4.9 M pos/s | 209 µs |
| 4,096 | 18.4 M pos/s | 222 µs |
| 16,384 | 63.4 M pos/s | 258 µs |
| 65,536 | 105.1 M pos/s | 624 µs |
| 262,144 | 170.9 M pos/s | 1534 µs |
| 1,048,576 | 173.1 M pos/s | 6060 µs |

Fixed cost is ~210 µs per dispatch and throughput saturates near 173 M positions/s.

Up to roughly 16k positions the dispatch time barely changes, which means that region of the
table is almost entirely overhead — the card is idle for most of it. Persistent staging buffers
and non-blocking transfers were tried and moved the floor only from ~290 µs to ~210 µs, so this
is driver and queue latency rather than anything the host code can allocate its way out of.

**One chunk's noise grid is a few thousand cell corners.** That lands at the far left of the
table, where a dispatch buys 5–20 M pos/s out of an available 173. So worldgen must batch
across chunks: 16–64 chunks per dispatch reaches 63–105 M pos/s. This is not a tuning knob to
revisit later — per-chunk dispatch would leave most of the hardware unused, and is very likely
why upstream hangs its GPU path off a region-level chunk status rather than a per-chunk hook.
