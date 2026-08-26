"""Send commands to a running dev server over RCON.

The dev loop needs a control channel. `runServer` under Gradle has no usable stdin, so without
this the only ways to end a run are to kill the JVM -- which skips the shutdown save, the exact
path that crashed once already -- or to wait for an autosave 6000 ticks away.

RCON gives the checks that actually exercise the chunk system:

    py tools/rcon.py "forceload add -512 -512 512 512"   generate far outside the spawn area
    py tools/rcon.py save-all                            flush, so the region files can be read
    py tools/rcon.py stop                                the ordered shutdown path

Enable it in run/server.properties with enable-rcon=true, rcon.port=25575, rcon.password=dev.

The protocol is three packet types over TCP: a login, a command, and a response, each a
little-endian length, request id and type, then two NUL-terminated strings. A response with id
-1 means the password was refused.

Minecraft replies with exactly one packet per command. The usual trick of chasing a long reply
with an empty command as a sentinel is a Source-engine idiom that this server does not
implement -- it treats the empty packet as a malformed command and drops the connection, which
looks like the server dying under load rather than a client bug.
"""

import io
import os
import re
import socket
import struct
import sys

LOGIN, COMMAND, RESPONSE = 3, 2, 0


def pack(request_id, kind, body):
    payload = struct.pack("<ii", request_id, kind) + body.encode("utf-8") + b"\0\0"
    return struct.pack("<i", len(payload)) + payload


def read_packet(sock):
    raw = b""
    while len(raw) < 4:
        chunk = sock.recv(4 - len(raw))
        if not chunk:
            raise EOFError("server closed the connection")
        raw += chunk
    (length,) = struct.unpack("<i", raw)
    body = b""
    while len(body) < length:
        chunk = sock.recv(length - len(body))
        if not chunk:
            raise EOFError("server closed the connection mid-packet")
        body += chunk
    request_id, kind = struct.unpack("<ii", body[:8])
    return request_id, kind, body[8:-2].decode("utf-8", "replace")


def properties(path):
    values = {}
    if os.path.isfile(path):
        for line in io.open(path, encoding="utf-8", errors="replace"):
            m = re.match(r"\s*([^#=\s][^=]*)=(.*)", line.rstrip("\n"))
            if m:
                values[m.group(1).strip()] = m.group(2).strip()
    return values


def send(commands, host, port, password, timeout=30.0):
    with socket.create_connection((host, port), timeout=timeout) as sock:
        sock.settimeout(timeout)
        sock.sendall(pack(1, LOGIN, password))
        request_id, _, _ = read_packet(sock)
        if request_id == -1:
            raise SystemExit("rcon: authentication failed")

        for index, command in enumerate(commands):
            sock.sendall(pack(100 + index, COMMAND, command))
            try:
                _, _, text = read_packet(sock)
            except EOFError:
                # `stop` closes the connection instead of replying, which is success.
                print("%s -> (connection closed)" % command)
                break
            print("%s -> %s" % (command, text.strip() or "(no output)"))


if __name__ == "__main__":
    args = sys.argv[1:]
    if not args:
        raise SystemExit(__doc__)
    root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    props = properties(os.path.join(root, "run", "server.properties"))
    send(args,
         os.environ.get("RCON_HOST", "127.0.0.1"),
         int(os.environ.get("RCON_PORT", props.get("rcon.port", "25575"))),
         os.environ.get("RCON_PASSWORD", props.get("rcon.password", "dev")))
