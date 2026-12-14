#!/usr/bin/env bash
# Starts a real Paper server (flat world) with the freshly built AI.jar and checks it: the factions load, bots
# spawn, each faction's bot wins a test fight (/ai spar) against a husk in iron armour, and a skill-1.0 bot beats a
# skill-0.6 bot with the same gear in most duels (/ai duel).
set -euo pipefail

MC_VERSION="${MC_VERSION:-26.3}"
JAR="$PWD/target/AI.jar"
ROOT="$PWD/target/smoke"
rm -rf "$ROOT"
mkdir -p "$ROOT/plugins"
cp "$JAR" "$ROOT/plugins/"
URL=$(curl -fsSL "https://fill.papermc.io/v3/projects/paper/versions/$MC_VERSION/builds/latest" \
        | jq -r '.downloads."server:default".url // empty')
[ -n "$URL" ] || { echo "::error::No Paper build found for $MC_VERSION"; exit 1; }
curl -fsSL -o "$ROOT/paper.jar" "$URL"

cd "$ROOT"
echo "eula=true" > eula.txt
cat > server.properties <<'P'
view-distance=4
simulation-distance=4
spawn-protection=0
online-mode=false
server-port=25598
level-type=minecraft\:flat
difficulty=normal
P
LOG="$ROOT/console.log"
mkfifo console.in
java -Xms1G -Xmx2G -jar paper.jar --nogui < console.in >> "$LOG" 2>&1 &
PID=$!
exec 3> console.in
FAILED=0
fail() { echo "::error::$1"; FAILED=1; }
wait_for() {
  for _ in $(seq 1 "$2"); do
    grep -q -- "$1" "$LOG" && return 0
    kill -0 "$PID" 2>/dev/null || return 1
    sleep 1
  done
  return 1
}
cmd() { echo "$1" >&3; }

if wait_for 'Done (' 600; then
  grep -q 'Factions: law (3), royal_army (3), null (3), cindercrest (3), clown_army (3), soul_keepers (3)' "$LOG" \
    || fail "the factions didn't all load"
  # every faction's bot against a husk, side by side
  i=0
  for f in law royal_army null cindercrest clown_army soul_keepers; do
    x=$((i * 48))
    cmd "forceload add $((x - 16)) -16 $((x + 16)) 16"
    i=$((i + 1))
  done
  # skill matters: duels of two LAW bots (the same gear), skill 1.0 (NULL, Soul Keepers, Clown Army) against 0.6
  # (the Royal Army), side by side a row further
  DUELS=6
  for i in $(seq 0 $((DUELS - 1))); do
    x=$((i * 48))
    cmd "forceload add $((x - 16)) 80 $((x + 16)) 112"
  done
  sleep 5
  i=0
  for f in law royal_army null cindercrest clown_army soul_keepers; do
    cmd "ai spar $f $((i * 48)) -60 0"
    i=$((i + 1))
  done
  for i in $(seq 0 $((DUELS - 1))); do
    cmd "ai duel law 1.0 0.6 $((i * 48)) -60 96"
  done
  for f in law royal_army null cindercrest clown_army soul_keepers; do
    if wait_for "Spar $f: " 90; then
      line=$(grep -o "Spar $f: .*" "$LOG" | tail -1)
      echo "::notice::$line"
      echo "$line" | grep -q "won" || fail "the $f bot didn't win its test fight: $line"
      moved=$(echo "$line" | grep -oE 'moved [0-9.]+' | grep -oE '[0-9.]+$')
      hits=$(echo "$line" | grep -oE 'hits [0-9]+' | grep -oE '[0-9]+$')
      [ "${hits:-0}" -ge 1 ] || fail "the $f bot never hit ($line)"
    else
      fail "no result of the $f test fight"
    fi
  done
  for _ in $(seq 1 200); do
    [ "$(grep -c 'Duel law 1.00 vs 0.60: ' "$LOG")" -ge "$DUELS" ] && break
    sleep 1
  done
  grep -o 'Duel law .*' "$LOG" | while read -r line; do echo "::notice::$line"; done || true
  strong=$(grep -c 'Duel law 1.00 vs 0.60: 1.00 won' "$LOG" || true)
  weak=$(grep -c 'Duel law 1.00 vs 0.60: 0.60 won' "$LOG" || true)
  echo "::notice::skill 1.0 won $strong of $DUELS duels, skill 0.6 won $weak"
  [ "$strong" -ge $((DUELS * 2 / 3)) ] && [ "$strong" -gt "$weak" ] \
    || fail "skill doesn't matter enough: skill 1.0 won $strong of $DUELS duels against 0.6 (0.6 won $weak)"
  # every golden apple a bot started eating gave it its effects (the server finishes eating, as a player's)
  if grep -oE 'apples [0-9]+/[0-9]+( [0-9]+/[0-9]+)?' "$LOG" | grep -oE '[0-9]+/[0-9]+' | awk -F/ '$1 != $2 {bad=1} END {exit !bad}'; then
    fail "a golden apple was eaten without its effects"
  fi
  # a bot of each faction, then the list
  for f in law null soul_keepers; do cmd "ai spawn $f 0 -60 0"; done
  sleep 3
  cmd "ai list"
  wait_for 'Bots: ' 20 || fail "/ai list didn't answer"
  grep -oE 'Bots: [0-9]+' "$LOG" | tail -1
else
  fail "the server didn't start"
fi
cmd "stop"
for _ in $(seq 1 60); do kill -0 "$PID" 2>/dev/null || break; sleep 1; done
kill -9 "$PID" 2>/dev/null || true

if grep -nE 'Exception|Error' "$LOG" | grep -iE 'cz\.ai|\[AI\]' ; then
  fail "errors from the plugin in the log"
fi
grep -n '\[AI\]' "$LOG" | head -60 || true
if [ "$FAILED" = 1 ]; then
  tail -200 "$LOG"
  exit 1
fi
echo "Smoke test passed"
