#!/usr/bin/env bash
# Starts a real Paper server (flat world) with the freshly built AI.jar and checks it: the factions load, bots
# spawn, each faction's bot wins a test fight (/ai spar) against a husk in iron armour, and bots find their way
# through an obstacle course (/ai course) to a husk standing still behind walls, a fence and two steps.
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
  sleep 5
  i=0
  for f in law royal_army null cindercrest clown_army soul_keepers; do
    cmd "ai spar $f $((i * 48)) -60 0"
    i=$((i + 1))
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
  # the obstacle course: a fence across the way, then a pen walled in 5 high with one 1x2 gap on the far side
  # of the wall from the bot, and inside it two 1-block steps up to the husk's platform
  i=0
  for f in law royal_army null; do
    X=$((i * 48)); Z=200
    cmd "forceload add $((X - 16)) $((Z - 16)) $((X + 32)) $((Z + 16))"
    i=$((i + 1))
  done
  sleep 5
  i=0
  for f in law royal_army null; do
    X=$((i * 48)); Z=200
    cmd "fill $((X + 2)) -60 $((Z - 5)) $((X + 2)) -60 $((Z + 5)) oak_fence"
    cmd "fill $((X + 4)) -60 $((Z - 6)) $((X + 4)) -56 $((Z + 6)) stone"
    cmd "fill $((X + 18)) -60 $((Z - 6)) $((X + 18)) -56 $((Z + 6)) stone"
    cmd "fill $((X + 4)) -60 $((Z - 6)) $((X + 18)) -56 $((Z - 6)) stone"
    cmd "fill $((X + 4)) -60 $((Z + 6)) $((X + 18)) -56 $((Z + 6)) stone"
    cmd "fill $((X + 4)) -60 $((Z + 4)) $((X + 4)) -59 $((Z + 4)) air"
    cmd "fill $((X + 9)) -60 $((Z - 5)) $((X + 9)) -60 $((Z + 5)) stone"
    cmd "fill $((X + 10)) -60 $((Z - 5)) $((X + 17)) -59 $((Z + 5)) stone"
    i=$((i + 1))
  done
  sleep 2
  i=0
  for f in law royal_army null; do
    X=$((i * 48)); Z=200
    cmd "ai course $f $X.5 -60 $Z.5 $((X + 14)).5 -58 $Z.5"
    i=$((i + 1))
  done
  for f in law royal_army null; do
    if wait_for "Course $f: " 90; then
      line=$(grep -o "Course $f: .*" "$LOG" | tail -1)
      echo "::notice::$line"
      echo "$line" | grep -q "won" || fail "the $f bot didn't get through the obstacle course: $line"
    else
      fail "no result of the $f obstacle course"
    fi
  done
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
