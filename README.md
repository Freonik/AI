# AI

Player-like PvP bots for Paper 26.3, in factions. Each faction keeps a few bots near the players in its territory.
A bot leaves a player alone unless the player is hostile to its faction - its reputation of them dropped too low
(hitting a bot first, cheesing it, killing its bots over and over, insulting it in chat), they attacked that bot,
or the faction is always hostile. Every bot learns how each player fights, and all bots share it.

| Faction | Territory | Style |
|---|---|---|
| The LAW | overworld 0-10 000 | sword and shield, axe, crossbow; also hunts criminals |
| Royal Army | overworld 10 000-100 000 | bows, iron and chain |
| NULL | overworld from 100 000 (the Far Lands on) | one of the three best: netherite, the sharpest fighters |
| Cindercrest | nether | netherite, fire aspect, flame bow |
| Clown Army | nether | one of the three best: netherite, chaos - axes, crossbow volleys, TNT |
| Soul Keepers | Underworld (nether below y 0) | one of the three best: netherite; always hostile, their hits slow and wither |

Distances are Realmshift's rings (circles up to 24 500 blocks, squares beyond).

## How they fight

Full-charge hits, jump crits, sprint knockback with w-taps, strafing, a shield raised against charged swings and
drawn bows, an axe against raised shields, bows and crossbows with lead, golden apples when low, pearls after
runners. Their hits follow a player's rules: the weapon's own attack damage and speed, the attack charge, sharpness /
smite / bane / impaling, crits only while falling and not sprinting, sprint knockback, the target's invulnerability
ticks, a crosshair that has to be on the target; an axe disables a shield the vanilla way, and knockback throws the
bots back like players.

- `skill` (0-1) sets how sharp a faction's bots are: reaction time (2 ticks at 1.0, 5 at 0.6), aim error, how often
  they go for crits and how well they time them, how late they click after a full charge, how often they block. NULL, Soul Keepers and the Clown Army (1.0)
  are hard; the Royal Army (0.6) is beatable.
- `reach` is their melee reach in blocks, eyes to hitbox: 2.8 by default, a bit less than a player's 3.0.

The top players' techniques come on top, each only as good as the skill: sidestepping arrows and rushing a player
who eats or draws a bow (from the skill alone), and with optional gear (off for every faction until `config.yml`
gives it - `mace` with `wind-charges`, `spear`, `water-bucket`, `blocks`, `healing-potions`, `strength-potions`,
`totems`): the wind charge and mace smash (the smash bonus counted as the game does), the spear's charge and jab,
the water clutch after a fall (never in the nether or the Underworld), towering up to someone perched on blocks (and
taking the tower down after), splash potions of healing and strength, and a totem of undying in the off hand when low.

A faction's bots fight as a team: they go after the one target most of them are on (from up to 80 blocks on their
own land - a raid), and before going after a player who hasn't attacked them they wait 13 blocks off, each on its
side (a loose bunch from one side, a pincer from two), for each other (two, three on their land, 15 s at most) - then
go in together. The nearest fights head-on, the
others flank round to the far side, with three one with a bow or crossbow covers from a distance; they keep out of
each other's way, and a hurt one with apples steps out to eat while another steps in.

## How they learn

Every fight adds to the player's profile: crits, shield use, axe use, spam-clicking, bow and pearl use, running off
hurt, strafing direction, the distance they keep. The bots read it: an axe as the main weapon against shield users,
the shield up more against crit players, strafing against their strafe, pearls sooner after runners, a bit more
distance against spam-clickers. `/ai profile <player>` shows what they know.

## Reputation

Per player and faction, 0 neutral. First hit -40, cheese (hitting a bot from up on blocks you placed yourself,
trapping it in lava, blocks, water...) -10, killing a bot -15 and again -25 within ten minutes, an insult in chat near a bot or naming
the faction -20 (only real insults: naming a faction or plain words like "bad" don't count). At -30 or lower the faction attacks on sight; recovers 1 a minute towards 0. A player whose
reputations add up to -100 or lower is a criminal: the LAW hunts them too.

## Commands (`ai.admin`)

| Command | |
|---|---|
| `/ai list` | the bots, where they are and whom they fight |
| `/ai spawn <faction> [x y z]` | a bot here |
| `/ai spar <faction> [x y z]` | a test fight against a husk in iron armour; the result is logged |
| `/ai duel <faction> <skill1> <skill2> [x y z]` | two of the faction's bots with these skills fight each other; logged |
| `/ai move <move> <faction> x y z` | tries one technique, the kit handed out, logged: `smash`, `spear`, `tower`, `potions` (test fights against a husk), `clutch` (knocked off a 20-block pillar), `dodge` (6 arrows), `totem` |
| `/ai eat <faction> x y z` | a bot eats golden apples, each bite disturbed its own way (another item, knockback, a pearl, a totem, a chunk that doesn't tick entities); logged: a bite cut short keeps the apple |
| `/ai drill <faction> [x y z]` | three of the faction's bots against a buffed husk, one alone against another; logged |
| `/ai rep <player> [reset]` | what each faction thinks of them |
| `/ai profile <player>` | how they fight, as the bots learnt it |
| `/ai reload`, `/ai clear` | reload the config, remove all bots |

Built by GitHub Actions; each build is tested on a real Paper server and released.

All rights reserved.
