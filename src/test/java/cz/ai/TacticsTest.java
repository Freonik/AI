package cz.ai;

import cz.ai.Tactics.Tactic;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The tactics learning against simulated opponents: no server, seeded randomness, so every run is the same. */
final class TacticsTest {

    private static final Set<Tactic> ALL = Tactics.usable(true, true, true, true);
    private static final UUID PLAYER = new UUID(0, 1);

    /**
     * An opponent that fights each tactic differently: per tick the bot lands a 3-damage hit with the chance in
     * {@code hit} and takes one with the chance in {@code hurt}. Both start at 20 health; a death ends the fight and
     * the next one starts fresh.
     */
    private static final class Opponent {
        double[] hit, hurt;
        double bot = 20, player = 20;

        Opponent(double[] hit, double[] hurt) {
            this.hit = hit;
            this.hurt = hurt;
        }

        /** Fights that many ticks with the plan; counts how often each tactic was used, a tick at a time. */
        int[] fight(Tactics.Plan plan, int ticks, Random r) {
            int[] used = new int[Tactic.values().length];
            for (int i = 0; i < ticks; i++) {
                Tactic t = plan.tick(PLAYER, bot, player, r);
                used[t.ordinal()]++;
                if (r.nextDouble() < hit[t.ordinal()]) {
                    player -= 3;
                }
                if (r.nextDouble() < hurt[t.ordinal()]) {
                    bot -= 3;
                }
                if (player <= 0 || bot <= 0) {
                    plan.close(player <= 0, bot <= 0);
                    bot = 20;
                    player = 20;
                }
            }
            return used;
        }
    }

    /** chances per tactic, in the order BALANCED, MELEE, BOW, SHIELD, AXE, PEARL */
    private static double[] chances(double... c) {
        return c;
    }

    /** The share of the ticks fought with that tactic. */
    private static double share(int[] used, Tactic t) {
        int all = 0;
        for (int u : used) {
            all += u;
        }
        return (double) used[t.ordinal()] / all;
    }

    @Test
    void convergesToTheBestTacticAgainstAFixedOpponent() {
        for (int seed = 1; seed <= 5; seed++) {
            Random r = new Random(seed);
            Tactics tactics = new Tactics();
            Tactics.Plan plan = tactics.plan("law", ALL);
            // a shield user: the axe takes their shield down and wins the trades, the bow is wasted on the shield
            Opponent shieldUser = new Opponent(chances(0.02, 0.02, 0.01, 0.015, 0.035, 0.02),
                    chances(0.02, 0.025, 0.02, 0.015, 0.015, 0.02));
            shieldUser.fight(plan, 200 * 200, r);  // 200 windows to learn
            int[] used = shieldUser.fight(plan, 100 * 200, r);
            // the axe most of the time; the others only now and then, to see whether they got better
            assertTrue(share(used, Tactic.AXE) > 0.45, "seed " + seed + ": axe only " + share(used, Tactic.AXE));
            for (Tactic t : Tactic.values()) {
                if (t != Tactic.AXE) {
                    assertTrue(share(used, t) < 0.25, "seed " + seed + ": " + t + " " + share(used, t));
                }
            }
        }
    }

    @Test
    void readaptsAfterTheOpponentChangesStyle() {
        for (int seed = 1; seed <= 5; seed++) {
            Random r = new Random(seed);
            Tactics tactics = new Tactics();
            Tactics.Plan plan = tactics.plan("law", ALL);
            // first a runner whom only pearls catch, then they stand and fight: now straight melee is best
            Opponent o = new Opponent(chances(0.015, 0.01, 0.015, 0.01, 0.01, 0.035),
                    chances(0.02, 0.02, 0.02, 0.02, 0.02, 0.015));
            o.fight(plan, 200 * 200, r);
            o.hit = chances(0.02, 0.035, 0.015, 0.015, 0.02, 0.02);
            o.hurt = chances(0.02, 0.015, 0.025, 0.02, 0.02, 0.02);
            o.fight(plan, 100 * 200, r);  // 100 windows to notice and switch
            int[] used = o.fight(plan, 100 * 200, r);
            assertTrue(share(used, Tactic.MELEE) > 0.45, "seed " + seed + ": melee only " + share(used, Tactic.MELEE));
            assertTrue(share(used, Tactic.PEARL) < 0.2, "seed " + seed + ": still pearls " + share(used, Tactic.PEARL));
        }
    }

