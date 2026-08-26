# What the port does on the real pack

Measured on an isolated copy of the Amarena server: 283 mods, Forge 1.20.1-47.4.16, Java 21,
Tectonic 3.0.17, Terralith, Starlight, and this build of C2ME. 929 chunks generated from a
fresh world.

## It runs

`Done (46.292s)`, zero C2ME errors. The only errors in the log are a database-backed mod failing
to write (125x) and one config-conversion warning, neither ours.

All four Tectonic density-function bindings bound at runtime -- ConfigClamp, ConfigNoise, Invert,
ConfigConstant -- confirming the static check in `tectonic-bindings-verified.md`. Exactly one
density function in the whole pack fell back to the interpreter, and it is not Tectonic's:

    warn_once: Generating DelegateNode for type: org.moddingx.libx.impl.sandbox.density.DensityClamp

That is the graceful path working as designed: LibX's function has no OpenCL/bytecode emitter, so
that node delegates and everything around it still compiles.

## Where the time goes -- and it is not where vanilla says

| step | time | share | vanilla dev run |
|---|---|---|---|
| `structure_starts` | 197.0 s | **48.6%** | 0.5% |
| `noise` | 138.6 s | 34.2% | 32.6% |
| `features` | 38.0 s | 9.4% | 8.3% |
| `surface` | 14.6 s | 3.6% | 12.9% |
| `carvers` | 7.5 s | 1.8% | 2.2% |
| `light` | 5.6 s | 1.4% | 17.1% |
| `biomes` | 3.2 s | 0.8% | 3.2% |
| `initialize_light` | 0.28 s | 0.1% | 23.1% |

Two things change completely.

**Starlight erases lighting.** 40.2% of generation in the vanilla run, **1.5%** here. There is no
case for GPU-accelerated lighting on this pack, and no case for deriving one from Starlight's
LGPL source -- the problem it would solve is already solved.

**Structure starts dominate, at 48.6%.** Roughly thirty structure mods, 52 ms per chunk across a
wider radius than the other steps. This is jigsaw assembly and arbitrary mod code: irregular,
allocation-heavy, and the least GPU-suitable work in the pipeline. It is now the single largest
cost in Amarena's world generation and nothing in C2ME targets it directly.

**Noise holds its share** at 34.2%, close to vanilla's 32.6%. So the GPU batching case is
unchanged in relative terms and now sits second rather than third: making density evaluation free
would be 1/(1 - 0.342) = 1.52x, and a realistic 3.8x on that slice gives about 1.34x.

## What to measure next

The 48.6% is the surprise and deserves its own look before any more GPU work -- if a handful of
structure mods account for most of it, that is a configuration answer rather than an engineering
one.
