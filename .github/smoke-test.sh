#!/usr/bin/env bash
# Starts a real Paper server (flat world) with the freshly built AI.jar and checks it: the factions load, bots
# spawn, each faction's bot wins a test fight (/ai spar) against a husk in iron armour, a skill-1.0 bot beats a
# skill-0.6 bot with the same gear in most duels (/ai duel), and bots find their way through an obstacle course
# (/ai course) to a husk standing still behind walls, a fence and two steps, the top players' techniques work
# (/ai move: mace smash, spear, towering, potions, water clutch, dodging arrows, totem), and three bots work as a team
# (/ai drill): they spread round a buffed husk and kill it faster than one bot does. Golden apples (/ai eat): a bite
# cut short (another item, knockback, a pearl, a body the server doesn't tick) uses no apple, a finished one gives
# its effects. Also the data files (a broken
# one is kept aside, scores and learnt tactics survive a restart), /ai reload (a broken config.yml is refused, bots
# stay) and player lookups that don't block.
set -euo pipefail

MC_VERSION="${MC_VERSION:-26.3}"
JAR="$PWD/target/AI.jar"
ROOT="$PWD/target/smoke"
SRC="$PWD"
rm -rf "$ROOT"
mkdir -p "$ROOT/plugins"
cp "$JAR" "$ROOT/plugins/"
URL=$(curl -fsSL "https://fill.papermc.io/v3/projects/paper/versions/$MC_VERSION/builds/latest" \
        | jq -r '.downloads."server:default".url // empty')
[ -n "$URL" ] || { echo "::error::No Paper build found for $MC_VERSION"; exit 1; }
curl -fsSL -o "$ROOT/paper.jar" "$URL"

