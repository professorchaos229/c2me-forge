# Why the GPU loses, measured again after the chunk system got 4.4x faster

> **Superseded, and kept for the reasoning rather than the numbers.** This was measured in the
> twelve-worker era, before this pack became the test subject, and against a generator that
> kept only sixty-four requests outstanding. The verdict has since flipped twice: see
> `gpu-block-fill.md` for the merged program and `what-the-gpu-is-worth.md` for the current
> result, which is 2.1x. In particular the closing figure below -- 234 chunks/s on CPU alone --
> is **not** a number this 283-mod pack has ever produced; its CPU-only time is 40-55 s for the
> same 4,225 chunks, depending on the driver. Do not quote it as a CPU baseline.

## The hypothesis worth re-testing

The GPU was benchmarked as a net loss (16s vs 12s) and shipped disabled. That measurement was
taken while generation was *scheduling*-bound: the worldgen lock was sized from the dependency
radius, so 2 of 12 worker threads ran at a time. Offloading work from an idle CPU cannot help.

Sizing the lock from vanilla's write radius fixed that -- all 12 workers now run, and the CPU is
genuinely the bottleneck. That is the condition under which offload should win, so the verdict
was worth re-testing rather than inheriting.

## It still loses, and by more than noise

Same seed, same 4096-chunk force-load, two runs each:

| | run 1 | run 2 |
|---|---|---|
| GPU off | 22s | 22s |
| GPU on | 25s | 26s |

The GPU is engaged, not silently falling back: `Selected OpenCL device: gfx1100 (Advanced Micro
Devices, 42 CU, 20464 MiB, fp64=true)`, 21 noise functions compiled into 1,082,300 characters of
OpenCL C, and the batch statistics report `100.0%` of grids going to the GPU.

## The reason is batch size, and no amount of tuning fixes it

The per-kernel guard reports what the device is actually being asked to do:

    56 dispatches, 779 positions and 1,2 callers each, 452 us each, 1,7 M pos/s

**~1.1 callers per dispatch, ~1200 positions.** `TARGET_BATCH` is 65536. A 42-CU card handed
1200 work items spends its time on dispatch latency, not arithmetic -- 315 to 460 microseconds
per dispatch for most kernels, and four of the eight kernels come out slower than a *single* CPU
thread (3.1 M pos/s against 9.7 M; 2.5 against 8.6; 3.0 against 5.3; 2.2 against 3.1).

The batching linger had been turned off because speculative waiting measured as the largest
single cost -- under the old scheduling regime, where there were no concurrent callers to wait
for. That reason no longer holds, so it was re-tested across three settings:

| linger | time | callers/dispatch | positions/dispatch |
|---|---|---|---|
| 0 | 25s | 1.13 | 1,240 |
| 300 us | 31s | 1.71 | 1,895 |
| 2000 us | 36s | 2.09 | 2,322 |

Lingering does what it is supposed to -- batches roughly double -- and wall time gets
monotonically worse. The wait sits on a worker thread's critical path, so buying a bigger batch
costs more generation time than the bigger batch saves.

It cannot be tuned out of this. Each caller is one chunk's interpolator grid, about 1100
positions. Twelve workers hold about one caller each, so the theoretical maximum batch is
roughly 13k positions even if all twelve blocked at once -- five times short of the target, and
blocking all twelve is precisely what makes it slower.

## What would actually have to change

The limit is *where the GPU attaches*, not the kernels, which are bit-exact and compile fine.
Winning would mean dispatching many chunks' density evaluation as one unit -- evaluating a whole
region's noise in a single dispatch, driven by the pregenerator rather than by per-chunk
interpolator callbacks. That is a different integration seam, not a tuning parameter.

Which is the same conclusion the chunks/s target points at: 300 chunks/s is a chunk-system
number. The chunk system now does 234 chunks/s peak on CPU alone.
