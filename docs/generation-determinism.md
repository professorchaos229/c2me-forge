# Run-to-run terrain variation, and what it means for parity testing

## What was measured

Two runs of the same seed, same procedure, nothing else changed: boot a fresh world, force-load
a 4096-chunk area, let it generate undisturbed, shut down cleanly, compare. Comparison is by
`block_states` and `biomes` per section, so lighting and clocks are excluded
(`tools/diff_regions.py --terrain`).

| configuration | shared chunks | differing |
|---|---|---|
| C2ME chunk system, write lock = vanilla's cutoff | 10125 | 2930 |
| C2ME chunk system, write lock = dependency range | 10125 | 4057 |
| **chunk system disabled — vanilla scheduling** | 10125 | **3120** |

## What it means

Terrain is not reproducible run-to-run in this setup, and **vanilla's own scheduler is no more
reproducible than C2ME's**. This is not something the port introduced. It was worth establishing
because the alternative reading — that the chunk-system rewrite races — would have been a
blocker, and the numbers say the opposite: the ported system is slightly *more* stable than the
vanilla control, and the smaller write lock is more stable than the larger one, which is the
wrong direction for a write race.

The likeliest cause is timing-dependent state that generation legitimately carries: fluids still
settling through scheduled ticks when a chunk is written out, and features spilling into
neighbours that have already been saved. Both are vanilla behaviours and both are visible in the
control.

## Consequence for the parity harness

The plan's verification section proposes generating the same seed CPU vs GPU and diffing
block-for-block. **That test would fail on a correct build.** A third of the chunks differ between
two runs of the *same* configuration, so a diff between two configurations tells you nothing —
the signal is far below the noise.

Parity has to be established where the computation is, not where the world ends up. What the GPU
work actually did, and what should stay the standard:

- compare density-function values directly, CPU against GPU, for the same positions — 19.9 M
  values, 0 differing;
- assert the GPU path was taken, rather than inferring it from the result.

If a whole-world diff is ever wanted, it has to be run against a snapshot from *within one run*
(generate, copy the region files, regenerate the same chunks) rather than across two boots.