    @Test
    void aNewPlayerStartsFromWhatWorkedOnTheOthers() {
        Tactics tactics = new Tactics();
        Random r = new Random(7);
        for (int i = 0; i < 300; i++) {  // the faction's windows against many players: the bow did best
            String someone = new UUID(1, i % 30).toString();
            Tactic t = tactics.choose("royal_army", someone, ALL, r);
            tactics.reward("royal_army", someone, t, t == Tactic.BOW ? 0.8 : 0.4);
        }
        String stranger = new UUID(2, 2).toString();
        for (Tactic t : ALL) {
            if (t != Tactic.BOW) {
                assertTrue(tactics.expected("royal_army", stranger, Tactic.BOW) > tactics.expected("royal_army", stranger, t) + 0.1);
            }
        }
        // ...but the prior is only a few windows' worth: what the player does soon outweighs it
        for (int i = 0; i < 10; i++) {
            tactics.reward("royal_army", stranger, Tactic.BOW, 0.2);
        }
        assertTrue(tactics.expected("royal_army", stranger, Tactic.BOW) < 0.4);
        // another faction learnt nothing from it
        assertEquals(0.5, tactics.expected("law", stranger, Tactic.BOW), 1e-9);
    }

    @Test
    void onlyTacticsTheGearAllows() {
        assertEquals(Set.of(Tactic.BALANCED, Tactic.MELEE), Tactics.usable(false, false, false, false));
        assertEquals(Set.of(Tactic.BALANCED, Tactic.MELEE, Tactic.BOW, Tactic.PEARL), Tactics.usable(true, false, false, true));
        Tactics tactics = new Tactics();
        Random r = new Random(3);
        Set<Tactic> melee = Tactics.usable(false, false, false, false);
        for (int i = 0; i < 200; i++) {
            assertTrue(melee.contains(tactics.choose("null", PLAYER.toString(), melee, r)));
        }
    }

    @Test
    void windowScores() {
        assertEquals(1, Tactics.score(0, 15, true, false));
        assertEquals(0, Tactics.score(15, 0, false, true));
        assertEquals(0.5, Tactics.score(4, 4, false, false), 1e-9);
        assertEquals(0.6, Tactics.score(2, 0, false, false), 1e-9);   // a small exchange stays near even
        assertEquals(0.75, Tactics.score(15, 5, false, false), 1e-9); // a big one is the share of the damage
        assertEquals(0, Tactics.score(0, 40, false, false), 1e-9);
    }

    @Test
    void aWindowIsScoredFromTheHealthItSaw() {
        Tactics tactics = new Tactics();
        tactics.window = 20;
        Random r = new Random(1);
        Tactics.Plan plan = tactics.plan("law", ALL);
        Tactic first = plan.tick(PLAYER, 20, 20, r);
        for (int i = 1; i < 20; i++) {
            plan.tick(PLAYER, i >= 5 ? 17 : 20, i >= 10 ? 11 : 20, r);  // took 3, dealt 9
        }
        plan.tick(PLAYER, 25, 11, r);  // the window is full; healing isn't damage dealt back
        Tactics.Belief b = tactics.belief("law", PLAYER.toString());
        assertEquals(1, b.windows[first.ordinal()], 1e-9);
        assertEquals(Tactics.score(9, 3, false, false), b.sum[first.ordinal()], 1e-9);
        // mobs and bots: balanced, nothing learnt, the open window is scored
        assertEquals(Tactic.BALANCED, plan.tick(null, 20, 20, r));
        plan.close(false, true);  // nothing open any more: nothing happens
        double windows = 0;
        for (double w : b.windows) {
            windows += w;
        }
        assertEquals(1, windows, 1e-9);  // only the first: the second saw nothing and isn't scored
    }

    @Test
    void savedAndRestored() {
        Tactics a = new Tactics();
        a.reward("law", PLAYER.toString(), Tactic.AXE, 0.9);
        a.reward("law", PLAYER.toString(), Tactic.MELEE, 0.3);
        Tactics b = new Tactics();
        Map<String[], double[]> saved = a.export();
        assertEquals(4, saved.size());  // two tactics, for the player and for the faction's prior
        saved.forEach((k, v) -> b.restore(k[0], k[1], k[2], v[0], v[1], v[2]));
        for (Tactic t : Tactic.values()) {
            assertEquals(a.expected("law", PLAYER.toString(), t), b.expected("law", PLAYER.toString(), t), 1e-12);
        }
        // nonsense is skipped
        b.restore("law", "x", "jetpack", 1, 0.5, 0.25);
        b.restore("law", "x", "melee", 1, 2, 0.25);
        assertNull(b.summary("law", new UUID(9, 9)));
        assertFalse(b.export().keySet().stream().anyMatch(k -> k[1].equals("x")));
        assertTrue(a.summary("law", PLAYER).contains("best axe pressure"));
    }
}
