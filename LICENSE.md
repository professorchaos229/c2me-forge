All files in this repository are licensed under [the MIT License](licenses/LICENSE-MIT.txt).

This is a Minecraft Forge 1.20.1 port of [C2ME](https://github.com/RelativityMC/C2ME-fabric)
by RelativityMC / ishland, which is MIT licensed.

**Note on the OpenCL acceleration module.** Upstream's `c2me-opts-accel-opencl/` is *not* MIT — it is
proprietary, "All Rights Reserved. Do not redistribute." (Copyright (c) 2025-2026 ishland). It has
therefore been **removed from this repository** and is not ported here. Any GPU acceleration in this
repository is independent work written against the MIT-licensed `c2me-opts-dfc` density-function AST
and the vanilla Minecraft worldgen semantics, and carries no code from that module.