# a reputation to keep, and a broken profiles.yml that must be kept aside, not overwritten
mkdir -p "$ROOT/plugins/AI"
printf '00000000-0000-0000-0000-000000000001:\n  law: -50.0\n' > "$ROOT/plugins/AI/reputation.yml"
printf 'x: [unclosed\n\tbroken: : :\n' > "$ROOT/plugins/AI/profiles.yml"
# learnt tactics to keep (one belief of the law about that player) and one that makes no sense (more score than windows)
printf 'law:\n  00000000-0000-0000-0000-000000000001:\n    axe: [2.0, 1.5, 1.25]\n    melee: [1.0, 2.0, 0.5]\n' \
  > "$ROOT/plugins/AI/tactics.yml"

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
  grep -q "Couldn't read profiles.yml" "$LOG" || fail "the broken profiles.yml wasn't reported"
  ls plugins/AI/profiles.yml.broken-* >/dev/null 2>&1 || fail "the broken profiles.yml wasn't kept aside"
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
    cmd "forceload add $((x - 32)) 48 $((x + 32)) 144"  # room to chase, back off and pearl in ticking chunks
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
    [ "$(grep -c '\[AI\] Duel law 1.00 vs 0.60: .* won in ' "$LOG")" -ge "$DUELS" ] && break
    sleep 1
  done
  grep -o '\[AI\] Duel law .* won in .*' "$LOG" | while read -r line; do echo "::notice::$line"; done || true
  strong=$(grep -c '\[AI\] Duel law 1.00 vs 0.60: 1.00 won' "$LOG" || true)
  weak=$(grep -c '\[AI\] Duel law 1.00 vs 0.60: 0.60 won' "$LOG" || true)
  echo "::notice::skill 1.0 won $strong of $DUELS duels, skill 0.6 won $weak"
  [ "$strong" -ge $((DUELS * 2 / 3)) ] && [ "$strong" -gt "$weak" ] \
    || fail "skill doesn't matter enough: skill 1.0 won $strong of $DUELS duels against 0.6 (0.6 won $weak)"
  # every golden apple a bot finished eating gave it its effects (the server finishes eating, as a player's)
  if grep -oE 'apples [0-9]+/[0-9]+( [0-9]+/[0-9]+)?' "$LOG" | grep -oE '[0-9]+/[0-9]+' | awk -F/ '$1 != $2 {bad=1} END {exit !bad}'; then
    fail "a golden apple was eaten without its effects"
  fi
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
  filled=$(grep -c 'Successfully filled' "$LOG" || true)
  [ "$filled" -ge 24 ] || fail "the obstacle courses weren't built ($filled of 24 fills)"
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
  # the top players' techniques (/ai move hands out the kit), side by side a row further: a mace smash after a wind
  # charge (the smash bonus counted as the game does), the spear, towering up to a husk on a 6-block pillar (and the
  # tower taken down after), splash potions, the water clutch off a 20-block pillar, arrows sidestepped, a totem
  MOVES="smash:null spear:null tower:law potions:law clutch:null dodge:null totem:null"
  i=0
  for m in $MOVES; do
    X=$((i * 48)); Z=300
    cmd "forceload add $((X - 16)) $((Z - 16)) $((X + 32)) $((Z + 16))"
    i=$((i + 1))
  done
  sleep 5
  i=0
  for m in $MOVES; do
    cmd "ai move ${m%%:*} ${m##*:} $((i * 48)).5 -60 300.5"
    i=$((i + 1))
  done
  move_line() {  # the logged result of a move, e.g. "Smash null: ..."
    local label="$1"
    if wait_for "$label: " 120; then
      grep -o "$label: .*" "$LOG" | tail -1
    fi
    return 0
  }
  num() { echo "$1" | grep -oE "$2 [0-9.]+" | grep -oE '[0-9.]+$' | head -1; }
  line=$(move_line "Smash null"); echo "::notice::$line"
  best=$(num "$line" best || true)
  [ -n "$best" ] && awk -v b="$best" 'BEGIN {exit !(b >= 15)}' \
    || fail "no mace smash of 15 or more after a wind charge: $line"
  line=$(move_line "Spear null"); echo "::notice::$line"
  echo "$line" | grep -q ": won" || fail "the spear bot didn't win: $line"
  [ "$(( $(num "$line" 'spear charges' || echo 0) + $(num "$line" 'jabs' || echo 0) ))" -ge 1 ] \
    || fail "the spear was never used: $line"
  line=$(move_line "Tower law"); echo "::notice::$line"
  echo "$line" | grep -q ": won" || fail "the bot didn't get the husk on the pillar: $line"
  [ "$(num "$line" towered || echo 0)" -ge 2 ] || fail "the bot didn't tower up: $line"
  [ "$(num "$line" left || echo 1)" = 0 ] || fail "the tower wasn't taken down: $line"
  line=$(move_line "Potions law"); echo "::notice::$line"
  [ "$(num "$line" potions || echo 0)" -ge 1 ] || fail "no splash potion thrown: $line"
  line=$(move_line "Clutch null"); echo "::notice::$line"
  [ "$(num "$line" clutches || echo 0)" = 1 ] || fail "no water clutch: $line"
  awk -v h="$(num "$line" health || echo 0)" -v f="$(num "$line" fell || echo 0)" 'BEGIN {exit !(h >= 19.5 && f >= 19)}' \
    || fail "the water clutch didn't save it from the 20-block fall: $line"
  [ "$(num "$line" left || echo 1)" = 0 ] || fail "the water wasn't picked up again: $line"
  line=$(move_line "Dodge null"); echo "::notice::$line"
  [ -n "$line" ] && [ "$(num "$line" hit || echo 6)" -le 2 ] || fail "arrows weren't sidestepped: $line"
  line=$(move_line "Totem null"); echo "::notice::$line"
  echo "$line" | grep -q ": alive" && [ "$(num "$line" totems || echo 0)" = 1 ] \
    || fail "the totem of undying didn't save the bot: $line"
  # golden apples under fire (/ai eat): one bite left alone, the others disturbed - another item in hand, the use
  # cleared, a totem into the off hand, knockback, a pearl landing, a whole bite where the server doesn't tick the
  # body (a loaded chunk next to the force-loaded ones). As a player's, hits and pearls don't stop a bite; a bite cut
  # short uses no apple; a finished one gives its effects.
  cmd "forceload add -16 484 16 516"
  sleep 3
  cmd "ai eat law 0.5 -60 500.5"
  if wait_for "Eat law: " 60; then
    line=$(grep -o "Eat law: .*" "$LOG" | tail -1)
    echo "::notice::$line"
    for want in "still eaten" "switch kept" "cleared kept" "totem eaten" "knockback eaten" "pearl eaten" "frozen kept"; do
      echo "$line" | grep -q "$want" || fail "golden apples: no $want ($line)"
    done
    echo "$line" | grep -qE 'wrong|untested|died' && fail "golden apples: a bite went wrong ($line)"
    read -r good eaten <<< "$(echo "$line" | grep -oE 'apples [0-9]+/[0-9]+' | grep -oE '[0-9]+' | xargs || true)"
    [ "${good:-x}" = "${eaten:-y}" ] || fail "golden apples: eaten without their effects ($line)"
    [ "$(num "$line" left || echo x)" = "$((7 - ${eaten:-0}))" ] || fail "golden apples: a bite cut short used an apple ($line)"
  else
    fail "no result of the golden apples (/ai eat)"
  fi
  # teamwork (/ai drill): three law bots against a buffed husk (iron, 60 health, Strength), and one alone against
  # another; six drills side by side. The three must spread round their husk (the widest angle between two of
  # them, seen from the husk: median 90 degrees or more, on average) and kill it faster than one bot alone does.
  DRILLS=6
  for i in $(seq 0 $((DRILLS - 1))); do
    X=$((i * 48)); Z=400
    cmd "forceload add $((X - 16)) $((Z - 16)) $((X + 32)) $((Z + 48))"
  done
  sleep 5
  for i in $(seq 0 $((DRILLS - 1))); do cmd "ai drill law $((i * 48)).5 -60 400.5"; done
  for _ in $(seq 1 90); do
    [ "$(grep -c '\[AI\] Drill law: ' "$LOG")" -ge "$DRILLS" ] && break
    sleep 1
  done
  drills=$(grep '\[AI\] Drill law: ' "$LOG" | grep -o 'Drill law: .*' || true)
  echo "$drills" | while read -r line; do echo "::notice::$line"; done
  [ "$(echo "$drills" | grep -c 'squad won')" -ge "$DRILLS" ] || fail "the squads didn't all win their drills: $drills"
  # a fight that wasn't won counts as the whole 1200 ticks
  read -r squadTicks soloTicks spreadSum <<< "$(echo "$drills" | awk '
    { sq = $0; so = $0; sp = $0
      sub(/.*squad /, "", sq); split(sq, a, " "); s += (a[1] == "won" ? a[3] : 1200)
      sub(/.*solo /, "", so); split(so, b, " "); o += (b[1] == "won" ? b[3] : 1200)
      sub(/.*spread median /, "", sp); split(sp, c, " "); m += c[1] }
    END { print s + 0, o + 0, m + 0 }')"
  echo "::notice::drills: the squads took $squadTicks ticks, single bots $soloTicks; spread median $((spreadSum / DRILLS)) degrees on average"
  [ "$squadTicks" -lt "$soloTicks" ] || fail "three bots weren't faster than one: $squadTicks ticks against $soloTicks"
  [ "$spreadSum" -ge $((90 * DRILLS)) ] || fail "the squads didn't spread round the husk: median $((spreadSum / DRILLS)) degrees on average"
  # a bot of each faction; a broken config.yml is refused, a good one reloaded, and the bots stay
  for f in law null soul_keepers; do cmd "ai spawn $f 0 -60 0"; done
  sleep 3
  cp plugins/AI/config.yml config.yml.good
  printf '\tbroken: [\n' >> plugins/AI/config.yml
  cmd "ai reload"
  wait_for 'Reload refused, config.yml is broken' 20 || fail "/ai reload took a broken config.yml"
  cp config.yml.good plugins/AI/config.yml
  cmd "ai reload"
  wait_for 'Reloaded: 6 factions' 20 || fail "/ai reload didn't reload the six factions"
  cmd "ai list"
  wait_for 'Bots: ' 20 || fail "/ai list didn't answer"
  bots=$(grep -oE 'Bots: [0-9]+' "$LOG" | tail -1)
  echo "$bots"
  [ "$bots" = "Bots: 3" ] || fail "expected the 3 bots to stay after /ai reload, got $bots"
  # an unknown player: an answer, no lookup at Mojang, no error
  cmd "ai rep NobodyHere"
  wait_for 'No player called NobodyHere has played here' 20 || fail "/ai rep of an unknown player didn't answer"
  # bots look like players: gamer tags (never a well-known player's name), no faction line under the name, the
  # faction only in /ai list; then 20 s of peace (wandering, looking around, switching items) without an error
  for _ in $(seq 1 12); do cmd "ai spawn law 8 -60 8"; done
  sleep 20
  cmd "ai list"
  sleep 3
  line=$(grep -oE 'Bots: [0-9]+, [0-9]+ with a faction line' "$LOG" | tail -1 || true)
  echo "::notice::$line"
  [ "$(echo "$line" | grep -oE '[0-9]+ with' | grep -oE '[0-9]+')" = 0 ] || fail "a bot shows its faction under its name: $line"
  grep -q '\[The LAW\]' "$LOG" || fail "/ai list doesn't show the bots' faction"
  names=$(grep -oE 'Spawned [^ ]+ \(' "$LOG" | sed -E 's/^Spawned (.+) \($/\1/' | sort -u || true)
  echo "::notice::bot names: $(echo $names)"
  [ "$(echo "$names" | wc -w)" -ge 10 ] || fail "too few bot names to check: $names"
  core() { local s="${1,,}"; [[ ${#s} -gt 4 && $s == xx*xx ]] && s="${s:2:${#s}-4}"; echo "${s//[0-9_]/}"; }
  for n in $names; do
    [[ $n =~ ^[A-Za-z0-9_]{3,16}$ ]] || fail "$n isn't a player-like name"
    nc=$(core "$n")
    while read -r b; do
      [[ -z $b || $b == \#* ]] && continue
      bc=$(core "$b")
      if [[ ${n,,} == "${b,,}" || $nc == "$bc" || ( ${#bc} -ge 5 && $nc == *"$bc"* ) ]]; then
        fail "$n is (like) the name of a real player: $b"
      fi
    done < "$SRC/src/main/resources/blocked-names.txt"
  done
else
  fail "the server didn't start"
fi
cmd "stop"
for _ in $(seq 1 60); do kill -0 "$PID" 2>/dev/null || break; sleep 1; done
kill -9 "$PID" 2>/dev/null || true

# the data files: written whole on the way down, the old score still there (recovering towards 0), no leftovers
grep -qE '^  law: -(4[0-9]|50)\.[0-9]' plugins/AI/reputation.yml \
  || fail "the saved reputation didn't survive: $(cat plugins/AI/reputation.yml)"
grep -q '00000000-0000-0000-0000-000000000001' plugins/AI/reputation.yml || fail "reputation.yml lost the player"
[ -f plugins/AI/profiles.yml ] || fail "profiles.yml wasn't written on shutdown"
grep -q '1\.25' plugins/AI/tactics.yml || fail "the saved tactics didn't survive: $(cat plugins/AI/tactics.yml)"
grep -q 'melee' plugins/AI/tactics.yml && fail "a nonsense tactic belief was kept: $(cat plugins/AI/tactics.yml)"
ls plugins/AI/*.tmp >/dev/null 2>&1 && fail "a temporary data file was left behind"

# the expected complaints about the broken files above aren't errors
if grep -nE 'Exception|Error' "$LOG" | grep -v "Couldn't read profiles.yml\|Reload refused\|config.yml is broken" \
    | grep -iE 'cz\.ai|\[AI\]' ; then
  fail "errors from the plugin in the log"
fi
grep -n '\[AI\]' "$LOG" | head -60 || true
if [ "$FAILED" = 1 ]; then
  tail -200 "$LOG"
  exit 1
fi
echo "Smoke test passed"
