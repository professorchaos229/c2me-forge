"""Sample a process's CPU utilisation while it works.

Answers a question the wall-clock A/B cannot: whether the GPU run leaves CPU capacity unused.
If worldgen with the GPU on is slower *and* burns fewer core-seconds, the worker threads are
sitting on the device rather than computing, and the two could in principle run side by side --
the CPU doing what it does today while the GPU takes a share. If it is slower and burns the same
or more, there is nothing to reclaim and a hybrid split would only add contention.

    py tools/cpu_sampler.py <pid> <seconds> [interval]

Prints a sample line per interval and a summary. Utilisation is the process's own CPU time as a
fraction of one core, and as a fraction of all cores on the machine.
"""

import ctypes
import ctypes.wintypes as w
import os
import sys
import time

kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)

PROCESS_QUERY_LIMITED_INFORMATION = 0x1000


class FILETIME(ctypes.Structure):
    _fields_ = [("dwLowDateTime", w.DWORD), ("dwHighDateTime", w.DWORD)]


def as_100ns(ft):
    return (ft.dwHighDateTime << 32) | ft.dwLowDateTime


def cpu_times(handle):
    """Returns (kernel + user) CPU time in seconds for the process."""
    creation, exit_, kernel, user = FILETIME(), FILETIME(), FILETIME(), FILETIME()
    ok = kernel32.GetProcessTimes(handle, ctypes.byref(creation), ctypes.byref(exit_),
                                  ctypes.byref(kernel), ctypes.byref(user))
    if not ok:
        raise ctypes.WinError(ctypes.get_last_error())
    # FILETIME counts 100-nanosecond intervals.
    return (as_100ns(kernel) + as_100ns(user)) / 1e7


def main():
    if len(sys.argv) < 3:
        raise SystemExit(__doc__)
    pid = int(sys.argv[1])
    duration = float(sys.argv[2])
    interval = float(sys.argv[3]) if len(sys.argv) > 3 else 2.0
    cores = os.cpu_count()

    handle = kernel32.OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, False, pid)
    if not handle:
        raise SystemExit("cannot open pid %d: %s" % (pid, ctypes.WinError(ctypes.get_last_error())))

    print("pid %d, %d logical cores, sampling %.0fs every %.1fs"
          % (pid, cores, duration, interval))
    start_cpu = cpu_times(handle)
    start_wall = time.time()
    prev_cpu, prev_wall = start_cpu, start_wall
    peak = 0.0

    while time.time() - start_wall < duration:
        time.sleep(interval)
        now_cpu = cpu_times(handle)
        now_wall = time.time()
        d_cpu = now_cpu - prev_cpu
        d_wall = now_wall - prev_wall
        busy_cores = d_cpu / d_wall if d_wall > 0 else 0.0
        peak = max(peak, busy_cores)
        print("  t=%5.1fs  %6.2f cores busy  (%5.1f%% of %d)"
              % (now_wall - start_wall, busy_cores, 100.0 * busy_cores / cores, cores))
        prev_cpu, prev_wall = now_cpu, now_wall

    total_cpu = cpu_times(handle) - start_cpu
    total_wall = time.time() - start_wall
    print("SUMMARY: %.1f core-seconds over %.1f s wall = %.2f cores average "
          "(%.1f%% of %d), peak %.2f cores"
          % (total_cpu, total_wall, total_cpu / total_wall,
             100.0 * total_cpu / total_wall / cores, cores, peak))


if __name__ == "__main__":
    main()
