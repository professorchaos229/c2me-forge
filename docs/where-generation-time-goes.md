# Where chunk generation actually spends its time

Measured with `-Dc2me.debug.stepTiming=true`, which sums wall time per generation step across
worker threads and dumps the table at shutdown. 2329 chunks, vanilla worldgen, 12 workers, GPU
off. Times exceed wall-clock by roughly the worker count; only the shares matter.

| step | time | share |
|---|---|---|
| `noise` | 275.6 s | **32.6%** |
| `initialize_light` | 195.3 s | 23.1% |
| `light` | 144.4 s | 17.1% |
| `surface` | 109.3 s | 12.9% |
| `features` | 70.5 s | 8.3% |
| `biomes` | 27.0 s | 3.2% |
| `carvers` | 18.3 s | 2.2% |
| `structure_starts` | 4.1 s | 0.5% |
| `structure_references` | 0.8 s | 0.1% |
| `spawn` | 0.7 s | 0.1% |

## Why this was measured

Every projection about GPU offload is bounded by the share of time density-function evaluation
occupies, and that share was being guessed at. It is `noise`: **32.6%**.

So the ceiling on making density evaluation free is 1/(1 - 0.326) = **1.48x**, or about 347
chunks/s from the current 234. A GPU fed 8x8 chunk batches reaches ~184 M pos/s against the 12
CPU threads' ~48 M aggregate -- about 3.8x on that slice, not infinity -- which gives
32.6% -> 8.6% and **1.32x overall, about 310 chunks/s**.

That is the only route to the 300 chunks/s goal post found so far, and it needs the GPU to
attach where many chunks' noise can be evaluated in one dispatch, not per chunk. See
`gpu-why-it-loses.md` for why per-chunk dispatches cannot get there.

**Corrected since.** The `48 M pos/s aggregate` above assumes 12 worldgen threads; the development
machine runs 24, which doubles the CPU side and takes the GPU's edge on that slice from 3.8x to
about 1.9x. The overall figure falls with it. `where-the-cpu-goes-now.md` has the current
arithmetic, measured after the height cache changed the shares this table describes.

## The surprise: lighting is bigger than noise

`initialize_light` plus `light` is **40.2%**, more than density evaluation. This run had no
Starlight -- the log shows C2ME's threading-lighting module probing for
`ca.spottedleaf.starlight.common.thread.SchedulingUtil` and not finding it.

Amarena ships Starlight, so its profile differs from this table. It has since been measured on
the real pack (`structure-starts-cost.md`): lighting falls from 40.2% to **2.3%** — Starlight does
not so much reduce that cost as remove it from this path — and what fills the gap is not `noise`
alone. `noise` lands at 39.7% and `structure_starts` at **40.3%**, a step that is 0.5% here.

So the prediction in this paragraph was half right. Noise does become proportionally larger, but
it does not become the largest remaining cost, and the GPU case is not strengthened as much as
this implied: there is now a second cost of equal size next to it that density offload does not
address.

## Caveat on `noise`

The `noise` step is not purely density evaluation -- it also places blocks, runs aquifers and
ore veins. So 32.6% is an upper bound on what density offload can address, not a measurement of
density evaluation alone.
