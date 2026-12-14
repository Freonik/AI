package cz.ai;

import org.bukkit.Location;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.util.Vector;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

/**
 * How a faction's bots fight one target together, as a team of players would - so a player meets a team, not a queue
 * of 1v1s. An engagement is the faction's bots on one target:
 * <ul>
 * <li>focus fire: a bot joins the target its mates already fight (the one most of them are on) instead of picking
 * its own, from further away when the target is on the faction's land (a raid);</li>
 * <li>before going after a player who hasn't attacked them, they gather: each waits 13 blocks from the player, on
 * its side (those on one side in a loose bunch, those on both sides closing in from both), until enough of them are there (two, or three on their own land), the player
 * comes at them or attacks one, or 15 s passed - then they go in together, each a few ticks apart;</li>
 * <li>roles: the main fighter (the nearest) fights as a bot alone does, the others flank - round to the far side of
 * the target from the main fighter (two flankers: a third of the way round each) - and with three or more, one with a
 * bow or crossbow covers from a distance;</li>
 * <li>spacing: they don't stand in each other, and a hurt one with golden apples steps out to eat while another is on
 * the target, and comes back after.</li>
 * </ul>
 * Nothing is exact: each bot's place drifts a little all the time, the gathering is a loose bunch, not a formation,
 * and the bots still move, strafe and hit as they do alone. Bot asks it where to go ({@link #post}, {@link #goal},
 * {@link #steer}), whether to step out ({@link #stepsOut}) or shoot ({@link #covers}); Bots asks it whom to fight
 * ({@link #focus}).
 */
final class Squad {

    enum Role { MAIN, FLANK, COVER, RECOVER }

    /** ticks between updates of the engagements */
    private static final int UPDATE = 5;
    /** how long they wait for each other at most, and how long an engagement without bots is remembered (ticks) */
    private static final int WAIT = 300, FORGET = 200;
    /** blocks: where they wait from the target, how far a bot joins its mates (on the faction's land: a raid) */
    private static final double RALLY = 13, JOIN = 48, RAID = 80;
    /** blocks: how close mates stand at most, how far a hurt one steps out before it eats; the health that is hurt */
    private static final double SPACING = 2.0, STEP_OUT = 8, LOW = 8;
    /** radians a flanker may be off its place and still fight from where it is (drifting there) */
    private static final double FAR_OFF = 1.0;

    /** One bot in an engagement. */
    private static final class Member {
        Role role = Role.MAIN;
        /** a flanker's place round the target from the main fighter's side (radians) */
        double slot;
        /** how far its place drifts off where it should be, changing a little all the time (radians) */
        double drift = ThreadLocalRandom.current().nextGaussian() * 0.25;
        /** the ticks it takes to react when the squad goes in */
        final int delay = ThreadLocalRandom.current().nextInt(13);
    }

    /** One faction's bots on one target. */
    private static final class Engagement {
        final String faction;
        LivingEntity target;
        /** in the order they joined */
        final Map<Bot, Member> members = new LinkedHashMap<>();
        boolean gathering;
        int since, wentIn, seen;
        /** which way from the target most of them are (flat, length 1) */
        Vector side;
        Bot main;

        Engagement(String faction) {
            this.faction = faction;
        }
    }

    private final Bots bots;
    /** faction id and target id -> its engagement */
    private final Map<String, Engagement> engagements = new HashMap<>();
    private final Map<Bot, Engagement> of = new HashMap<>();
    private int ticks;

    Squad(Bots bots) {
        this.bots = bots;
    }

    private static String key(String faction, LivingEntity target) {
        return faction + ":" + target.getUniqueId();
    }

    // ------------------------------------------------------------------ every few ticks

