# C2ME for Forge 1.20.1 — project map

Agent-facing map of this repository: what is where, how to build, verify and deploy, and the rules
for touching the test and production servers. **Reasons, measurements and lessons are not repeated
here.** They live in the knowledge vault (`S:\claude_knowledge_base`, workflow in the global
CLAUDE.md), in `docs/`, and in the auto-memory `c2me-*.md` files; the links below say where.
Last reviewed 2026-09-14.

## What this is

- A port of ishland's **C2ME 0.4.x** (Fabric, Yarn, Minecraft 1.21.1) to **Forge 1.20.1 (47.4.x),
  official mappings, Java 17**, aimed at the 283-mod **Amarena Rebooted** pack (Tectonic 3.0.17
  terrain, ~30 structure mods).
- The user's two hard requirements: GPU acceleration must work, and Amarena's non-standard
  terrain and structure mods must be supported.
- **Licence boundary.** Upstream `c2me-opts-accel-opencl` is All Rights Reserved. It was deleted
  from this repo; never read or copy it. `c2me-opts-accel-gpu` is a clean-room OpenCL backend
  written over the MIT-licensed `c2me-opts-dfc` AST.
- Branch `forge/1.20.1`. **Commit or push only when the user asks.**

## Neighbouring trees

| path | |
|---|---|
| `S:\claude_code\c2me\upstream` | upstream clone, reference only |
| `S:\claude_code\c2me\base-1.21.1` | the 1.21.1 source this port starts from: `dev/26.1.2` + `backports/1.21.11` + `backports/1.21.1` patch stacks, applied with `git am --3way` |
| `S:\claude_code\c2me\patches` | the extracted patch stacks |
| `S:\claude_code\c2me\c2meF-reference` | sj-hub9796/c2meF: a Yarn→Mojmap dictionary, not the base |
| `S:\claude_code\voxy\voxy-forge-1201` | the Voxy LOD port; it consumes this mod's `CHUNK_PREGENERATED` hook (C2ME-001) |

The base is **Yarn-named**, so grepping it for Mojmap names finds nothing
(`BoundedRegionArray` = StaticCache2D, `AbstractChunkHolder` = GenerationChunkHolder,
`ChunkGenerationStep` = ChunkStep).

## Modules

Each module is its own Forge mod, with its own `mods.toml`, mixin config and `@Mod` class. Only
modules listed in `settings.gradle` are built; the root project jarJars them into one distributable.

| module | holds |
|---|---|
| `FlowSched` | vendored scheduler library (`ExecutorManager`, `StatusAdvancingScheduler`, `TicketSet`) |
| `c2me-base` | config system (`config/c2me.toml`), shared accessors, `AquiferCellCache`, `GenerationHooks`, `ScopedValueEmulation` |
| `c2me-opts-dfc` | density-function compiler; bindings for Tectonic (`ConfigClamp`, `ConfigNoise`, `ConfigConstant`, `Invert`) and Lithostitched |
| `c2me-opts-accel-gpu` | clean-room OpenCL: `CLFillProgram`/`GpuFill` (`fill.cl`), `CLSurfaceRules`/`GpuSurface` (`surface.cl`), biomes, aquifer cells, `BulkFill`, `KernelBinaryCache`, `LwjglBootstrap` |
| `c2me-rewrites-chunk-system` | the chunk-system rewrite (`TheChunkSystem`) on FlowSched, including the features lock radius |
| `c2me-opts-worldgen-vanilla` | height, aquifer and surface caches, beardifier overwrite, block-access memo, Lithostitched wiring cache, feature rewrites |
| `c2me-opts-chunkio` | chunk IO, `fast_section_nbt` |
| `c2me-server-utils` | the `/c2me` commands: `PregenCommand`, `GeneratedChunkIndex` |
| remaining upstream modules | `notickvd`, `threading-lighting`, `opts-scheduling`, `opts-worldgen-general`, `opts-math`, `opts-src`, `opts-allocs` and the four `fixes-*` modules, ported with their upstream roles |

Modules left unported, and what each would need: `docs/modules-not-ported.md`.

## Build

```bash
./gradlew reobfJarJar
```

- Gradle provisions the **Java 17** toolchain itself (`JavaLanguageVersion.of(17)` plus the foojay
  resolver), so no `JAVA_HOME` is needed. ForgeGradle 6, MixinGradle 0.7, JarJar, Forge 47.4.20.
