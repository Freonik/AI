package cz.ai;

import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.UUID;
import java.util.random.RandomGenerator;

/**
 * Which tactic a faction's bots use against a player, learnt from how their fights went instead of fixed thresholds.
 * A fight is cut into engagement windows (10 seconds of fighting by default). For each window a bot picks one of the
 * tactics its gear allows, and when the window ends it scores how it went: a kill 1, its own death 0, otherwise the
 * share of the damage that went the right way, {@code 0.5 + 0.5 * (dealt - taken) / max(10, dealt + taken)}.
 * <p>
 * The choice is discounted Thompson sampling: every tactic keeps a belief about its mean score (how many windows, the
 * mean and the spread of their scores); a bot draws one guess at each tactic's mean - the fewer windows and the wider
 * their spread, the wilder the guess - and goes with the highest. Each new score first shrinks all of that player's
 * counts by {@link #discount}, so old windows fade and the bots re-adapt when a player changes how they fight, and a
 * tactic left untried drifts back towards "unknown" and gets tried again. (A Beta belief, as for wins and losses,
 * would take a window's score for a coin toss and keep trying the worse tactics far too often.)
 * <p>
 * Each faction learns about each player on its own (a NULL bot's tactic says little about a Royal Army bot's), and
 * also keeps one belief over all the players it fought: the prior for a player it knows little about, worth at most
 * {@link #PRIOR_WEIGHT} windows. No Bukkit in here, so the learning can be tested without a server.
 */
final class Tactics {

    /** What a tactic turns the bot's knobs to. */
    enum Tactic {
        /** the all-round play the bots had before they learnt: also what they use against mobs and other bots */
        BALANCED("balanced", Gear.NONE, 1, 0.02, 10, false, 18),
        /** straight at them: no bow, the shield seldom up, every tick spent on hitting */
        MELEE("aggressive melee", Gear.NONE, 0.4, 0, 0, false, 18),
        /** the bow whenever they are 6 blocks or more away, backing off while drawing */
        BOW("bow kiting", Gear.RANGED, 1, 0.2, 6, false, 18),
        /** the shield up two and a half times as often against a charged swing or a drawn bow */
        SHIELD("shield-heavy", Gear.SHIELD, 2.5, 0.02, 10, false, 18),
        /** the axe as the main weapon (harder, slower hits, and their shield goes down) */
        AXE("axe pressure", Gear.AXE, 0.7, 0.02, 10, true, 18),
        /** a pearl after them from 8 blocks instead of 18: they never get away to heal */
        PEARL("pearl chase", Gear.PEARLS, 1, 0.02, 10, false, 8);

        final String label;
        final Gear needs;
        /** times the usual chance to raise the shield against a threat */
        final double block;
        /** the chance a tick to take the bow against a target at least {@link #bowFrom} blocks away */
        final double bowChance, bowFrom;
        /** the axe as the main weapon, not only against a raised shield */
        final boolean axe;
        /** a pearl after a target this far away */
        final double pearlAt;

        Tactic(String label, Gear needs, double block, double bowChance, double bowFrom, boolean axe, double pearlAt) {
            this.label = label;
            this.needs = needs;
            this.block = block;
            this.bowChance = bowChance;
            this.bowFrom = bowFrom;
            this.axe = axe;
            this.pearlAt = pearlAt;
        }
    }

    /** What a tactic can't do without. */
    enum Gear { NONE, RANGED, SHIELD, AXE, PEARLS }

    /** The prior's say in a player's beliefs, in windows. */
    static final double PRIOR_WEIGHT = 4;
    /** the spread of the made-up window every belief starts with: how much a window's score is thought to vary */
    static final double START_SPREAD = 0.25;
    /** the least spread of scores it assumes, so that it never stops trying a tactic again now and then */
    static final double MIN_SPREAD = 0.05;
    /** damage (half hearts) that a window must see before the score becomes the plain share of the damage */
    static final double DAMAGE_SCALE = 10;
    /** the key of a faction's prior among its players */
    static final String PRIOR = "prior";

    private static final Tactic[] ALL = Tactic.values();

    /** How much one window counts less with every newer one (0-1). */
    double discount = 0.95;
    /** Ticks of fighting in one engagement window. */
    int window = 200;

