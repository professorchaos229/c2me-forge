# Deciding whether to turn GPU acceleration on

GPU acceleration ships **off**. Whether it is worth turning on is a per-machine question, and
guessing it wrong is easy in both directions, so the mod can measure it.

## Without a server

    ./gradlew benchmarkGpu

Runs the same device selection the mod does, so "no usable device" here means what it would mean
in game. Useful before committing a world to a setting, and during development, where booting
Minecraft to answer a throughput question is a poor trade.

## With a server

    /c2me gpubench          (permission level 2)

The report also goes to the server log, because a command run over RCON returns before the
benchmark finishes -- the caller would otherwise see "running the benchmark" and never the
answer.

## What it measures, and why those two things

    dispatch scaling:
         1024 pos       5.2 M pos/s  (  198.2 us/dispatch)
         4096 pos      23.5 M pos/s  (  173.9 us/dispatch)
        16384 pos      83.6 M pos/s  (  196.0 us/dispatch)
        65536 pos     162.4 M pos/s  (  403.5 us/dispatch)
       262144 pos     271.9 M pos/s  (  964.1 us/dispatch)
      CPU: 23.1 M pos/s per thread, 24 worldgen threads -> 553.8 M pos/s together
      worldgen dispatches carry about 1200 positions -> GPU 6.2 M pos/s there
      VERDICT: leave it OFF -- about 0.01x the CPU at the batch size in use

**Dispatch size**, because a dispatch costs a roughly fixed ~180us whatever its size, so
throughput is near-linear in batch size until that stops dominating. Worldgen currently hands
the device one chunk's interpolator grid at a time -- about 1200 positions -- which is far down
the left of that curve. Quoting a GPU's peak throughput answers the wrong question.

**Thread count**, because the GPU is not racing one core. It is racing every worldgen thread at
once, so the comparison is GPU throughput at the real batch size against the per-thread rate
times the worker count.

Both are measured rather than assumed, and the report prints them whichever way the verdict
lands -- a recommendation without its numbers is not worth much.

## Caveats

The standalone benchmark uses a synthetic density graph with no noise samplers. That is cheaper
than real terrain on **both** sides, so the absolute figures read high and the ratio is what
carries. The report says so.

A dedicated server has no LWJGL at all, so OpenCL is unavailable there by design and the verdict
is always OFF. GPU acceleration is effectively client-side unless you add LWJGL yourself. That
is not a packaging fault, and the log says which of the two it is.