- Output: `build/libs/c2me-forge-mc1.20.1-0.4.0-alpha.0-forge-build<N>-all.jar`. The thin jar
  beside it is not the mod.
- **Never ship the output of `jarJar` alone.** The `doLast` of `reobfJarJar` swaps in the
  reobfuscated nested module jars and strips lwjgl-opencl's `module-info`. Without it production
  fails, either with unbound `@Shadow`s or with `Module org.lwjgl not found` before FML starts.
  See C2ME-006 and `docs/production-packaging-traps.md`.
- The `-all` jar **nests** one jar per module under `META-INF/jarjar/`. To check that a class
  shipped, extract the module jar and list that; listing the outer jar shows only module jars.
- **Build number:** `build_number.txt` (tracked) is substituted into the `buildN` of `mod_version`
  (gradle.properties keeps `build1` as a placeholder). It is advanced after any build whose task
  graph contains `jar`, `jarJar`, `reobfJarJar`, `assemble` or `build`, whether or not that build
  succeeded.
- Ship exactly one `-all` jar per mods folder and delete the previous one: two jars with the same
  modIds are a landmine.

### Tests and checkers

| command | checks |
|---|---|
| `./gradlew :c2me-server-utils:test` | `GeneratedChunkIndex` (11 tests). `c2me-notickvd` has tests too. JUnit 5 is wired for any module with `src/test/java`; reports land in `<module>/build/test-results/test/` |
| `./gradlew :c2me-opts-accel-gpu:checkNoiseParity` | OpenCL noise against vanilla `PerlinNoise`, bit for bit, without launching the game |
| `./gradlew :c2me-opts-accel-gpu:benchmarkGpu` | the admin GPU verdict (`docs/gpu-benchmark.md`); siblings `checkCodegen`, `compileKernel`, `timeKernel` |
| `py tools/check_mixin_targets.py` | class and member names inside mixin annotation strings |
| `tools/check_shadows.sh` | `@Shadow` names against Mojmap |
| `tools/verify_generation.sh` | boots the dev server, generates a region, counts the chunks on disk |

The GPU JavaExec tasks need LWJGL natives, and the configuration pins `natives-windows`. The port
tooling (Yarn→Mojmap translators and friends) is described in `tools/README.md`.

## Verify: a green build proves nothing

- A dev run is Mojang-named with exploded source sets; production is SRG-named jars. Check the
  shipped jar, then boot the real pack.
- **Boot into a world and generate terrain**; the main menu exercises none of this mod. Use
  `./gradlew runClient -PquickPlayWorld=<world>` or `runServer`. Drive the dev client yourself;
  don't ask the user to launch it just to check that it boots.
- In the log, look for one `Initializing com.ishland…` line per module, no `Mixin apply failed`,
  the OpenCL device selection line, and no silent CPU fallback.
- For measurement runs pass `-PlogLevel=info -Pc2meDebug=false`. Any `-Dc2me.*` given to Gradle is
  forwarded into the game JVM.
- **Compare timings only as alternated on/off pairs from one session.** Absolute times drift
  (33 → 37 s within an hour). Check background load first; Wallpaper Engine holds about 22% of the
  workstation's GPU compute.
- Terrain in this pack differs run to run in about a third of chunks (feature decoration). Take an
  A-vs-A baseline before reading any terrain diff: `docs/generation-determinism.md`,
  `tools/diff_regions.py`.
- A boot that seems to hang: read `crash-reports/` first. Forge writes it even when stdout is
  redirected.

## Servers and deploy targets

| target | where | notes |
|---|---|---|
| isolated test server (local, Windows) | `C:\Users\sebas\AppData\Local\Temp\claude\S--claude-code\17c2c776-b625-4e69-842a-13b0a1140f25\scratchpad\amarena-test` | Real pack; world `w_gu`, seed `amarena-c2me-test`, `-Xmx12G`. Start it from that directory with `java @user_jvm_args.txt @libraries/net/minecraftforge/forge/1.20.1-47.4.16/win_args.txt nogui`. `tools/ab_pregen.sh` and `tools/ab_fill.sh` hardcode this path. It is an old session's temp scratchpad, so if Windows cleans it the harness breaks. |
| staging pack copy | `S:\claude_Amarena` | local copy of the Amarena server pack; deploy jars into `mods/` |
| Amarena client | `F:\Programme\Modrinth App\profiles\Amarena Rebooted` | the user's real client |
| production server | `bsod@10.1.1.2:/data/MCservers/Amarena` | VM with an RTX 5060 (8 GB) passed through; touch only when the user asks |

