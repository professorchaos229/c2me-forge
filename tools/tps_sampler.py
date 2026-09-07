"""Sample server tick time over RCON while something heavy runs.

The question this answers is not "does the GPU generate terrain faster" but "what does terrain
generation do to the tick loop". Those come apart: worldgen runs on worker threads, and what
reaches players is whether the main thread still finishes a tick in 50 ms. A change that costs
wall-clock on the generation but leaves more CPU for the server thread can be the better trade
on a live server, and only tick time shows it.

    py tools/tps_sampler.py <seconds> [interval]

Reads `forge tps`, which reports mean tick time per dimension and overall.
"""

import io
import os
import re
import socket
import struct
import sys
import time

RCON_PORT = int(os.environ.get("RCON_PORT", "25585"))
RCON_PASSWORD = os.environ.get("RCON_PASSWORD", "dev")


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
    return body[8:-2].decode("utf-8", "replace")


def query(command, timeout=30.0):
    with socket.create_connection(("127.0.0.1", RCON_PORT), timeout=timeout) as sock:
        sock.settimeout(timeout)
        sock.sendall(pack(1, 3, RCON_PASSWORD))
        read_packet(sock)
        sock.sendall(pack(100, 2, command))
        return read_packet(sock)


# The overworld line, not the "Overall" summary: with 200-odd modded dimensions the reply is
# longer than one RCON packet and the summary is cut off. The overworld is the dimension being
# generated and the only one doing meaningful work here, so it is also the more honest number --
# an average across 200 idle dimensions would hide exactly the cost being looked for.
DIMENSION = os.environ.get("TPS_DIM", "minecraft:overworld")
OVERALL = re.compile(re.escape(DIMENSION) + r"\)?:?\s*Mean tick time:\s*([0-9]+[.,][0-9]+)\s*ms"
                     r"\.\s*Mean TPS:\s*([0-9]+[.,][0-9]+)")


def main():
    duration = float(sys.argv[1]) if len(sys.argv) > 1 else 60.0
    interval = float(sys.argv[2]) if len(sys.argv) > 2 else 5.0

    samples = []
    start = time.time()
    while time.time() - start < duration:
        try:
            text = query("forge tps")
        except Exception as exc:
            print("  query failed: %s" % exc)
            time.sleep(interval)
            continue
        m = OVERALL.search(text)
        if m:
            mspt = float(m.group(1).replace(",", "."))
            tps = float(m.group(2).replace(",", "."))
            samples.append((mspt, tps))
            print("  t=%5.1fs  %6.2f ms/tick  %5.2f TPS" % (time.time() - start, mspt, tps))
        else:
            print("  unparsed: %s" % text.replace("\n", " | ")[:160])
        time.sleep(interval)

    if samples:
        mspts = [s[0] for s in samples]
        tpss = [s[1] for s in samples]
        print("SUMMARY: %d samples, mean %.2f ms/tick (worst %.2f), mean %.2f TPS (worst %.2f)"
              % (len(samples), sum(mspts) / len(mspts), max(mspts),
                 sum(tpss) / len(tpss), min(tpss)))


if __name__ == "__main__":
    main()