    /** Every tick; every 5th it sorts the bots into engagements and gives out the roles. */
    void tick() {
        if (++ticks % UPDATE != 0) {
            return;
        }
        Map<String, List<Bot>> now = new HashMap<>();
        for (Bot b : bots.all()) {
            if (b.target != null && b.alive()) {
                now.computeIfAbsent(key(b.faction.id, b.target), k -> new ArrayList<>()).add(b);
            }
        }
        of.clear();
        for (Map.Entry<String, List<Bot>> en : now.entrySet()) {
            List<Bot> list = en.getValue();
            Engagement e = engagements.computeIfAbsent(en.getKey(), k -> begin(list.getFirst()));
            e.target = list.getFirst().target;
            e.members.keySet().retainAll(list);
            for (Bot b : list) {
                e.members.computeIfAbsent(b, x -> new Member());
                of.put(b, e);
            }
            e.seen = ticks;
        }
        for (Iterator<Engagement> it = engagements.values().iterator(); it.hasNext(); ) {
            Engagement e = it.next();
            if (e.seen != ticks) {
                e.members.clear();
                if (ticks - e.seen > FORGET) {
                    it.remove();
                }
            } else {
                update(e);
            }
        }
    }

    /** A new engagement: a player who hasn't attacked them is gathered against first; anything else is fought now. */
    private Engagement begin(Bot first) {
        Engagement e = new Engagement(first.faction.id);
        e.since = ticks;
        e.gathering = first.target instanceof Player;
        e.wentIn = Integer.MIN_VALUE / 2;
        return e;
    }

    private void update(Engagement e) {
        Location at = e.target.getLocation();
        List<Bot> list = new ArrayList<>(e.members.keySet());
        if (e.gathering && goIn(e, list, at)) {
            e.gathering = false;
            e.wentIn = ticks;
        }
        Vector side = new Vector();
        for (Bot b : list) {
            side.add(b.body.getLocation().toVector());
        }
        side.multiply(1.0 / list.size()).subtract(at.toVector()).setY(0);
        if (side.lengthSquared() < 1e-4) {
            side = new Vector(1, 0, 0);
        }
        e.side = side.normalize();
        roles(e, list, at);
    }

    /**
     * Time to go in: the target isn't a player, or it attacked one of them or came close, or enough of them wait at
     * their places - two, three for a raid on their own land, fewer if there aren't more of them about - or they waited
     * long enough.
     */
    private boolean goIn(Engagement e, List<Bot> list, Location at) {
        if (!(e.target instanceof Player p)) {
            return true;
        }
        int ready = 0;
        for (Bot b : list) {
            if (b.angryAt(p) || horizontal(b.body.getLocation(), at) < 8) {
                return true;
            }
            if (e.side != null && horizontal(b.body.getLocation(), waitAt(e, b, at)) < 5) {
                ready++;
            }
        }
        boolean raid = list.getFirst().faction.owns(at);
        int need = Math.min(raid ? 3 : 2, about(e.faction, at, raid ? RAID : JOIN));
        return need <= 1 || ready >= need || ticks - e.since > WAIT;
    }

    /** How many of the faction's free bots (not in a test fight) are within that many blocks of there. */
    private int about(String faction, Location at, double radius) {
        int n = 0;
        for (Bot b : bots.all()) {
            if (b.faction.id.equals(faction) && b.forced == null && b.alive() && b.world() == at.getWorld()
                    && horizontal(b.body.getLocation(), at) < radius) {
                n++;
            }
        }
        return n;
    }

    /**
     * Who does what: a hurt one with apples steps out while a healthy one is on the target; the main fighter stays
     * the main fighter while it can (else the nearest); with three or more, the one with a ranged weapon furthest off
     * covers; the rest flank, spread evenly round the target from the main fighter.
     */
    private void roles(Engagement e, List<Bot> list, Location at) {
        for (Bot b : list) {
            Member m = e.members.get(b);
            boolean low = b.body.getHealth() < LOW && b.gapples > 0 && !b.body.hasPotionEffect(PotionEffectType.REGENERATION);
            if (m.role == Role.RECOVER && !low) {
                m.role = Role.FLANK;
            } else if (low && m.role != Role.RECOVER && stepsIn(list, b, at)) {
                m.role = Role.RECOVER;
            }
            m.drift = Math.max(-0.5, Math.min(0.5, m.drift + ThreadLocalRandom.current().nextGaussian() * 0.06));
        }
        List<Bot> fighters = new ArrayList<>();
        for (Bot b : list) {
            if (e.members.get(b).role != Role.RECOVER) {
                fighters.add(b);
            }
        }
        if (!fighters.contains(e.main)) {
            e.main = null;
            for (Bot b : fighters) {
                if (e.main == null || horizontal(b.body.getLocation(), at) < horizontal(e.main.body.getLocation(), at)) {
                    e.main = b;
                }
            }
        }
        Bot cover = null;
        if (fighters.size() >= 3) {
            for (Bot b : fighters) {
                Member m = e.members.get(b);
                if (b == e.main || b.faction.ranged == null) {
                    continue;
                }
                if (m.role == Role.COVER) {
                    cover = b;  // stays the cover
                    break;
                }
                if (cover == null || horizontal(b.body.getLocation(), at) > horizontal(cover.body.getLocation(), at)) {
                    cover = b;
                }
            }
        }
        int flankers = fighters.size() - 1 - (cover == null ? 0 : 1), j = 0;
        for (Bot b : fighters) {
            Member m = e.members.get(b);
            if (b == e.main) {
                m.role = Role.MAIN;
            } else if (b == cover) {
                m.role = Role.COVER;
            } else {
                m.role = Role.FLANK;
                m.slot = 2 * Math.PI * ++j / (flankers + 1);
            }
        }
    }