    /** One player's beliefs (or a faction's prior): per tactic the windows, and the sum of their scores and squares. */
    static final class Belief {
        final double[] windows = new double[ALL.length], sum = new double[ALL.length], squares = new double[ALL.length];
        /** the tactic picked last against them (not saved) */
        Tactic last;

        private void add(Tactic t, double score, double discount) {
            for (int i = 0; i < ALL.length; i++) {
                windows[i] *= discount;
                sum[i] *= discount;
                squares[i] *= discount;
            }
            windows[t.ordinal()] += 1;
            sum[t.ordinal()] += score;
            squares[t.ordinal()] += score * score;
        }
    }

    /** faction id -> player id (or {@link #PRIOR}) -> beliefs */
    private final Map<String, Map<String, Belief>> beliefs = new HashMap<>();

    /** The tactics that gear allows. */
    static Set<Tactic> usable(boolean ranged, boolean shield, boolean axe, boolean pearls) {
        EnumSet<Tactic> s = EnumSet.noneOf(Tactic.class);
        for (Tactic t : ALL) {
            boolean ok = switch (t.needs) {
                case NONE -> true;
                case RANGED -> ranged;
                case SHIELD -> shield;
                case AXE -> axe;
                case PEARLS -> pearls;
            };
            if (ok) {
                s.add(t);
            }
        }
        return s;
    }

    Belief belief(String faction, String player) {
        return beliefs.computeIfAbsent(faction, k -> new HashMap<>()).computeIfAbsent(player, k -> new Belief());
    }

    /**
     * What the faction believes about the tactic against the player, the prior included: {windows, mean score, the
     * spread of the scores}. One made-up window of 0.5, spread {@link #START_SPREAD}, starts every belief.
     */
    double[] posterior(String faction, String player, Tactic t) {
        Belief prior = belief(faction, PRIOR), mine = belief(faction, player);
        int i = t.ordinal();
        double w = prior.windows[i] <= 0 ? 0 : Math.min(PRIOR_WEIGHT, prior.windows[i]) / prior.windows[i];
        double n = 1 + w * prior.windows[i] + mine.windows[i];
        double mean = (0.5 + w * prior.sum[i] + mine.sum[i]) / n;
        double var = (0.25 + START_SPREAD * START_SPREAD + w * prior.squares[i] + mine.squares[i]) / n - mean * mean;
        return new double[]{n, mean, Math.sqrt(Math.max(MIN_SPREAD * MIN_SPREAD, var))};
    }

    /** The expected score of the tactic against the player, 0-1. */
    double expected(String faction, String player, Tactic t) {
        return posterior(faction, player, t)[1];
    }

    /**
     * Thompson sampling: for each usable tactic one guess at its mean score, from a normal around the mean seen with
     * the spread of the scores over the square root of the windows; the highest guess wins.
     */
    Tactic choose(String faction, String player, Set<Tactic> usable, RandomGenerator r) {
        Tactic best = Tactic.BALANCED;
        double top = Double.NEGATIVE_INFINITY;
        for (Tactic t : usable) {
            double[] p = posterior(faction, player, t);
            double draw = p[1] + r.nextGaussian() * p[2] / Math.sqrt(p[0]);
            if (draw > top) {
                top = draw;
                best = t;
            }
        }
        belief(faction, player).last = best;
        return best;
    }

    /** How a window with the tactic went (0-1): the player's beliefs and the faction's prior both learn it. */
    void reward(String faction, String player, Tactic t, double score) {
        double s = Math.max(0, Math.min(1, score));
        belief(faction, player).add(t, s, discount);
        belief(faction, PRIOR).add(t, s, discount);
    }

    /** A window's score from what happened in it. */
    static double score(double dealt, double taken, boolean won, boolean lost) {
        if (won != lost) {
            return won ? 1 : 0;
        }
        return 0.5 + 0.5 * (dealt - taken) / Math.max(DAMAGE_SCALE, dealt + taken);
    }

    // ------------------------------------------------------------------ one bot's windows

    /** A bot's side of it: which tactic it uses now, and the window it is scoring. */
    Plan plan(String faction, Set<Tactic> usable) {
        return new Plan(faction, usable);
    }

    /** One bot's engagement windows: the tactic it uses now and what happened since it picked it. */
    final class Plan {
        private final String faction;
        private final Set<Tactic> usable;
        /** the player of the open window, or null if none is open */
        private String player;
        private Tactic tactic = Tactic.BALANCED;
        private int ticks;
        private double dealt, taken, mine, theirs;

