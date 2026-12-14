package cz.ai;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** What a profile counted fades with its half-life. */
final class ProfilesTest {

    private static final double DAY = 86_400_000;

    @Test
    void countsHalveEveryHalfLife() {
        Profiles.Profile p = new Profiles.Profile();
        p.fade(1_000, 14 * DAY);  // a new profile: the clock starts, nothing fades
        p.hits = 40;
        p.blocked = 8;
        p.hitsTaken = 32;
        p.fights = 4;
        p.distance = 2.5;
        p.fade(1_000 + (long) (14 * DAY), 14 * DAY);
        assertEquals(20, p.hits, 1e-9);
        assertEquals(4, p.blocked, 1e-9);
        assertEquals(2, p.fights, 1e-9);
        assertEquals(2.5, p.distance, 1e-9);  // an average, not a count
        p.fade(1_000 + (long) (42 * DAY), 14 * DAY);  // two half-lives more
        assertEquals(5, p.hits, 1e-9);
        // many small steps fade exactly as much as one big one
        Profiles.Profile q = new Profiles.Profile();
        q.fade(1_000, 14 * DAY);
        q.hits = 40;
        for (int h = 1; h <= 14 * 24; h++) {
            q.fade(1_000 + (long) (h * DAY / 24), 14 * DAY);
        }
        assertEquals(20, q.hits, 1e-6);
        // the rates don't change with fading, only how sure the bots are
        assertEquals(0.2, p.shieldRate(), 1e-9);
    }

    @Test
    void noFadingWithoutAHalfLifeOrAClock() {
        Profiles.Profile p = new Profiles.Profile();
        p.hits = 40;  // from a profiles.yml saved before fading: no time known
        p.fade(5_000_000_000L, 14 * DAY);
        assertEquals(40, p.hits, 1e-9);
        assertEquals(5_000_000_000L, p.updated, 1e-9);
        p.fade(5_000_000_000L + (long) (100 * DAY), 0);
        assertEquals(40, p.hits, 1e-9);
    }
}
