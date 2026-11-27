# Linux dedicated-server GPU testing

Development branch: `gpu-linux-compat`. Forge 1.20.1, Java 17 build.

## Install

Build locally with `./gradlew clean build`, or download the archive from a successful Forge 1.20.1 build workflow. Use only the `-all.jar` under `build/libs/` (or in the workflow artifact). Remove other C2ME builds and GPU worldgen mods before testing; do not combine optimizers until compatibility is established.

Install the GPU vendor's OpenCL driver and the system ICD loader, then run `clinfo -l`. A dedicated server needs LWJGL 3.3.1 core and matching natives in its launch class path. The module can install the bundled Linux jars and edit the Forge launch arguments with a backup; if it reports doing so, restart manually. Keep a backup of launch arguments and worlds.

## Baseline

Start with GPU acceleration off. Generate a fresh test world with a fixed seed and your actual server mod list. Record generation throughput, heap settings, CPU/GPU model and driver, and the log. Never use your main world for these experiments.

## First GPU test

Edit the existing `[vanillaWorldGenOptimizations]` section in `config/c2me.toml` (do not duplicate the section):

```toml
useGpuAcceleration = true
gpuFillBlocks = true
gpuAquiferCells = true
gpuBiomes = false
gpuSurface = false
gpuHeightQueries = false
gpuBulkWrite = false
gpuReportSlowKernels = true
```

Add the following to Forge's `user_jvm_args.txt` before launch, adapting the device name to the output of clinfo:

```text
-Dc2me.gpu.device=Arc
-Dc2me.gpu.fp64=true
-Dc2me.gpu.verify=true
-Dc2me.gpu.verifyFill=true
-Dc2me.gpu.verifyAhead=true
```

Generate a fresh world using the baseline seed. Check logs for the selected device, actual GPU dispatches, and nonzero verification sample counts with zero differences. If there are mismatches, crashes or no compared samples, do not treat the test as a pass. GPU biome and surface verification can be tested independently with `-Dc2me.gpu.verifyBiomes=true` or `-Dc2me.gpu.verifySurface=true` and their respective config switches, on disposable worlds only. Modded biome and surface hooks remain a compatibility concern.

## Benchmark

After correctness testing, benchmark in a separate world with verification off, keeping the seed, radius, mod list, settings and hardware constant. FP64 and default FP32 are different precision modes; FP32 does not promise exact parity. Report results separately. Re-enable bulk writing only as a separate test.

Standalone GPU checks (require a working supported OpenCL device):

```sh
./gradlew :c2me-opts-accel-gpu:checkCodegen :c2me-opts-accel-gpu:checkNoiseParity
./gradlew :c2me-opts-accel-gpu:benchmarkGpu
```

The CI build verifies compilation and the repository's packaging checks, not actual GPU world generation. A green build is not permission to use this on a production world.