    /** Is another of them, not hurt, on the target to step in for this one? */
    private static boolean stepsIn(List<Bot> list, Bot hurt, Location at) {
        for (Bot b : list) {
            if (b != hurt && b.body.getHealth() >= LOW && horizontal(b.body.getLocation(), at) < 6) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------ what the bots ask

    /**
     * Whom to fight: {@code mine} (what the bot would pick alone), unless more of its mates fight another player it
     * may fight too - then that one (focus fire). A bot in the thick of its own fight stays in it.
     */
    LivingEntity focus(Bot bot, Player mine) {
        Location at = bot.body.getLocation();
        if (mine != null && horizontal(at, mine.getLocation()) < 6) {
            return mine;
        }
        Engagement own = mine == null ? null : engagements.get(key(bot.faction.id, mine));
        int most = own == null ? 0 : others(own, bot);
        LivingEntity best = mine;
        for (Engagement e : engagements.values()) {
            if (e.faction.equals(bot.faction.id) && e.target instanceof Player p && p != mine && others(e, bot) > most
                    && mayJoin(bot, p)) {
                best = p;
                most = others(e, bot);
            }
        }
        return best;
    }

    private static int others(Engagement e, Bot bot) {
        return e.members.size() - (e.members.containsKey(bot) ? 1 : 0);
    }

    /** Could the bot fight that player: in play, near enough (further on the faction's land), hostile or angry? */
    private boolean mayJoin(Bot bot, Player p) {
        Location at = bot.body.getLocation();
        double radius = bot.faction.owns(p.getLocation()) ? RAID : JOIN;
        return Bots.valid(p) && p.getWorld() == at.getWorld() && horizontal(at, p.getLocation()) < radius
                && (bots.hostile(p, bot) || bot.angryAt(p));
    }

    private Member member(Bot bot, LivingEntity t) {
        Engagement e = of.get(bot);
        return e == null || e.target != t ? null : e.members.get(bot);
    }

    /**
     * Where the bot should wait instead of fighting, or null to fight: a hurt one steps out (away from the target,
     * then eats); while they gather - and for its own moment of reaction once they go in - its loose place near the
     * waiting place ({@link #waitAt}).
     */
    Location post(Bot bot, LivingEntity t) {
        Member m = member(bot, t);
        Engagement e = of.get(bot);
        if (m == null || e.side == null) {
            return null;
        }
        Location at = t.getLocation(), me = bot.body.getLocation();
        if (m.role == Role.RECOVER) {
            if (horizontal(me, at) >= STEP_OUT) {
                return null;
            }
            Vector away = me.toVector().subtract(at.toVector()).setY(0);
            if (away.lengthSquared() < 1e-4) {
                away = new Vector(1, 0, 0);
            }
            return at.clone().add(away.normalize().multiply(STEP_OUT + 3));
        }
        if (!e.gathering && ticks >= e.wentIn + m.delay) {
            return null;
        }
        return waitAt(e, bot, at);
    }

    /**
     * Where a bot waits while they gather: 13 blocks from the target, on its own side - pulled halfway round to
     * where most of them are when that is the same half, so that bots coming from one side bunch up and bots from
     * both sides close in from both - a little off to the side by its place in the bunch and its drift.
     */
    private Location waitAt(Engagement e, Bot bot, Location at) {
        Member m = e.members.get(bot);
        Vector own = bot.body.getLocation().toVector().subtract(at.toVector()).setY(0);
        own = own.lengthSquared() < 1e-4 ? e.side.clone() : own.normalize();
        Vector dir = own.dot(e.side) > 0 ? own.clone().add(e.side) : own.clone();
        dir = dir.lengthSquared() < 1e-4 ? own : dir.normalize();
        int i = new ArrayList<>(e.members.keySet()).indexOf(bot);
        double lateral = m.drift * 3 + (i == 0 ? 0 : (i % 2 == 1 ? 2.5 : -2.5) * ((i + 1) / 2));
        Vector p = at.toVector().add(dir.clone().multiply(RALLY)).add(new Vector(-dir.getZ(), 0, dir.getX()).multiply(lateral));
        return new Location(at.getWorld(), p.getX(), at.getY(), p.getZ());
    }

    /** Is it a hurt one stepping out, not yet far enough to eat? */
    boolean stepsOut(Bot bot, double d) {
        Member m = member(bot, bot.target);
        return m != null && m.role == Role.RECOVER && d < STEP_OUT;
    }

    /** Does it cover the others with its bow or crossbow? */
    boolean covers(Bot bot) {
        Member m = member(bot, bot.target);
        return m != null && m.role == Role.COVER && !of.get(bot).gathering;
    }

    /** Where to walk on the way to the target: a flanker to its place on the far side, anyone else to the target. */
    Location goal(Bot bot, LivingEntity t) {
        Member m = member(bot, t);
        Engagement e = of.get(bot);
        if (m == null || m.role != Role.FLANK || e.main == null) {
            return t.getLocation();
        }
        Location at = t.getLocation();
        double b = place(e, m, at), r = bot.reach + 0.5;
        return new Location(at.getWorld(), at.getX() + Math.cos(b) * r, at.getY(), at.getZ() + Math.sin(b) * r);
    }

    /**
     * The way it wants to move in the fight, adjusted: a flanker far off its place round the target circles round to
     * it (outside the target's reach), near it drifts there while it fights; anyone too close to a mate moves apart.
     */
    Vector steer(Bot bot, LivingEntity t, Vector want) {
        Member m = member(bot, t);
        Engagement e = of.get(bot);
        if (m == null || e.members.size() < 2) {
            return want;
        }
        Location me = bot.body.getLocation(), at = t.getLocation();
        Vector w = want.clone();
        if (m.role == Role.FLANK && e.main != null) {
            double now = bearing(at, me), off = wrap(place(e, m, at) - now);
            Vector round = new Vector(-Math.sin(now), 0, Math.cos(now)).multiply(Math.signum(off));
            if (Math.abs(off) > FAR_OFF) {
                double out = Math.max(-0.8, Math.min(0.8, (bot.reach + 0.8 - horizontal(me, at)) * 0.6));
                w = round.add(new Vector(Math.cos(now), 0, Math.sin(now)).multiply(out));
            } else {
                w.add(round.multiply(Math.abs(off) / FAR_OFF * 0.5));
            }
        }
        for (Bot o : e.members.keySet()) {
            Vector apart = me.toVector().subtract(o.body.getLocation().toVector()).setY(0);
            double d = apart.length();
            if (o != bot && d < SPACING && d > 1e-3) {
                w.add(apart.multiply((SPACING - d) / d * 0.8));
            }
        }
        return w;
    }

    /** A flanker's place round the target (radians): its slot from the main fighter's side, and its drift. */
    private static double place(Engagement e, Member m, Location at) {
        return bearing(at, e.main.body.getLocation()) + m.slot + m.drift;
    }

    /** The direction from one place to another on the level (radians, as atan2 of z and x). */
    private static double bearing(Location from, Location to) {
        return Math.atan2(to.getZ() - from.getZ(), to.getX() - from.getX());
    }

    private static double wrap(double a) {
        a %= 2 * Math.PI;
        return a >= Math.PI ? a - 2 * Math.PI : a < -Math.PI ? a + 2 * Math.PI : a;
    }

    private static double horizontal(Location a, Location b) {
        return Math.hypot(a.getX() - b.getX(), a.getZ() - b.getZ());
    }
}
