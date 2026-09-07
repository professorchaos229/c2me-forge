"""Build a log4j2 config that silences one noisy logger, from the installed Forge one.

Some mods log inside worldgen hot paths. Forge captures DEBUG to logs/debug.log by default, so
those lines are formatted and written to disk from every worldgen thread at once, and with C2ME
that is twelve threads serialising on one appender. Measured on the Amarena pack, one such mod
cost 5.4% of all chunk generation -- see docs/mod-conflicts.md.

There is no way to turn a single logger down from the command line, so this takes Forge's own
log4j2.xml out of the installed fmlloader jar, inserts a <Logger> override, and writes the result
next to the server. Generated rather than committed because the file belongs to a particular Forge
version and silently using a stale one would change more of the logging than intended.

Usage:
    py tools/quiet_logger.py <server-dir> <logger-name> [<logger-name> ...]

Then launch with:
    java -Dlog4j.configurationFile=log4j2-quiet.xml @libraries/.../win_args.txt --nogui
"""

import glob
import io
import os
import sys
import zipfile


def find_fmlloader(server_dir):
    hits = glob.glob(os.path.join(server_dir, "libraries", "**", "fmlloader*.jar"),
                     recursive=True)
    if not hits:
        raise SystemExit("no fmlloader jar under %s/libraries" % server_dir)
    # Newest by name, so a server carrying two Forge versions gets the current one.
    return sorted(hits)[-1]


def build(server_dir, loggers):
    jar = find_fmlloader(server_dir)
    with zipfile.ZipFile(jar) as z:
        xml = z.read("log4j2.xml").decode("utf-8")

    marker = "<Loggers>"
    if marker not in xml:
        raise SystemExit("%s has no <Loggers> section; Forge's layout changed" % jar)

    # additivity="false" so the lines do not reach the parent appenders either. level="INFO"
    # rather than "OFF": a warning from the mod is still worth seeing, it is only the per-call
    # debug chatter that costs anything.
    added = "".join(
        '\n        <Logger name="%s" level="INFO" additivity="false"/>' % name
        for name in loggers)
    at = xml.index(marker) + len(marker)
    out = xml[:at] + added + xml[at:]

    dest = os.path.join(server_dir, "log4j2-quiet.xml")
    io.open(dest, "w", encoding="utf-8", newline="\n").write(out)
    return jar, dest


def main(argv):
    if len(argv) < 3:
        raise SystemExit(__doc__)
    jar, dest = build(argv[1], argv[2:])
    print("from:    %s" % os.path.basename(jar))
    print("wrote:   %s" % dest)
    print("silenced: %s" % ", ".join(argv[2:]))
    print()
    print("launch with -Dlog4j.configurationFile=%s" % os.path.basename(dest))


if __name__ == "__main__":
    main(sys.argv)
