#!/bin/bash
# One pregeneration of the standard region, driven by /c2me pregen instead of Chunky.
#
# Same server, same world deletion and same region-file check as ab_fill.sh, so the wall time is
# comparable with the Chunky passes. The difference is only who asks for the chunks and in what
# order.
export PATH="/usr/bin:/bin:/c/WINDOWS/system32:/c/WINDOWS:/mingw64/bin"
T=/c/Users/sebas/AppData/Local/Temp/claude/S--claude-code/17c2c776-b625-4e69-842a-13b0a1140f25/scratchpad/amarena-test
REPO=/s/claude_code/c2me/c2me-forge-1201
JAVA="/c/Program Files/Eclipse Adoptium/jdk-21.0.12.8-hotspot/bin/java.exe"
PS="/c/Windows/System32/WindowsPowerShell/v1.0/powershell.exe"
PY=/c/WINDOWS/py
export RCON_PORT=25585 RCON_PASSWORD=dev
CX=${CX:-4096}
CZ=${CZ:-4096}
R=${R:-512}
SPACING=${SPACING:-1}
INFLIGHT=${INFLIGHT:-512}
ARGS=${ARGS:-jvm_sched.txt}

server_pids() {
  "$PS" -NoProfile -Command "(Get-CimInstance Win32_Process -Filter \"Name='java.exe'\" | Where-Object { \$_.CommandLine -like '*win_args_lwjgl*' }).ProcessId" | tr -d '\r' | tr '\n' ' '
}

stop_all() {
  (cd "$REPO" && $PY tools/rcon.py stop >/dev/null 2>&1)
  for i in $(seq 1 90); do
    sleep 2
    [ -z "$(server_pids | tr -d ' ')" ] && return 0
  done
  for p in $(server_pids); do
    "$PS" -NoProfile -Command "Stop-Process -Id $p -Force" >/dev/null 2>&1
  done
  sleep 5
  [ -z "$(server_pids | tr -d ' ')" ]
}

label="$1"
echo "== $label (spacing $SPACING, in flight $INFLIGHT)"
stop_all || { echo "   could not stop the running server"; exit 1; }
sed -i 's/^level-name=.*/level-name=w_gu/' "$T/server.properties"
rm -rf "$T/w_gu"

( cd "$T" && "$JAVA" @$ARGS @win_args_lwjgl.txt nogui > "$T/ab_$label.log" 2>&1 & )
for i in $(seq 1 90); do
  sleep 3
  grep -qE 'For help, type "help"' "$T/ab_$label.log" 2>/dev/null && break
done
if ! grep -qE 'For help, type' "$T/ab_$label.log"; then
  echo "   BOOT FAILED"; tail -3 "$T/ab_$label.log" | cut -c1-160; exit 1
fi
echo "   server pid $(server_pids)"

sleep 4
lines=$(wc -l < "$T/ab_$label.log")
start=$(date +%s.%N)
(cd "$REPO" && $PY tools/rcon.py "c2me pregen $CX $CZ $R $SPACING $INFLIGHT" | tail -1)
died=0
for i in $(seq 1 200); do
  sleep 2
  tail -n +$lines "$T/ab_$label.log" | grep -q 'Pregeneration finished' && break
  if [ -z "$(server_pids | tr -d ' ')" ]; then died=1; break; fi
done
end=$(date +%s.%N)
if [ "$died" = 1 ]; then
  echo "   SERVER DIED mid-generation -- pass void"
  ls -t "$T"/crash-reports/*.txt 2>/dev/null | head -1
  exit 1
fi

echo "   wall $($PY -c "print(round($end-$start,1))") s"
tail -n +$lines "$T/ab_$label.log" | grep -E 'Pregeneration finished' | tail -1 | sed -E 's/.*\]: /   /' | cut -c1-160
echo "   region files written: $(ls "$T/w_gu/region" 2>/dev/null | wc -l)"
grep -E 'block fill: ' "$T/ab_$label.log" | tail -1 | sed -E 's/.*block fill:/   block fill:/' | cut -c1-200
stop_all || echo "   (server did not stop cleanly)"
