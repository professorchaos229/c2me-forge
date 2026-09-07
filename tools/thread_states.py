"""Sample what worldgen threads are DOING, not how much CPU they burn.

CPU utilisation answers "how much work is happening"; it cannot answer "why isn't more happening".
When generation stops getting faster as CPU work is removed, the interesting question is what the
worker threads are doing during the time they are not on a core -- parked on a lock, waiting for
a GPU dispatch, waiting for a dependency, or simply not having been given anything to do. Those
have completely different fixes, and CPU graphs cannot tell them apart.

This takes repeated thread dumps and, for each sampled thread, records its state and the frame it
is sitting in. A thread with no work parks in the executor's idle loop; a thread blocked on a
dependency parks somewhere else entirely, and the frame says which.

    py tools/thread_states.py <pid> <seconds> [interval] [--prefix c2me-worker]

Reports, per state, how many samples landed there, and for the non-running ones the top frames
below the park -- which is the answer to "what is it waiting for".
"""

import collections
import os
import re
import subprocess
import sys
import time


def jstack_tool():
    for candidate in (
            r"C:\Program Files\Eclipse Adoptium\jdk-21.0.12.8-hotspot\bin\jstack.exe",
            "jstack"):
        if candidate == "jstack" or os.path.isfile(candidate):
            return candidate
    raise SystemExit("no jstack found")


HEADER = re.compile(r'^"([^"]+)".*?(?:\bdaemon\b)?.*$')
STATE = re.compile(r"^\s+java\.lang\.Thread\.State:\s+(\w+)")
FRAME = re.compile(r"^\s+at ([\w$.<>]+\.[\w$<>]+)\(")


def dump(pid, tool):
    """Yields (threadName, state, frames[]) for one thread dump."""
    try:
        out = subprocess.run([tool, str(pid)], capture_output=True, text=True,
                             timeout=60).stdout
    except Exception as exc:
        print("  jstack failed: %s" % exc)
        return
    name, state, frames = None, None, []
    for line in out.splitlines():
        if line.startswith('"'):
            if name is not None:
                yield name, state, frames
            m = HEADER.match(line)
            name, state, frames = (m.group(1) if m else "?"), None, []
        elif name is not None:
            m = STATE.match(line)
            if m:
                state = m.group(1)
                continue
            m = FRAME.match(line)
            if m:
                frames.append(m.group(1))
    if name is not None:
        yield name, state, frames


def main():
    if len(sys.argv) < 3:
        raise SystemExit(__doc__)
    pid = int(sys.argv[1])
    duration = float(sys.argv[2])
    interval = float(sys.argv[3]) if len(sys.argv) > 3 and not sys.argv[3].startswith("--") else 2.0
    prefix = "c2me-worker"
    for i, a in enumerate(sys.argv):
        if a == "--prefix":
            prefix = sys.argv[i + 1]

    tool = jstack_tool()
    states = collections.Counter()
    waits = collections.Counter()
    running = collections.Counter()
    dumps = 0

    end = time.time() + duration
    while time.time() < end:
        found = False
        for name, state, frames in dump(pid, tool):
            if not name.startswith(prefix):
                continue
            found = True
            states[state] += 1
            # The frame just below the park/wait plumbing is what the thread is waiting FOR.
            # Skip the whole locking apparatus, not just the park: AbstractQueuedSynchronizer
            # frames say "a lock" and nothing about WHICH lock, which is the only interesting
            # part. The first frame below them is the code that owns the contention.
            meaningful = [f for f in frames
                          if not f.startswith(("jdk.internal.misc.Unsafe",
                                               "java.util.concurrent.locks.LockSupport",
                                               "java.util.concurrent.locks.AbstractQueuedSynchronizer",
                                               "java.util.concurrent.locks.ReentrantLock",
                                               "java.util.concurrent.ForkJoinPool",
                                               "java.util.concurrent.ThreadPoolExecutor",
                                               "java.lang.Object.wait",
                                               "java.lang.Thread.sleep"))]
            top = meaningful[0] if meaningful else "(no frames)"
            if state == "RUNNABLE":
                running[top] += 1
            else:
                waits[top] += 1
        if found:
            dumps += 1
        time.sleep(interval)

    total = sum(states.values())
    if not total:
        print("no threads matching %r were sampled" % prefix)
        return
    print("\n%d dumps, %d thread-samples matching %r" % (dumps, total, prefix))
    print("\nstates:")
    for state, n in states.most_common():
        print("  %-16s %6d  %5.1f%%" % (state, n, 100.0 * n / total))

    print("\nwhat the NOT-running threads are waiting on:")
    for frame, n in waits.most_common(12):
        print("  %6d  %5.1f%%  %s" % (n, 100.0 * n / total, frame))

    print("\nwhat the running threads are doing:")
    for frame, n in running.most_common(8):
        print("  %6d  %5.1f%%  %s" % (n, 100.0 * n / total, frame))


if __name__ == "__main__":
    main()
