"""Attribute worldgen CPU time from a JFR recording.

Step timing says which generation step costs what; it cannot say what the step is *doing*. That
gap is where this port kept guessing wrong: structure_starts was 40% of generation with two thirds
of it in structures that get assembled and thrown away, and three separate mixin-based attempts to
find out why measured the wrong thing or could not be spelled at all (see
docs/structure-starts-cost.md). Sampling the stacks answers it directly and does not need a mixin
that Mixin will accept.

Reads jdk.ExecutionSample events, keeps the ones on C2ME's worldgen workers, and reports:

  * self time -- the leaf frame, i.e. where the CPU actually is;
  * time under a chosen root, so "what does tryGenerateStructure spend itself on" has an answer;
  * the callers of a chosen method.

Usage:
    py tools/profile_worldgen.py <recording.jfr> [--root <substring>] [--callers <substring>]
                                [--thread <substring>] [--top N]

A sampling profiler reports where threads *are*, weighted by wall time, and the workers here are
CPU-bound, so shares are proportional to CPU cost. Samples land only at safepoints, so a tight
intrinsic loop can be attributed to its caller -- read the tree, not one line.
"""

import argparse
import collections
import os
import re
import subprocess
import sys


def jfr_tool():
    java_home = os.environ.get("JAVA_HOME")
    candidates = []
    if java_home:
        candidates.append(os.path.join(java_home, "bin", "jfr.exe"))
        candidates.append(os.path.join(java_home, "bin", "jfr"))
    candidates += [
        r"C:\Program Files\Eclipse Adoptium\jdk-21.0.12.8-hotspot\bin\jfr.exe",
        "jfr",
    ]
    for c in candidates:
        if c == "jfr" or os.path.isfile(c):
            return c
    raise SystemExit("no jfr tool found; set JAVA_HOME to a JDK 21")


# "  com.example.Type.method(ParamType) line: 42" -- the parameter list and line number vary
# between JDKs, so only the qualified name up to the paren is taken.
FRAME = re.compile(r"^\s+(?:at\s+)?([\w$.<>]+\.[\w$<>]+)\(")
THREAD = re.compile(r'^\s*sampledThread\s*=\s*"([^"]*)"')


def read_samples(path, thread_filter):
    """Yields one list of frames per sample, outermost last (JFR prints leaf first)."""
    # --stack-depth is essential: `jfr print` truncates every stack to FIVE frames by default,
    # which silently turns any caller or root analysis into nonsense. It is unrelated to the
    # recording's own -XX:FlightRecorderOptions=stackdepth, which controls what was captured.
    proc = subprocess.Popen(
        [jfr_tool(), "print", "--stack-depth", "2048",
         "--events", "jdk.ExecutionSample", path],
        stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
        text=True, encoding="utf-8", errors="replace")

    frames = []
    thread = None
    in_stack = False
    for line in proc.stdout:
        if line.startswith("jdk.ExecutionSample"):
            if frames and (not thread_filter or (thread and thread_filter in thread)):
                yield frames
            frames, thread, in_stack = [], None, False
            continue
        m = THREAD.match(line)
        if m:
            thread = m.group(1)
            continue
        if "stackTrace" in line:
            in_stack = True
            continue
        if in_stack:
            m = FRAME.match(line)
            if m:
                frames.append(m.group(1))
            elif line.strip() in ("]", "}"):
                in_stack = False
    if frames and (not thread_filter or (thread and thread_filter in thread)):
        yield frames
    proc.stdout.close()
    proc.wait()


def short(name, width=88):
    # Package names carry no information once the class is unambiguous, and the interesting
    # frames here are deep in net.minecraft.* or com.ishland.*.
    parts = name.split(".")
    if len(parts) > 3:
        name = ".".join(parts[-3:])
    return name if len(name) <= width else name[:width - 1] + "\u2026"


def report(title, counter, total, top):
    if not counter:
        print("  (nothing matched)")
        return
    print("%s  (%d samples)" % (title, total))
    for name, n in counter.most_common(top):
        print("  %6.2f%%  %6d  %s" % (100.0 * n / total, n, short(name)))
    print()


def main(argv):
    ap = argparse.ArgumentParser()
    ap.add_argument("recording")
    ap.add_argument("--thread", default="c2me-worker")
    ap.add_argument("--root", default=None,
                    help="restrict to samples whose stack contains this substring")
    ap.add_argument("--callers", default=None,
                    help="report who calls frames matching this substring")
    ap.add_argument("--top", type=int, default=25)
    args = ap.parse_args(argv[1:])

    self_time = collections.Counter()
    callers = collections.Counter()
    total = 0
    matched = 0

    for frames in read_samples(args.recording, args.thread):
        total += 1
        if args.root and not any(args.root in f for f in frames):
            continue
        matched += 1
        self_time[frames[0]] += 1
        if args.callers:
            for i, f in enumerate(frames):
                if args.callers in f and i + 1 < len(frames):
                    callers[frames[i + 1]] += 1
                    break

    if total == 0:
        raise SystemExit("no samples on threads matching %r" % args.thread)

    print("thread filter: %r -- %d samples" % (args.thread, total))
    if args.root:
        print("root filter:   %r -- %d samples (%.1f%% of worker time)"
              % (args.root, matched, 100.0 * matched / total))
    print()
    report("self time (leaf frame)", self_time, matched or total, args.top)
    if args.callers:
        report("callers of %r" % args.callers, callers, sum(callers.values()) or 1, args.top)


if __name__ == "__main__":
    main(sys.argv)
