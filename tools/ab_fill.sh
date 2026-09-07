#!/bin/bash
# Paired timing of one Chunky region, changing only what the caller sets in c2me.toml.
#
# Every pass starts by killing whatever test server is running and deleting the world, then
# proves it actually generated: it reports the pid it booted and the region files on disk
# afterwards. An earlier version of this script trusted that no server was left over from the
# previous step, and a run answered by a stale server produced a 4-second "generation" of 4,225
# chunks -- and, worse, a slow first pass whose work was done by a server with verification on.
export PATH="/usr/bin:/bin:/c/WINDOWS/system32:/c/WINDOWS:/mingw64/bin"
T=/c/Users/sebas/AppData/Local/Temp/claude/S--claude-code/17c2c776-b625-4e69-842a-13b0a1140f25/scratchpad/amarena-test
REPO=/s/claude_code/c2me/c2me-forge-1201
JAVA="/c/Program Files/Eclipse Adoptium/jdk-21.0.12.8-hotspot/bin/java.exe"
PS="/c/Windows/System32/WindowsPowerShell/v1.0/powershell.exe"
PY=/c/WINDOWS/py
export RCON_PORT=25585 RCON_PASSWORD=dev
CENTER_X=${CENTER_X:-4096}
CENTER_Z=${CENTER_Z:-4096}
RADIUS=${RADIUS:-512}
ARGS=${ARGS:-jvm_20.txt}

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

load_sample() {
  "$PS" -NoProfile -Command "\$a = Get-Process | Where-Object { \$_.CPU -gt 0 } | Select-Object Id, Name, @{n='c';e={\$_.CPU}}; Start-Sleep -Seconds 5; \$b = Get-Process | Select-Object Id, Name, @{n='c';e={\$_.CPU}}; \$r = foreach (\$p in \$b) { \$o = \$a | Where-Object Id -eq \$p.Id; if (\$o) { [pscustomobject]@{ N=\$p.Name; Id=\$p.Id; C=[math]::Round((\$p.c - \$o.c)/5,2) } } }; (\$r | Where-Object C -gt 0.3 | Sort-Object C -Descending | Select-Object -First 4 | ForEach-Object { '{0}/{1}={2}' -f \$_.N, \$_.Id, \$_.C }) -join ' '"
}

pass() {
  local label="$1"
  echo "== $label"

  stop_all || { echo "   could not stop the running server; aborting"; return 1; }
  # The harness owns the world name. Leaving it to whatever server.properties happened to say
  # is how a pass once "generated" 4,225 chunks in one second: the server was writing to a
  # world that already held them, while the directory being deleted was a different one.
  sed -i 's/^level-name=.*/level-name=w_gu/' "$T/server.properties"
  rm -rf "$T/w_gu"
  if [ -d "$T/w_gu" ]; then echo "   world would not delete; aborting"; return 1; fi

  ( cd "$T" && "$JAVA" @$ARGS @win_args_lwjgl.txt nogui > "$T/ab_$label.log" 2>&1 & )
  for i in $(seq 1 90); do
    sleep 3
    grep -qE 'For help, type "help"' "$T/ab_$label.log" 2>/dev/null && break
  done
  if ! grep -qE 'For help, type' "$T/ab_$label.log"; then
    echo "   BOOT FAILED"; tail -3 "$T/ab_$label.log" | cut -c1-160; return 1
  fi
  echo "   server pid $(server_pids)"

  sleep 4
  ( cd "$REPO" && $PY tools/rcon.py "chunky world minecraft:overworld" \
      "chunky center $CENTER_X $CENTER_Z" "chunky shape square" "chunky radius $RADIUS" >/dev/null )
  local lines; lines=$(wc -l < "$T/ab_$label.log")
  local start; start=$(date +%s.%N)
  ( cd "$REPO" && $PY tools/rcon.py "chunky start" >/dev/null )
  local load=""
  local died=0
  for i in $(seq 1 200); do
    sleep 2
    if [ -z "$load" ] && [ "$i" -ge 6 ]; then load=$(load_sample); fi
    tail -n +$lines "$T/ab_$label.log" | grep -q 'Task finished for' && break
    if [ -z "$(server_pids | tr -d ' ')" ]; then died=1; break; fi
  done
  local end; end=$(date +%s.%N)
  if [ "$died" = 1 ]; then
    echo "   SERVER DIED mid-generation -- pass void"
    grep -E 'Description:|^java\.lang|^\s+Failure message' "$T/ab_$label.log" | tail -3 | cut -c1-160
    ls -t "$T"/crash-reports/*.txt 2>/dev/null | head -1
    return 1
  fi

  echo "   wall $($PY -c "print(round($end-$start,1))") s   load during: $load"
  tail -n +$lines "$T/ab_$label.log" | grep -E 'Task finished' | tail -1 \
      | sed -E 's/.*\[Chunky\] //' | cut -c1-110
  echo "   region files written: $(ls "$T/w_gu/region" 2>/dev/null | wc -l)"
  grep -E 'grids on GPU' "$T/ab_$label.log" | tail -1 | sed -E 's/.*\]: /   /' | cut -c1-230
  grep -E 'block fill: ' "$T/ab_$label.log" | tail -1 | sed -E 's/.*block fill:/   block fill:/' | cut -c1-230
  stop_all || echo "   (server did not stop cleanly)"
}

pass "$1"
