"""Sample actual GPU engine utilisation while worldgen runs.

Everything this repository knows about GPU idleness so far is inferred from per-dispatch numbers:
a dispatch occupies about 116 of the device's 420 resident wave slots, and dispatches for one
kernel arrive milliseconds apart. Both imply the device is idle much of the time, but neither
measures it. Windows exposes per-process GPU engine counters, which do.

    py tools/gpu_util.py <seconds> [interval] [pid]

Reports utilisation per engine type (compute, 3D, copy), summed across the process's engine
instances. A low compute number with worldgen running means the device is waiting for work, and
the lever is the rate and size of dispatches -- not the kernel.
"""

import re
import subprocess
import sys
import time

POWERSHELL = "C:/Windows/System32/WindowsPowerShell/v1.0/powershell.exe"


def sample(pid_filter):
    """Returns {engineType: percent} summed over matching engine instances."""
    script = (
        "(Get-Counter '\\GPU Engine(*)\\Utilization Percentage' -ErrorAction SilentlyContinue)"
        ".CounterSamples | ForEach-Object { \"$($_.InstanceName)=$($_.CookedValue)\" }"
    )
    try:
        out = subprocess.run([POWERSHELL, "-NoProfile", "-Command", script],
                             capture_output=True, text=True, timeout=60).stdout
    except Exception as exc:
        print("  counter read failed: %s" % exc)
        return {}

    totals = {}
    for line in out.splitlines():
        line = line.strip()
        if "=" not in line:
            continue
        instance, _, value = line.rpartition("=")
        try:
            v = float(value.replace(",", "."))
        except ValueError:
            continue
        if v <= 0.0:
            continue
        if pid_filter and ("pid_%d_" % pid_filter) not in instance:
            continue
        m = re.search(r"engtype_(\w+)", instance)
        kind = m.group(1) if m else "other"
        totals[kind] = totals.get(kind, 0.0) + v
    return totals


def main():
    duration = float(sys.argv[1]) if len(sys.argv) > 1 else 60.0
    interval = float(sys.argv[2]) if len(sys.argv) > 2 else 3.0
    pid = int(sys.argv[3]) if len(sys.argv) > 3 else 0

    print("sampling GPU engines for %.0fs%s"
          % (duration, (" (pid %d only)" % pid) if pid else " (all processes)"))
    series = {}
    n = 0
    start = time.time()
    while time.time() - start < duration:
        totals = sample(pid)
        if totals:
            n += 1
            for kind, v in totals.items():
                series.setdefault(kind, []).append(v)
            top = sorted(totals.items(), key=lambda kv: -kv[1])[:3]
            print("  t=%5.1fs  %s" % (time.time() - start,
                                      "  ".join("%s=%.1f%%" % (k, v) for k, v in top)))
        time.sleep(interval)

    if not n:
        print("no non-zero GPU engine samples")
        return
    print("\nSUMMARY over %d samples:" % n)
    for kind, values in sorted(series.items(), key=lambda kv: -sum(kv[1])):
        # Absent samples are genuine zeroes, so average over every sample taken.
        mean = sum(values) / n
        print("  %-10s mean %6.1f%%  peak %6.1f%%" % (kind, mean, max(values)))


if __name__ == "__main__":
    main()