        private Plan(String faction, Set<Tactic> usable) {
            this.faction = faction;
            this.usable = usable;
        }

        /**
         * A tick of fighting: its own health and the target's (absorption included) so far. A new player or a full
         * window closes the open window and opens the next one with a fresh choice. Against mobs and bots (no
         * player) it plays {@link Tactic#BALANCED} and learns nothing.
         */
        Tactic tick(UUID target, double myHealth, double theirHealth, RandomGenerator r) {
            if (target == null) {
                close(false, false);
                return Tactic.BALANCED;
            }
            String id = target.toString();
            if (!id.equals(player) || ticks >= window) {
                boolean same = id.equals(player);  // the next window of the same fight goes on from the last tick
                close(false, false);
                player = id;
                tactic = choose(faction, id, usable, r);
                if (!same) {
                    mine = myHealth;
                    theirs = theirHealth;
                }
            }
            ticks++;
            taken += Math.max(0, mine - myHealth);  // only what was lost: healing isn't damage dealt back
            dealt += Math.max(0, theirs - theirHealth);
            mine = myHealth;
            theirs = theirHealth;
            return tactic;
        }

        /**
         * The fight with the window's player ends (or the bot is gone): the window is scored, if anything happened in
         * it. Nothing happens if no window is open.
         */
        void close(boolean won, boolean lost) {
            if (player == null) {
                return;
            }
            if (won || lost || dealt + taken > 0) {
                reward(faction, player, tactic, score(dealt, taken, won, lost));
            }
            player = null;
            ticks = 0;
            dealt = 0;
            taken = 0;
        }
    }

    // ------------------------------------------------------------------ for /ai profile and the data file

    /**
     * What the faction learnt about the player, for /ai profile: the tactic picked last and every tactic tried so far
     * with its expected score and how many windows that rests on (prior included). Null if nothing yet.
     */
    String summary(String faction, UUID player) {
        Map<String, Belief> of = beliefs.get(faction);
        Belief b = of == null ? null : of.get(player.toString());
        if (b == null) {
            return null;
        }
        Belief prior = of.get(PRIOR);
        StringJoiner tried = new StringJoiner(", ");
        Tactic best = null;
        for (Tactic t : ALL) {
            int i = t.ordinal();
            double n = b.windows[i] + (prior == null ? 0 : Math.min(PRIOR_WEIGHT, prior.windows[i]));
            if (n < 0.05) {
                continue;
            }
            double e = expected(faction, player.toString(), t);
            if (best == null || e > expected(faction, player.toString(), best)) {
                best = t;
            }
            tried.add(String.format(Locale.ROOT, "%s %.0f%% (%.1f)", t.label, e * 100, n));
        }
        if (best == null) {
            return null;
        }
        return (b.last == null ? "" : "picked " + b.last.label + ", ") + "best " + best.label + " - " + tried;
    }

    /** Every learnt belief, as {faction, player, tactic name} -> {windows, sum, squares}, for saving. */
    Map<String[], double[]> export() {
        Map<String[], double[]> out = new LinkedHashMap<>();
        beliefs.forEach((faction, players) -> players.forEach((player, b) -> {
            for (Tactic t : ALL) {
                int i = t.ordinal();
                if (b.windows[i] >= 0.005) {
                    out.put(new String[]{faction, player, t.name().toLowerCase(Locale.ROOT)},
                            new double[]{b.windows[i], b.sum[i], b.squares[i]});
                }
            }
        }));
        return out;
    }

    /**
     * Puts back one saved belief; one that makes no sense (an unknown tactic name, from a newer or older version, or
     * numbers no scores 0-1 could give) is skipped.
     */
    void restore(String faction, String player, String tactic, double windows, double sum, double squares) {
        Tactic t;
        try {
            t = Tactic.valueOf(tactic.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return;
        }
        if (!(windows > 0 && sum >= 0 && sum <= windows && squares >= 0 && squares <= sum)) {
            return;
        }
        Belief b = belief(faction, player);
        b.windows[t.ordinal()] = windows;
        b.sum[t.ordinal()] = sum;
        b.squares[t.ordinal()] = squares;
    }
}
