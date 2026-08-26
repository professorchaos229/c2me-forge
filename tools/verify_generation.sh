#!/usr/bin/env bash
#
# Boot the dev server, force-generate a known area, and check it came back.
#
# The check counts chunks in the forced region files, not the world total. The spawn area does
# not persist in full -- a chunk only reaches disk once it is dirty and saved -- so a threshold
# on the total silently never arrives, and the poll loop spins until something times out. Asking
# "are all 1024 chunks of r.8.8 present" has an exact answer.
#
# Usage: tools/verify_generation.sh [region_side]   (default 1 -> 1024 chunks at 4096,4096)

set -u
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"
SIDE="${1:-1}"
EXPECTED=$((SIDE * SIDE * 1024))

pkill_java() {
    powershell -NoProfile -Command "Get-CimInstance Win32_Process -Filter \"Name='java.exe'\" | Where-Object { \$_.CommandLine -like '*forge*' } | ForEach-Object { Stop-Process -Id \$_.ProcessId -Force }" >/dev/null 2>&1
}

count_forced() {
    py - "$SIDE" <<'PY'
import io, os, struct, sys
side = int(sys.argv[1])
d = 'run/c2me-test/region'
total = 0
if os.path.isdir(d):
    for name in os.listdir(d):
        if not name.endswith('.mca'):
            continue
        _, rx, rz, _ = name.split('.')
        if not (8 <= int(rx) < 8 + side and 8 <= int(rz) < 8 + side):
            continue
        h = io.open(os.path.join(d, name), 'rb').read(4096)
        if len(h) < 4096:
            continue
        total += sum(1 for i in range(0, 4096, 4)
                     if struct.unpack('>I', h[i:i + 4])[0] >> 8)
print(total)
PY
}

pkill_java; sleep 2
rm -rf run/c2me-test; rm -f run/gradle-runserver.log
./gradlew runServer --console=plain -PlogLevel=info -Pc2meDebug=false > run/gradle-runserver.log 2>&1 &
until grep -qaE 'Done \([0-9.,]+s\)! For help|Caused by|BUILD FAILED' run/gradle-runserver.log 2>/dev/null; do sleep 5; done
BOOT=$(grep -a 'Done (' run/gradle-runserver.log | tail -1)
if [ -z "$BOOT" ]; then
    echo "FAILED TO BOOT"; tr -d '\0' < run/gradle-runserver.log | grep -aE "Caused by|Mixin apply failed" | head -3; exit 1
fi
echo "$BOOT"

CMDS=""
for i in $(seq 0 $((SIDE * 2 - 1))); do
  for j in $(seq 0 $((SIDE * 2 - 1))); do
    x=$((4096 + i * 256)); z=$((4096 + j * 256))
    CMDS="$CMDS \"forceload add $x $z $((x + 255)) $((z + 255))\""
  done
done
eval "py tools/rcon.py $CMDS" > /dev/null 2>&1

for _ in $(seq 1 90); do
    py tools/rcon.py "save-all flush" >/dev/null 2>&1
    N=$(count_forced)
    [ "$N" -ge "$EXPECTED" ] && break
    sleep 5
done
echo "forced chunks on disk: $N / $EXPECTED"

py tools/rcon.py \
  "execute if block 4200 -50 4200 #minecraft:base_stone_overworld" \
  "execute if block 4200 -64 4200 minecraft:bedrock" \
  "execute if block 4200 300 4200 minecraft:air" 2>&1 | tail -3

py tools/rcon.py stop >/dev/null 2>&1
until grep -qaE "BUILD (SUCCESSFUL|FAILED)" run/gradle-runserver.log 2>/dev/null; do sleep 5; done
ERRS=$(tr -d '\0' < run/gradle-runserver.log | grep -acE '\[Server thread/ERROR\]|Caused by')
echo "server-thread errors: $ERRS"
tr -d '\0' < run/gradle-runserver.log | grep -oE "waiting for [0-9]+ chunks" | uniq -c | tail -2
if [ "$N" -ge "$EXPECTED" ] && [ "$ERRS" -eq 0 ]; then
    echo "VERIFY OK"
else
    echo "VERIFY FAILED"
    exit 1
fi