**Standing rules from the user:**

- Deploy to the isolated test server and to `S:\claude_Amarena\mods` unless told otherwise.
- Never modify `S:\MCservers\Amarena`, the Windows production install.
- One test server at a time. Kill only your own `java … nogui` processes; the Gradle daemon is a
  `java.exe` too.
- The Bash tool is killed after 10 minutes, so run long passes in the background.
- Deploy even while the client is running.
- hyper1, the hypervisor behind the production VM, has no shell for agents: command handoff only.

## Production operations (Amarena on 10.1.1.2)

- **Process chain:** tmux session `Amarena` → `server.py` (serves the pack on :8000 and supervises
  Minecraft) → `java`, with its arguments hardcoded in the `subprocess.Popen` list of `server.py`.
  Heap, GC and `-D` flags are changed there. As of 2026-09-14 they are `-Xmx20G -XX:+UseG1GC
  -XX:MaxGCPauseMillis=200 -XX:+HeapDumpOnOutOfMemoryError -Dvoxy.netBandwidthKBps=62500
  -Dvoxy.netMaxRadiusSections=96 @libraries/net/minecraftforge/forge/1.20.1-47.4.16/unix_args.txt`.
- **Start:**
  `XDG_RUNTIME_DIR=/run/user/$(id -u) systemd-run --user --scope --collect -- tmux new-session -d -s Amarena -c /data/MCservers/Amarena '/usr/bin/python3 server.py'`,
  then confirm the JVM's cgroup is `user@1000.service/app.slice/run-*.scope`. A bare tmux start
  dies with the SSH session.
- `sudo systemctl start Amarena.service` does **nothing** once the unit shows `active (exited)`,
  because it is oneshot with RemainAfterExit; it needs `restart`. sudo prompts for a password over
  SSH, so agents use the command above.
- **Stop:** `tmux send-keys -t Amarena stop Enter`. **Before that**, check `list`,
  `voxy pregen status` and `c2me pregen status`, and run `c2me pregen stop` if a pregen is running.
  **A stop during a pregen wedges the server permanently**, and `server.py` then relaunches with no
  cap against the held world lock (C2ME-004, VOXY-007).
- **Ready** when the tmux pane shows `[*] Minecraft server is now ONLINE.`
  (`tmux capture-pane -pt Amarena -S -2000`). `latest.log` can still be the previous run's.
- **Console input** takes no leading slash. Send `tmux send-keys -t Amarena C-u`, then
  `tmux send-keys -t Amarena -l '<command>'`, then `tmux send-keys -t Amarena Enter`; without the
  `C-u`, stray escape bytes corrupt the line.
- **Logs:** `logs/latest.log`, and `server_manager.log` for the decisions `server.py` makes. Voxy's
  pregen progress appears only in the console (tmux scrollback). When the server "keeps
  restarting", trust the process rather than `logs/`, which failed attempts rotate: `pgrep -x java`,
  then `jcmd <pid> Thread.print`.
- Long pregens were run with `bluemap stop`, which is runtime only and resets on restart.
- The HomeLab dashboard agent on the host can also start and stop the server
  (`/data/agents/ksf-dashboard/agent_config.json`).
- Ports on the host: KSF-009. GPU host drivers (Vulkan/EGL): TOOL-012. OpenCL on a dedicated server
  needs LWJGL, which `LwjglBootstrap` installs before asking for a restart (C2ME-007).

## Pregeneration (`c2me-server-utils`)

- `c2me pregen <centerX> <centerZ> <radiusBlocks> [tile 1-64] [inFlight 1-4096]`, plus `stop`,
  `status`, `index` and `index clear`. Permission level 2; the radius is in blocks.
- Defaults are **tile 32** (region-aligned, for I/O locality) and **128 in flight** (heap pressure on
  long runs). The numbers are in the javadoc above both constants and in C2ME-005. Tiles run
  nearest-centre-first, so an unfinished run is a disc (C2ME-002).
- Each request holds a `TicketType.FORCED` ticket and inspects the result's `Either`. A bare
  `getChunkFuture` resolves `UNLOADED` within a tick and "generates" nothing.
- `PregenCommand.CHUNK_PREGENERATED` observers run while the chunk is full, lit and still
  ticketed; Voxy registers through reflection (C2ME-001).
