"""One end-to-end worldgen run on the test server, timed, with the GPU on or off.

The GPU benchmark measures a kernel against a CPU reference over the same positions. That is
the right question for "is this kernel fast" and the wrong one for "does this generate terrain
faster", which is what actually matters -- worldgen also does structures, surface, carvers,
features and lighting, and the density function is only part of the noise step. A microbenchmark
ratio does not carry across that.

So this generates a fixed area with Chunky and times it, twice, changing one thing.

    py tools/gpu_ab.py cpu       baseline: useGpuAcceleration = false
    py tools/gpu_ab.py gpu-fp32  useGpuAcceleration = true, -Dc2me.gpu.fp32=true

Each run gets its own world directory and the same seed, so the two are directly comparable and
can afterwards be diffed block for block with diff_regions.py -- which is the other half of the
question, because FP32 is not bit-exact with the CPU path and the size of that difference decides
whether it is usable at all.
"""

import io
import os
import re
import shutil
import socket
import struct
import subprocess
import sys
import time

SERVER = os.path.join(
    os.environ.get("LOCALAPPDATA", ""), "Temp", "claude", "S--claude-code",
    "17c2c776-b625-4e69-842a-13b0a1140f25", "scratchpad", "amarena-test")
JAVA = r"C:\Program Files\Eclipse Adoptium\jdk-21.0.12.8-hotspot\bin\java.exe"

RCON_PORT = 25585
RCON_PASSWORD = "dev"

# 64x64 chunks centred on the area earlier profiling runs used. Big enough that boot noise and
# the first-chunk warmup do not dominate, small enough to iterate on.
CENTER = (4096, 4096)
RADIUS = 512
EXPECTED_CHUNKS = (2 * RADIUS // 16) ** 2


def rcon(commands, timeout=120.0):
    out = []
    with socket.create_connection(("127.0.0.1", RCON_PORT), timeout=timeout) as sock:
        sock.settimeout(timeout)
        sock.sendall(pack(1, 3, RCON_PASSWORD))
        if read_packet(sock)[0] == -1:
            raise SystemExit("rcon: authentication failed")
        for i, command in enumerate(commands):
            sock.sendall(pack(100 + i, 2, command))
            try:
                out.append(read_packet(sock)[2].strip())
            except EOFError:
                out.append("(connection closed)")
                break
    return out


def pack(request_id, kind, body):
    payload = struct.pack("<ii", request_id, kind) + body.encode("utf-8") + b"\0\0"
    return struct.pack("<i", len(payload)) + payload


def read_packet(sock):
    raw = b""
    while len(raw) < 4:
        chunk = sock.recv(4 - len(raw))
        if not chunk:
            raise EOFError("closed")
        raw += chunk
    (length,) = struct.unpack("<i", raw)
    body = b""
    while len(body) < length:
        chunk = sock.recv(length - len(body))
        if not chunk:
            raise EOFError("closed mid-packet")
        body += chunk
    rid, kind = struct.unpack("<ii", body[:8])
    return rid, kind, body[8:-2].decode("utf-8", "replace")


def set_property(path, key, value):
    lines = io.open(path, encoding="utf-8").read().splitlines()
    done = False
    for i, line in enumerate(lines):
        if re.match(r"\s*%s\s*=" % re.escape(key), line):
            lines[i] = "%s=%s" % (key, value)
            done = True
    if not done:
        lines.append("%s=%s" % (key, value))
    io.open(path, "w", encoding="utf-8", newline="\n").write("\n".join(lines) + "\n")


def set_gpu(path, enabled):
    text = io.open(path, encoding="utf-8").read()
    new = re.sub(r"useGpuAcceleration = (true|false)",
                 "useGpuAcceleration = %s" % ("true" if enabled else "false"), text)
    if new == text and ("true" if enabled else "false") not in text:
        raise SystemExit("could not set useGpuAcceleration in %s" % path)
    io.open(path, "w", encoding="utf-8", newline="\n").write(new)


def wait_for(log, pattern, timeout, what):
    """Polls a growing log file. Returns the matching line, or exits."""
    deadline = time.time() + timeout
    rx = re.compile(pattern)
    while time.time() < deadline:
        if os.path.isfile(log):
            for line in io.open(log, encoding="utf-8", errors="replace"):
                if rx.search(line):
                    return line.strip()
        time.sleep(3.0)
    raise SystemExit("timed out after %ds waiting for %s" % (timeout, what))


def count_chunks(world):
    """Chunks actually present on disk, which is the check that has an exact answer."""
    region = os.path.join(SERVER, world, "region")
    total = 0
    if os.path.isdir(region):
        for name in os.listdir(region):
            if not name.endswith(".mca"):
                continue
            head = io.open(os.path.join(region, name), "rb").read(4096)
            if len(head) < 4096:
                continue
            total += sum(1 for i in range(0, 4096, 4)
                         if struct.unpack(">I", head[i:i + 4])[0] >> 8)
    return total


def main():
    if len(sys.argv) < 2 or sys.argv[1] not in ("cpu", "gpu-fp32"):
        raise SystemExit(__doc__)
    mode = sys.argv[1]
    world = "world_" + mode.replace("-", "_")
    log = os.path.join(SERVER, "ab_%s.log" % mode.replace("-", "_"))

    # A world left over from a previous run would be loaded instead of generated, and the run
    # would report a time for reading region files.
    target = os.path.join(SERVER, world)
    if os.path.isdir(target):
        shutil.rmtree(target)
    for stale in ("ab_%s.log" % mode.replace("-", "_"),):
        p = os.path.join(SERVER, stale)
        if os.path.isfile(p):
            os.remove(p)

    set_property(os.path.join(SERVER, "server.properties"), "level-name", world)
    set_gpu(os.path.join(SERVER, "config", "c2me.toml"), mode != "cpu")

    args = ["-Xmx12G", "-Xms4G",
            "-Dlog4j.configurationFile=log4j2-quiet.xml"]
    if mode == "gpu-fp32":
        args.append("-Dc2me.gpu.fp32=true")
    io.open(os.path.join(SERVER, "ab_jvm.txt"), "w", encoding="utf-8",
            newline="\n").write("\n".join(args) + "\n")

    print("=== %s: world=%s gpu=%s" % (mode, world, mode != "cpu"))
    handle = io.open(log, "wb")
    proc = subprocess.Popen(
        [JAVA, "@ab_jvm.txt", "@win_args_lwjgl.txt", "nogui"],
        cwd=SERVER, stdout=handle, stderr=subprocess.STDOUT, stdin=subprocess.DEVNULL)
    try:
        wait_for(log, r"For help, type", 600, "server boot")
        print("booted")

        rcon(["chunky world minecraft:overworld",
              "chunky center %d %d" % CENTER,
              "chunky shape square",
              "chunky radius %d" % RADIUS])
        start = time.time()
        print(rcon(["chunky start"])[0])

        # Chunky prints its own completion line; the disk count is the independent check that
        # it generated what it claimed.
        done = wait_for(log, r"Task finished for", 3600, "chunky completion")
        elapsed = time.time() - start
        print(done)

        rcon(["save-all flush"], timeout=600)
        time.sleep(5)
        on_disk = count_chunks(world)
        print("RESULT %s: %.1f s wall, %d chunks on disk (expected >= %d)"
              % (mode, elapsed, on_disk, EXPECTED_CHUNKS))
    finally:
        try:
            rcon(["stop"], timeout=60)
        except Exception as exc:
            print("stop failed (%s); killing" % exc)
            proc.kill()
        proc.wait(timeout=300)
        handle.close()


if __name__ == "__main__":
    main()