- **Generated-chunk index** (`GeneratedChunkIndex`): one bit per chunk that reached FULL, stored in
  `<dimension dir>/c2me_generated_chunks.bin` (the world root for the overworld), so deleting the
  world deletes it. Later pregens skip marked chunks without touching the chunk system (625 chunks:
  11.3 s → 0.0 s). Bits are set **only** in the pregen's completion handler, never from region-file
  presence, which also matches proto-status fringe chunks. It starts empty on existing worlds
  (C2ME-003).
- Capacity: fresh terrain costs about 12.5 KB per chunk on disk; radius 33,000 blocks is about
  17 M chunks and 198 GiB.

## GPU acceleration (`c2me-opts-accel-gpu`)

- **On by default**, and FP32 unconditionally (FP64 only through `-Dc2me.gpu.fp64=true`, for
  verification). The device decides the whole noise step: corner lattices, the per-block fill
  (aquifer, ore veins, beardifier), biomes, aquifer cells and surface rules, written back by
  `BulkFill`.
- Any unbound density-function node type silently drops the pack to CPU. Tectonic's
  `ConfigConstant` binding was written for this port: `docs/tectonic-bindings-verified.md`,
  `docs/amarena-density-function-coverage.md`.
- `CLContext.DEFAULT_BUILD_OPTIONS` must keep `FP_CONTRACT OFF` and
  `-cl-fp32-correctly-rounded-divide-sqrt`, or parity with the CPU path breaks.
- C2ME's beardifier differs from vanilla's (overwritten in `MixinStructureWeightSampler`), so any
  device reimplementation copies the CPU path, not the game's source.
- Kernel binaries are cached in `config/c2me-gpu-kernels/`, keyed on build options. The first
  compile is slow, and very slow on NVIDIA.
- Streams are sized to `c2me.gpu.memoryShare` (default 0.35) of device memory so that 4–48 GB
  cards work (C2ME-008).
- Verification: `-Dc2me.gpu.verify`, `verifyFill`, `verifySurface`, `verifyBulk`, `verifyBiomes`,
  `verifyAhead`. A batched path counts as verified only with `fillBatch=8` and `verifyAhead`
  together. Profiling: `-Dc2me.gpu.profilePipeline=true`.
- Measured on Amarena: 2.1× faster than C2ME without the GPU, 47× faster than no C2ME
  (`docs/what-the-gpu-is-worth.md`). `docs/gpu-why-it-loses.md` and `docs/where-the-cpu-goes-now.md`
  are superseded.

## Configuration

- `config/c2me.toml`, with key groups `chunkSystem.*`, `ioSystem.*`, `vanillaWorldGenOptimizations.*`,
  `generalOptimizations.*` and `fixes.*`. Each key's comment carries its measured effect.
- Notable defaults: every GPU switch on; `gpuCpuSharePercent` 0; `featuresLockRadius` 1 (the 3×3
  features lock); `tileLocking` off; caches and exact feature rewrites on; `approximateFeatures.ores`
  off, because it changes the world.
- `-Dc2me.*` properties are documented in `docs/system-properties.md`, which does not yet list
  `c2me.gpu.memoryShare`. Diagnostics: `c2me.schedStats`, `c2me.debug.stepTiming`,
  `c2me.debug.validateChunks`. Never ship `c2me.unsafeLockRadius` or
  `c2me.unsafeIgnoreThreadingDetector`.

## Where the time goes: state of the optimisation work

**Amarena pregeneration is scheduling-bound.** A chunk spends about 99% of its life waiting for its
neighbours, and the features step's 3×3 lock is the critical path. Per-step CPU and GPU savings buy
tick headroom on a live server, not pregen speed. Only more eligible work at once (request depth,
tile geometry) or a shorter features step moves the wall clock. See `docs/scheduler-ceiling.md`,
`docs/where-generation-time-goes.md`, `docs/what-the-cpu-still-does.md` and the memory
`c2me-worldgen-is-scheduling-bound`.

| change | where / switch | measured |
|---|---|---|
| worldgen lock sized from vanilla's write radius | chunk system | 4.4× generation |
| structure height-query cache | `cacheStructureHeightQueries` | `structure_starts` −59%, worker CPU −22% |
| cross-chunk aquifer fluid-status cache | `cacheAquiferFluidStatus` | aquifer −44%, core-seconds −7.5% |
| cross-chunk preliminary surface cache | `cachePreliminarySurfaceLevels` | each column walked once instead of by ~25 chunks |
| GPU block fill (the whole noise step) | `gpuFillBlocks` | 48.3 → 38.1 s, bit-exact over 329 M blocks |
| batched fill-ahead | `c2me.gpu.fillBatch` = 8 | −8% wall |
| BulkFill, block access, Lithostitched wiring cache, section NBT | several | −6.6% wall |
| GPU surface, biomes and aquifer cells; surface decided ahead | `gpuSurface`, `gpuBiomes`, `gpuAquiferCells`, `c2me.gpu.surfaceAhead` | CPU and dispatches, not wall |
| `fastLayerScan`, `sculkSpreaderLoops`, `fastBlobWrites` (all exact) | worldgen-vanilla | CPU, not wall |
| request depth 64 → 512 on a short region, 128 at scale | `PregenCommand` | 22.2 → 18.7 s; C2ME-005 |
| tile 1 → 32 at 17 M chunks | `PregenCommand` | 66–80 → ~390 chunks/s |
| generated-chunk index | `GeneratedChunkIndex` | already-generated ground: ~600 chunks/s → instant |

**Tried and rejected** (details in the memories `c2me-bulk-section-write` and
`c2me-worldgen-is-scheduling-bound`): tile locking, features lock radius 0 and 2, sparse lattice
request orders, more worker threads, FP16, predictive prefetch, per-call device height queries.

**Next wall, untried:** single-threaded lighting. The pack uses plain Starlight; `getSources` walks
every non-air section with no palette pre-check, and lighting could move onto the worker pool. See
the memory `c2me-gpu-is-worth-2x-with-a-wide-front`.

## Milestones

| date | |
|---|---|
| 2026-08-22 | clean-room decision for the OpenCL backend (licence) |
| 2026-08-27 | boots clean on the 283-mod pack; generates, saves and reloads |
| 2026-08-31 – 09-02 | merged GPU program, device block fill, GPU on by default, FP32 unconditional |
| 2026-09-03 – 09-04 | CPU throughput round; surface, biomes and cells on the device; scheduling-bound verdict; `LwjglBootstrap`; Distant Horizons removed from the test installs |
| 2026-09-05 – 09-06 | production on 10.1.1.2 (RTX 5060): GPU memory sizing, G1 + tile 32 + 128 in flight, build auto-increment; stop-during-pregen wedge diagnosed |
| 2026-09-07 | nearest-centre tile order (C2ME-002); generated-chunk index (C2ME-003) |

## Open items (2026-09-14)

- **Uncommitted:** the `GeneratedChunkIndex` snapshot-before-save fix and path normalisation, one
  extra test, and `build_number.txt`. Commit `9ea30f1b` had swept in an earlier version of the index.
- **Deployed:** production runs **build7** (built 2026-09-07 09:11), which predates the
  generated-chunk index. The staging copy and the isolated test server have build12.
- **Bugs:** no `ServerStoppingEvent` hook cancels a running pregen (C2ME-004), and the relaunch in
  `server.py` has no cap or backoff.
- **Ideas:** seed the index from existing region files by reading each chunk's `Status` (never mere
  presence); re-measure 512 in flight at scale together with tile 32; attack lighting.
- **Stale text to fix when nearby:** the "Remaining" comment in `settings.gradle`; the build.gradle
  comment that calls GPU acceleration off by default; README's docs index, which lists 12 of 21 docs
  and says "six" packaging traps where the doc now has eight.
- **Knowledge housekeeping:** `docs/*.md` hold design rationale that the global rule places in the
  vault. Migrating it is an offer to make to the user, not something done.

## Knowledge index

- **Vault** (`S:\claude_knowledge_base`): C2ME-001 pregen observer hook · C2ME-002 nearest-centre
  order · C2ME-003 generated-chunk index · C2ME-004 stop during a pregen wedges the server ·
  C2ME-005 pregen defaults at scale · C2ME-006 building and shipping the jar · C2ME-007 LWJGL on
  dedicated servers · C2ME-008 GPU memory sizing · VOXY-007 restarts cancel long jobs · VOXY-008
  release and deploy path · KSF-009 ports on 10.1.1.2 · TOOL-012 RTX 5060 host drivers.
- **Auto-memory** (`C:\Users\sebas\.claude\projects\S--claude-code\memory\c2me-*.md`): the detailed
  history — traps, rejected ideas, measurement hygiene. `c2me-bulk-section-write.md` is the densest.
- **`docs/`:** the measurement write-ups; `ls docs` for all 21, since README's index is partial.
