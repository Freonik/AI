package cz.ai;

import io.papermc.paper.datacomponent.DataComponentTypes;
import io.papermc.paper.datacomponent.item.BlocksAttacks;
import io.papermc.paper.datacomponent.item.ItemAttributeModifiers;
import net.kyori.adventure.text.Component;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.Tag;
import org.bukkit.World;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeModifier;
import org.bukkit.block.Block;
import org.bukkit.damage.DamageSource;
import org.bukkit.damage.DamageType;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.AbstractArrow;
import org.bukkit.entity.Arrow;
import org.bukkit.entity.EnderPearl;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Mannequin;
import org.bukkit.entity.Player;
import org.bukkit.entity.TNTPrimed;
import org.bukkit.inventory.EntityEquipment;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.util.BoundingBox;
import org.bukkit.util.Vector;

import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * One bot: a mannequin (looks like a player) that the plugin moves and fights with every tick. It leaves players
 * alone unless they are hostile to its faction or attacked it; then it fights like a good PvP player - full-charge
 * hits, crits, sprint knockback and w-taps, strafing, shield blocks, axes against shields, bows, golden apples and
 * pearls - and picks its tactic ({@link Tactics}) from how the faction's fights with that player went. With its
 * faction's other bots it fights as a team ({@link Squad}): one target, gathering first, flanking, covering, stepping
 * out to eat.
 * <p>
 * Its hits follow a player's rules (vanilla 26.x): the weapon's own attack damage and speed attributes, the attack
 * charge, sharpness / smite / bane / impaling, crits only while falling and not sprinting, sprint knockback on top of
 * the knockback the hit itself gives, the target's invulnerability ticks, and a crosshair that has to be on the
 * target. How sharp it is - reaction time, aim, crit and block rates - comes from its {@link #skill}.
 */
final class Bot {

    static final double WALK = 0.2, SPRINT = 0.28;
    /** a player using an item (eating, drawing a bow, holding up a shield) moves at a fifth of the speed */
    private static final double USING_ITEM = 0.2;
    /** ticks from a jump (0.42 up) until the body starts falling - the earliest a crit can land */
    private static final int JUMP_TO_FALL = 7;
    /** how many ticks of the target it remembers (more than the slowest reaction) */
    private static final int MEMORY = 16;

    final Faction faction;
    final Mannequin body;
    final String name;
    final Bots bots;
    private final Location home;
    /** 0-1, how sharp a fighter it is: the faction's skill unless set otherwise (/ai duel) */
    double skill;
    /** melee reach in blocks, from the eyes to the target's hitbox (a player's is 3.0) */
    final double reach;
    private final Navigator nav;
    /** how it passes for a player when at peace */
    final Humanizer human;
    /** the top players' techniques: mace smash, spear, water clutch, towering, dodging, rushing, potions, totems */
    final Moves moves;

    /** whom it fights right now */
    LivingEntity target;
    /** players who attacked it, and until when it stays angry with them (ms) */
    private final java.util.Map<UUID, Long> angry = new java.util.HashMap<>();
    /** a target set from outside (/ai spar, /ai duel), fought whatever the reputation */
    LivingEntity forced;

    int attackTicker = 100;         // ticks since the last swing or weapon change (a player's attack strength ticker)
    private int age;
    private int strafeDir = 1, strafeTimer;
    private int shieldTicks;
    private int shieldCooldown;      // ticks the shield stays disabled after an axe hit
    private int eatTicks;
    private int drawTicks;
    private int pearlCooldown, tntCooldown, rangedCooldown;
    private int wtap;                // ticks of backing off after a sprint hit
    private int knocked = -1;        // ticks since knockback threw it (-1: on its feet)
    boolean sprinting;
    private boolean critPlanned;
    private boolean wantCrit = true; // rolled after each swing: go for a crit with the next one
    private int critLead = JUMP_TO_FALL;
    private int hesitate;            // ticks it clicks late after the next full charge (none at skill 1)
    private double aimYaw, aimPitch; // its aim error right now (degrees)
    private int pearls, tnt;
    /** golden apples left (the squad sends a hurt bot with some out of the fight to eat) */
    int gapples;
    private Location lastPos;
    private int stuckTicks;
    private Vector wander;
    private int wanderTimer;
    private double lastTargetDistance = -1;
    private int retreatWatch;
    private ItemStack held;          // what is in the main hand (weapon, axe, bow...)
    /** the tactic it fights a player with, learnt per engagement window from how the fights went */
    private final Tactics.Plan plan;

    /** What it saw of its target in one tick; it acts on what it saw {@link #reaction()} ticks ago. */
    private record Glimpse(Vector at, boolean blocking, boolean drawing, boolean charged) {}

    private final Glimpse[] seen = new Glimpse[MEMORY];
    private int seenCount;

    /** for /ai spar and /ai duel */
    int hitsDone, critsDone, missed, ticksFighting;
    /** golden apples the server took (eaten), those of them that gave their effects, and bites cut short */
    int applesDone, applesEaten, bitesCut;

    Bot(Bots bots, Faction faction, Mannequin body, String name) {
        this.bots = bots;
        this.faction = faction;
        this.body = body;
        this.name = name;
        this.home = body.getLocation();
        this.skill = faction.skill;
        this.reach = faction.reach;
        this.gapples = faction.gapples;
        this.pearls = faction.pearls;
        this.tnt = faction.tnt;
        this.held = Faction.copy(faction.weapon);
        this.lastPos = home.clone();
        this.nav = new Navigator(body);
        this.human = new Humanizer(bots, this);
        this.moves = new Moves(this);
        this.plan = bots.profiles.tactics.plan(faction.id, Tactics.usable(faction.ranged != null,
                faction.offhand != null && faction.offhand.getData(DataComponentTypes.BLOCKS_ATTACKS) != null,
                faction.axe != null, faction.pearls > 0));
    }

    /** The fight with its target is over, or the bot is gone: the tactic's window is scored. */
    void endFight() {
        plan.close(target != null && target.isDead(), !alive());
    }

    boolean alive() {
        return body.isValid() && !body.isDead();
    }

    void angerAt(Player p, int seconds) {
        angry.put(p.getUniqueId(), System.currentTimeMillis() + seconds * 1000L);
    }

    boolean angryAt(Player p) {
        Long until = angry.get(p.getUniqueId());
        return until != null && until > System.currentTimeMillis();
    }

    /** Is the target perched out of its reach (on blocks of their own - Rules decides that)? */
    boolean targetAbove() {
        return target != null && target.getY() - body.getY() > 2.5 && horizontal(target.getLocation()) < 6;
    }

    /** Can it not get at its target (stuck or the target above it)? It then reaches for the bow. */
    boolean cantReach() {
        return target != null && (stuckTicks > 40 || targetAbove());
    }

    /**
     * The server just knocked it back (a hit, a shield it ran into, an explosion). Like a player it flies with it:
     * until it lands it only steers a little, instead of setting its own speed over the knockback.
     */
    void knockedBack() {
        knocked = 0;
    }

    /** An axe (or another weapon that disables blocking) hit its raised shield: the shield is down for a while. */
    void shieldDisabled(float seconds) {
        BlocksAttacks b = faction.offhand == null ? null : faction.offhand.getData(DataComponentTypes.BLOCKS_ATTACKS);
        int ticks = Math.round(seconds * 20 * (b == null ? 1 : b.disableCooldownScale()));
        if (ticks > 0) {
            lowerShield();
            shieldCooldown = ticks;
            body.getWorld().playSound(body.getLocation(), Sound.ITEM_SHIELD_BREAK, 1f, 0.8f + 0.4f * (float) Math.random());
        }
    }

    /** How charged its swing is, 0-1, as a player's attack strength scale. */
    float charge(float adjustTicks) {
        double delay = attackDelay(held);
        return (float) Math.max(0, Math.min(1, (attackTicker + adjustTicks) / delay));
    }

    // ------------------------------------------------------------------ every tick

    void tick() {
        age++;
        attackTicker++;
        pearlCooldown = Math.max(0, pearlCooldown - 1);
        tntCooldown = Math.max(0, tntCooldown - 1);
        rangedCooldown = Math.max(0, rangedCooldown - 1);
        shieldCooldown = Math.max(0, shieldCooldown - 1);
        if (knocked >= 0 && (++knocked > 2 && body.isOnGround() || knocked > 30)) {
            knocked = -1;  // back on its feet
        }
        trackStuck();
        LivingEntity t = forced != null && forced.isValid() && !forced.isDead() ? forced : bots.pickTarget(this);
        if (t != target) {
            if (t instanceof Player p) {
                bots.profiles.of(p.getUniqueId()).fights++;
            }
            if (t != null) {
                human.fightStarts();
            }
            endFight();
            target = t;
            lastTargetDistance = -1;
            critPlanned = false;
            seenCount = 0;
        }
        if (target != null) {
            look(target);
        }
        if (moves.reflexes()) {
            return;
        }
        if (eatTicks > 0) {
            eat();
            return;
        }
        if (target == null) {
            lowerShield();
            idle();
        } else {
            ticksFighting++;
            fight(target);
        }
    }

    private void trackStuck() {
        if (age % 20 == 0) {
            Location now = body.getLocation();
            // only while it tries to walk: drawing a bow, eating or blocking slow it down on purpose
            boolean wanted = target != null && horizontal(target.getLocation()) > 2.5
                    && drawTicks == 0 && eatTicks == 0 && shieldTicks == 0;
            stuckTicks = wanted && now.distanceSquared(lastPos) < 1.0 ? stuckTicks + 20 : 0;
            lastPos = now;
        }
    }

    // ------------------------------------------------------------------ peace

    private void idle() {
        if (bots.actLikePlayers) {
            Humanizer.Step s = human.idle();
            setHeld(s.item());
            double speed = switch (s.gait()) {
                case STAND -> 0;
                case SNEAK -> WALK * 0.3;
                case WALK -> WALK;
                case SPRINT -> SPRINT;
            };
            Vector wp = speed > 0 && human.goal() != null ? nav.waypoint(human.goal()) : null;
            if (wp != null) {  // the way around what is in the way (no sway then)
                nav.steer(wp, speed);
            } else {
                move(s.direction(), speed, true);
            }
            Vector v = body.getVelocity();
            if (s.jump() && body.isOnGround() && v.getX() * v.getX() + v.getZ() * v.getZ() > 0.01) {
                body.setVelocity(v.setY(0.42));  // sprint-jumping, as players travel
            }
            return;
        }
        setHeld(faction.weapon);
        Player near = bots.nearestPlayer(body.getLocation(), 6);
        if (near != null && age % 40 < 25) {
            face(near.getEyeLocation(), 15);
            move(new Vector(), 0, false);
            return;
        }
        if (--wanderTimer <= 0 || wander == null) {
            ThreadLocalRandom r = ThreadLocalRandom.current();
            wander = home.toVector().add(new Vector(r.nextDouble(-10, 10), 0, r.nextDouble(-10, 10)));
            wanderTimer = 80 + r.nextInt(120);
        }
        Vector to = wander.clone().subtract(body.getLocation().toVector()).setY(0);
        if (to.lengthSquared() < 2) {
            move(new Vector(), 0, false);
            return;
        }
        Vector wp = nav.waypoint(wander.toLocation(world()));
        if (wp == null) {  // no way there: somewhere else next time
            wanderTimer = 0;
            move(new Vector(), 0, false);
            return;
        }
        face(wp.toLocation(world()).add(0, body.getEyeHeight(), 0), 12);
        nav.steer(wp, WALK * 0.8);
    }

    // ------------------------------------------------------------------ what it sees

    /** Ticks between something happening and the bot acting on it: 2 (100 ms) at skill 1, 5 at 0.6, 10 at 0. */
    int reaction() {
        return (int) Math.round(2 + 8 * (1 - skill));
    }

    /** Remembers what the target is doing this tick. */
    private void look(LivingEntity t) {
        seen[Math.floorMod(age, MEMORY)] = new Glimpse(t.getLocation().toVector(), blocking(t),
                t.isHandRaised() && isRanged(t.getActiveItem()), charged(t));
        seenCount++;
    }

    /** What it saw of the target that many ticks ago (the oldest it has, if it has seen less). */
    private Glimpse seen(int ago) {
        int a = Math.min(ago, Math.min(seenCount, MEMORY) - 1);
        return seen[Math.floorMod(age - Math.max(0, a), MEMORY)];
    }

    /**
     * How the target moved per tick, that many ticks ago, from where it saw it (a player's velocity on the server
     * isn't how they move).
     */
    private Vector motion(int ago) {
        Vector a = seen(ago).at(), b = seen(ago + 2).at();
        return a.clone().subtract(b).multiply(0.5);
    }

    /** Is it blocking with a shield (raised long enough to block)? */
    static boolean blocking(LivingEntity e) {
        if (e instanceof Player p) {
            return p.isBlocking();
        }
        if (!e.isHandRaised()) {
            return false;
        }
        BlocksAttacks b = e.getActiveItem().getData(DataComponentTypes.BLOCKS_ATTACKS);
        return b != null && e.getActiveItemUsedTime() >= b.blockDelaySeconds() * 20;
    }

    /** Is its swing charged - a hit could come any moment? */
    private boolean charged(LivingEntity e) {
        if (e instanceof Player p) {
            return p.getAttackCooldown() > 0.9f;
        }
        Bot other = bots.of(e);
        return other == null || other.charge(0.5f) > 0.9f;
    }

    /**
     * Where it aims: where it saw the target {@link #reaction()} ticks ago, led by the motion it saw then (so a target
     * that changes direction throws a slow bot off longer), plus its aim error.
     */
    Location aimPoint(LivingEntity t) {
        int late = reaction();
        Vector at = seen(late).at().clone().add(motion(late).multiply(late)).add(new Vector(0, t.getHeight() * 0.8, 0));
        Location eye = body.getEyeLocation();
        Vector rel = at.subtract(eye.toVector());
        rel.rotateAroundY(Math.toRadians(aimYaw));
        rel.setY(rel.getY() + Math.hypot(rel.getX(), rel.getZ()) * Math.tan(Math.toRadians(aimPitch)));
        return eye.add(rel);
    }

    // ------------------------------------------------------------------ war

    private void fight(LivingEntity t) {
        Profiles.Profile p = t instanceof Player pl ? bots.profiles.of(pl.getUniqueId()) : null;
        double conf = p == null ? 0 : p.confidence();
        ThreadLocalRandom r = ThreadLocalRandom.current();
        Tactics.Tactic tac = plan.tick(p == null ? null : t.getUniqueId(), body.getHealth() + body.getAbsorptionAmount(),
                t.getHealth() + t.getAbsorptionAmount(), r);
        Location me = body.getLocation();
        double d = horizontal(t.getLocation());
        Vector toTarget = t.getLocation().toVector().subtract(me.toVector()).setY(0);
        Vector dir = toTarget.lengthSquared() < 1e-6 ? new Vector(1, 0, 0) : toTarget.clone().normalize();
        Vector side = new Vector(-dir.getZ(), 0, dir.getX());
        Glimpse late = seen(reaction());  // what it has taken in by now

        if (p != null && age % 5 == 0) {
            learn(p, (Player) t, dir, d);
        }
        if (age % 6 == 0) {  // the hand isn't steady: a new aim error now and then (none at skill 1)
            aimYaw = r.nextGaussian() * 4 * (1 - skill);
            aimPitch = r.nextGaussian() * 2 * (1 - skill);
        }
        if (moves.fight(t, d)) {
            return;
        }

        // golden apple when it gets low and has a moment (not again while the last one still heals)
        if (body.getHealth() < 8 && gapples > 0 && !body.hasPotionEffect(PotionEffectType.REGENERATION)
                && (d > 4 || ticksToCharge() > 8) && !bots.squad.stepsOut(this, d)) {
            startEating();
            return;
        }
        Location post = bots.squad.post(this, t);  // waiting for its mates, or stepping out to eat
        if (post != null) {
            hold(post, t);
            return;
        }
        // a pearl after a target that runs off (sooner when chasing them with pearls works)
        if (pearls > 0 && pearlCooldown == 0 && d > tac.pearlAt && d < 45 && body.hasLineOfSight(t)) {
            throwPearl(t);
        }
        // TNT for the chaotic ones
        if (faction.style == Faction.Style.CHAOS && tnt > 0 && tntCooldown == 0 && d > 3 && d < 9 && r.nextDouble() < 0.05
                && body.hasLineOfSight(t)) {
            throwTnt(t);
        }

        if (navigate(t, d)) {
            return;
        }

        // ranged: archers at a distance, others now and then against someone out of reach
        boolean useRanged = faction.ranged != null && rangedCooldown == 0 && (
                (archer() && d > 7)
                        || (d > tac.bowFrom && r.nextDouble() < tac.bowChance && body.hasLineOfSight(t))
                        || (cantReach() && d < 30)
                        || drawTicks > 0);
        if (useRanged) {
            shoot(t, d, dir, side);
            return;
        }
        drawTicks = 0;

        // melee: an axe against a raised shield (and as the main weapon when pressing with the axe works)
        boolean axe = faction.axe != null && (late.blocking() || tac.axe);
        setHeld(axe ? faction.axe : faction.weapon);
        face(aimPoint(t), 25 + 45 * skill);
        shield(d, late, p, r, tac.block);

        // where to go: in, around (strafing), and a step back after a sprint hit
        if (--strafeTimer <= 0) {
            double bias = p == null ? 0 : p.strafeBias() * conf;
            strafeDir = bias > 0.3 ? -1 : bias < -0.3 ? 1 : (r.nextBoolean() ? 1 : -1);
            strafeTimer = 15 + r.nextInt(30);
        }
        double keep = reach - 0.3 + (p != null && p.spamRate() * conf > 0.5 ? 0.4 : 0);
        Vector want;
        double speed;
        if (wtap > 0) {
            wtap--;
            want = dir.clone().multiply(-0.6).add(side.clone().multiply(strafeDir * 0.6));
            speed = WALK;
            sprinting = false;
        } else if (d > keep + 0.6) {
            want = dir.clone().add(side.clone().multiply(d < 8 ? strafeDir * 0.35 : 0));
            speed = SPRINT;
            sprinting = !critPlanned;  // a crit needs the sprint let go
        } else {
            want = side.clone().multiply(strafeDir).add(dir.clone().multiply(d < keep - 0.5 ? -0.5 : 0.2));
            speed = SPRINT * 0.85;
        }
        if (shieldTicks > 0) {
            speed *= USING_ITEM;
            sprinting = false;
        }

        // a jump for a critical hit, timed so that it starts falling as the swing becomes fully charged - or, when a
        // mate's hit made the target invulnerable for longer, as it can be hurt again
        int ready = Math.max(ticksToCharge(), t.getNoDamageTicks() - t.getMaximumNoDamageTicks() / 2);
        if (wantCrit && !critPlanned && knocked < 0 && body.isOnGround() && !body.isInWater() && !body.isClimbing()
                && shieldTicks == 0 && d < reach + 1.2 && ready >= 2 && ready <= critLead) {
            critPlanned = true;
            sprinting = false;
            body.setVelocity(body.getVelocity().setY(0.42));
        }
        steer(bots.squad.steer(this, t, want), speed);  // flanking, and not in its mates' way

        if (shieldTicks > 0 || !inReach(t)) {
            return;
        }
        // an axe against a raised shield disables it whatever the charge: swap and swing, as players do
        if (late.blocking() && isAxe(held) && attackTicker >= reaction()) {
            swing(t);
            return;
        }
        // the hit: full charge, the target past its invulnerability; for a planned crit, only once falling
        if (ready == 0 && attackTicker - cooldownTicks(held) >= hesitate
                && t.getNoDamageTicks() <= t.getMaximumNoDamageTicks() / 2) {
            if (critPlanned && !body.isOnGround() && body.getFallDistance() <= 0) {
                return;  // still going up
            }
            swing(t);
        }
    }

    /** Moves as it wants - unless knockback is carrying it, when it only steers in the air like a player. */
    void steer(Vector want, double speed) {
        if (knocked < 0) {
            move(want, speed, true);
        } else if (want.lengthSquared() > 1e-6) {
            // a player's air control: 0.02 a tick (0.026 sprinting) along what they press; drag is the server's
            body.setVelocity(body.getVelocity().add(want.clone().setY(0).normalize().multiply(sprinting ? 0.026 : 0.02)));
        }
    }

    /**
     * The shield: up while the target's swing is charged or it draws a bow, down just before its own hit; {@code more}
     * times as often as usual (the tactic).
     */
    private void shield(double d, Glimpse late, Profiles.Profile p, ThreadLocalRandom r, double more) {
        if (body.getEquipment().getItemInOffHand().getData(DataComponentTypes.BLOCKS_ATTACKS) == null) {
            return;  // no shield in the off hand (none, or a totem there now)
        }
        if (shieldCooldown > 0) {
            lowerShield();
            return;
        }
        boolean threat = (late.charged() && d < reach + 1.5) || (late.drawing() && d > 5);
        double conf = p == null ? 0 : p.confidence();
        double blockSkill = skill * skill * (0.35 + 0.5 * (p == null ? 0.3 : p.critRate() * conf + 0.2));
        if (shieldTicks > 0) {
            shieldTicks--;
            if (shieldTicks == 0 || ticksToCharge() <= 2 || !threat) {
                lowerShield();
            }
        } else if (threat && ticksToCharge() > 4 && r.nextDouble() < blockSkill * 0.25 * more) {
            body.startUsingItem(EquipmentSlot.OFF_HAND);
            shieldTicks = 8 + r.nextInt(10);
        }
    }

    /**
     * A swing at the target, as a player's attack: it lands only if the crosshair is on the target's hitbox within
     * reach; a miss still uses up the charge. Damage: the weapon's attack damage scaled by the charge plus a mace's
     * smash bonus after a fall ({@link Moves#smashBonus}), x1.5 on a crit (falling, not sprinting...), plus the
     * enchantment bonus. The damage call gives the hit's own knockback (0.4); a
     * charged sprint hit and the knockback enchantment add theirs on top, in the direction it faces.
     */
    void swing(LivingEntity t) {
        body.swingMainHand();
        float scale = charge(0.5f);
        boolean full = scale > 0.9f;
        boolean crit = full && canCrit();
        boolean sprintHit = full && sprinting;
        attackTicker = 0;
        critPlanned = false;
        ThreadLocalRandom r = ThreadLocalRandom.current();
        wantCrit = r.nextDouble() < 0.15 + 0.8 * skill;
        critLead = JUMP_TO_FALL + (int) Math.round(r.nextGaussian() * 3 * (1 - skill));
        hesitate = (int) Math.round(Math.abs(r.nextGaussian()) * 12 * (1 - skill));  // about 2.4 ticks at 0.75
        if (!onTarget(t)) {
            missed++;
            return;
        }
        Profiles.Profile p = t instanceof Player pl ? bots.profiles.of(pl.getUniqueId()) : null;
        double smash = Moves.smashBonus(held, body);
        double dmg = attackDamage(held, body) * (0.2 + scale * scale * 0.8) + smash;
        if (crit) {
            dmg *= 1.5;
            critsDone++;
        }
        dmg += enchantBonus(held, t.getType()) * scale;
        boolean blocked = blocking(t);
        double health = t.getHealth(), absorption = t.getAbsorptionAmount();
        DamageSource src = DamageSource.builder(smash > 0 ? DamageType.MACE_SMASH : DamageType.MOB_ATTACK)
                .withCausingEntity(body).withDirectEntity(body).build();
        t.damage(dmg, src);
        boolean hurt = t.isDead() || t.getHealth() < health || t.getAbsorptionAmount() < absorption;
        if (hurt && smash > 0) {
            moves.smashed(t, dmg);
        }
        if (hurt) {
            double extra = level(held, Enchantment.KNOCKBACK) + (sprintHit ? 1 : 0);
            if (extra > 0) {
                double yaw = Math.toRadians(body.getLocation().getYaw());
                t.knockback(extra * 0.5, Math.sin(yaw), -Math.cos(yaw));
                body.setVelocity(body.getVelocity().multiply(new Vector(0.6, 1, 0.6)));
            }
            int fire = level(held, Enchantment.FIRE_ASPECT);
            if (fire > 0) {
                t.setFireTicks(Math.max(t.getFireTicks(), 80 * fire));
            }
            if (faction.style == Faction.Style.SOUL) {
                t.addPotionEffect(new PotionEffect(PotionEffectType.SLOWNESS, 40, 0));
                t.addPotionEffect(new PotionEffect(PotionEffectType.WITHER, 50, 0));
            }
            if (crit) {
                t.getWorld().spawnParticle(Particle.CRIT, t.getLocation().add(0, 1, 0), 12, 0.3, 0.4, 0.3, 0.1);
            }
        }
        if (sprintHit) {  // the sprint ends with the hit; let go of forward a moment to sprint again (w-tap)
            sprinting = false;
            wtap = 2 + r.nextInt(2) + (int) Math.round(3 * (1 - skill));
        }
        if (p != null) {
            if (blocked) {
                p.blocked++;
            } else if (hurt) {
                p.hitsTaken++;
            }
        }
        hitsDone++;
    }

    /** A player's crit: falling, not on the ground, not climbing, in water, blind, riding or sprinting. */
    private boolean canCrit() {
        return body.getFallDistance() > 0 && !body.isOnGround() && !body.isClimbing() && !body.isInWater()
                && !body.hasPotionEffect(PotionEffectType.BLINDNESS) && !body.isInsideVehicle() && !sprinting;
    }

    // ------------------------------------------------------------------ the extras

    private void shoot(LivingEntity t, double d, Vector dir, Vector side) {
        lowerShield();
        setHeld(faction.ranged);
        boolean crossbow = faction.ranged.getType() == Material.CROSSBOW;
        int draw = crossbow ? Math.max(0, 25 - 5 * level(faction.ranged, Enchantment.QUICK_CHARGE)) : 20;
        face(aimPoint(t), 30 + 40 * skill);
        if (drawTicks == 0) {
            body.startUsingItem(EquipmentSlot.HAND);
        }
        drawTicks++;
        sprinting = false;
        // keep a distance while drawing, sideways (slowly: the bow is in use)
        Vector want = side.clone().multiply(strafeDir).add(dir.clone().multiply(d < 8 ? -0.6 : d > 18 ? 0.6 : 0));
        steer(want, WALK * USING_ITEM);
        if (drawTicks < draw) {
            return;
        }
        body.clearActiveItem();
        drawTicks = 0;
        rangedCooldown = crossbow ? 15 : 8;
        int arrows = crossbow && level(faction.ranged, Enchantment.MULTISHOT) > 0 ? 3 : 1;
        double speed = crossbow ? 3.15 : 3.0;  // a fully drawn bow, a crossbow
        int power = level(faction.ranged, Enchantment.POWER);
        for (int i = 0; i < arrows; i++) {
            Vector v = lead(t, speed, 0.05);
            if (i > 0) {
                v.rotateAroundY(Math.toRadians(i == 1 ? 10 : -10));
            }
            Arrow a = body.launchProjectile(Arrow.class, v);
            a.setShooter(body);
            a.setPickupStatus(AbstractArrow.PickupStatus.DISALLOWED);
            a.setDamage(2.0 + (power > 0 ? 0.5 * power + 0.5 : 0));
            a.setCritical(true);  // a full draw / a crossbow
            if (level(faction.ranged, Enchantment.FLAME) > 0) {
                a.setFireTicks(100);
            }
        }
        body.getWorld().playSound(body.getLocation(), crossbow ? Sound.ITEM_CROSSBOW_SHOOT : Sound.ENTITY_ARROW_SHOOT, 1f, 1f);
    }

    /**
     * Where to send a projectile of that speed and gravity to meet the target: the target's motion as it saw it,
     * the drop, its own aim error and a player's throwing spread (inaccuracy 1).
     */
    private Vector lead(LivingEntity t, double speed, double gravity) {
        Location from = body.getEyeLocation();
        int late = reaction();
        Vector aim = seen(late).at().clone().add(new Vector(0, t.getHeight() * 0.6, 0));
        double dist = aim.distance(from.toVector());
        double ticks = dist / speed;
        aim.add(motion(late).setY(0).multiply(late * skill + ticks * (0.6 + 0.4 * skill)));
        aim.add(new Vector(0, 0.5 * gravity * ticks * ticks, 0));
        double miss = (1 - skill) * 0.08 * dist / 10;
        ThreadLocalRandom r = ThreadLocalRandom.current();
        aim.add(new Vector(r.nextGaussian() * miss, r.nextGaussian() * miss, r.nextGaussian() * miss));
        Vector v = aim.subtract(from.toVector()).normalize();
        double spread = 0.0172275;
        v.add(new Vector(spread * (r.nextDouble() - r.nextDouble()), spread * (r.nextDouble() - r.nextDouble()),
                spread * (r.nextDouble() - r.nextDouble())));
        return v.multiply(speed);
    }

    private void throwPearl(LivingEntity t) {
        pearls--;
        pearlCooldown = 200;
        Vector v = lead(t, 1.5, 0.03);
        EnderPearl pearl = body.launchProjectile(EnderPearl.class, v);
        pearl.setShooter(body);
        bots.pearlOf(pearl, this);
        body.swingMainHand();
    }

    /** Its pearl landed there: as a player's, it is there (looking the same way), the fall forgotten, 5 damage. */
    void pearlLanded(Location to) {
        to.setYaw(body.getLocation().getYaw());
        to.setPitch(body.getLocation().getPitch());
        body.teleport(to);
        body.setFallDistance(0);
        body.damage(5, DamageSource.builder(DamageType.ENDER_PEARL).build());
        body.getWorld().playSound(to, Sound.ENTITY_PLAYER_TELEPORT, 1f, 1f);
    }

    private void throwTnt(LivingEntity t) {
        tnt--;
        tntCooldown = 120;
        Location eye = body.getEyeLocation();
        TNTPrimed bomb = body.getWorld().spawn(eye, TNTPrimed.class, b -> {
            b.setFuseTicks(30);
            b.setSource(body);
            b.setVelocity(t.getLocation().toVector().subtract(eye.toVector()).multiply(0.12).setY(0.35));
            bots.mark(b);
        });
        body.swingMainHand();
        body.getWorld().playSound(eye, Sound.ENTITY_TNT_PRIMED, 1f, 1f);
        bomb.getLocation();
    }

    /**
     * Starts eating a golden apple; the server finishes it as a player's (32 ticks of its own body's ticking, then
     * Regeneration II and Absorption). The apple counts as eaten only once the server took it ({@link #eat}).
     */
    void startEating() {
        lowerShield();
        drawTicks = 0;
        sprinting = false;
        eatTicks = 40;  // a safety limit; eating takes 32 ticks
        setHeld(ItemStack.of(Material.GOLDEN_APPLE));
        body.startUsingItem(EquipmentSlot.HAND);
    }

    /** Is it in the middle of eating a golden apple? */
    boolean eating() {
        return eatTicks > 0;
    }

    /**
     * A tick of eating: it backs off slowly. The bite is over once the server no longer has the apple in use, or at
     * the safety limit. Eaten only if the apple is gone from its hand - the server took it and gave its effects; else
     * the bite was cut short (another item in hand, the use cleared, or a body the server didn't tick - out of the
     * chunks that tick entities - so the 32 ticks never passed) and the apple is still there for the next try.
     */
    private void eat() {
        eatTicks--;
        if (target != null) {  // back off while eating, slowly (the apple is in use)
            Vector away = body.getLocation().toVector().subtract(target.getLocation().toVector()).setY(0);
            if (away.lengthSquared() > 1e-6) {
                steer(away.normalize().add(new Vector(-away.getZ(), 0, away.getX()).normalize().multiply(strafeDir * 0.5)),
                        WALK * USING_ITEM);
            }
        }
        boolean using = body.hasActiveItem();
        if (using && eatTicks > 0) {
            return;
        }
        eatTicks = 0;
        if (using) {
            body.clearActiveItem();
        }
        if (body.getEquipment().getItemInMainHand().isEmpty()) {
            gapples--;
            applesDone++;
            // its own effects: no bite starts while Regeneration is on, and no other food gives Regeneration II
            PotionEffect regen = body.getPotionEffect(PotionEffectType.REGENERATION);
            if (regen != null && regen.getAmplifier() >= 1 && body.hasPotionEffect(PotionEffectType.ABSORPTION)) {
                applesEaten++;
            }
        } else {
            bitesCut++;
        }
        setHeld(faction.weapon);
    }

    // ------------------------------------------------------------------ learning

    /** A look at how the player fights, every 5 ticks of a fight. */
    private void learn(Profiles.Profile p, Player pl, Vector dir, double d) {
        p.samples++;
        p.distance += (d - p.distance) * 0.02;
        Vector v = motion(0);
        double lateral = v.getX() * -dir.getZ() + v.getZ() * dir.getX();
        if (Math.abs(lateral) > 0.05) {
            if (lateral > 0) {
                p.strafeRight++;
            } else {
                p.strafeLeft++;
            }
        }
        if (d < 4 && !pl.isOnGround() && v.getY() > 0.2) {
            p.jumps++;
        }
        // running off hurt: low health and the gap growing
        if (++retreatWatch >= 4) {
            retreatWatch = 0;
            if (lastTargetDistance >= 0 && pl.getHealth() < 8 && d > lastTargetDistance + 2) {
                p.retreats++;
            }
            lastTargetDistance = d;
        }
    }

    // ------------------------------------------------------------------ the body

    /**
     * Out of the fight's range - out of sight, more than 6 blocks away or on another level - it walks the
     * Navigator's path to the target (an archer with the target in sight, in range and on its level shoots instead;
     * one below the target first gets up there). False when it fights from where it is: in reach, drawing a bow, or
     * with no way there.
     */
    private boolean navigate(LivingEntity t, double d) {
        if (drawTicks > 0 || inReach(t)) {
            return false;
        }
        boolean seen = body.hasLineOfSight(t), level = Math.abs(t.getY() - body.getY()) < 1.5;
        boolean close = seen && level && d < 6;
        boolean shooting = seen && level && archer() && d > 7;
        if (close || shooting) {
            return false;
        }
        Vector wp = nav.waypoint(bots.squad.goal(this, t));
        if (wp == null) {
            return false;
        }
        lowerShield();
        sprinting = true;
        face(wp.toLocation(world()).add(0, body.getEyeHeight(), 0), 30);
        nav.steer(wp, SPRINT);
        return true;
    }

    /** Does it fight from a distance: an archer, or the one covering its squad (with a ranged weapon)? */
    private boolean archer() {
        return faction.ranged != null && (faction.style == Faction.Style.ARCHER || bots.squad.covers(this));
    }

    /**
     * Goes to the place the squad gave it (sprinting when far, else walking) and waits there, watching the target.
     */
    private void hold(Location post, LivingEntity t) {
        lowerShield();
        drawTicks = 0;
        double far = horizontal(post);
        sprinting = far > 6;
        if (far < 1.5) {
            face(t.getEyeLocation(), 15);
            steer(new Vector(), 0);
            return;
        }
        Vector wp = nav.waypoint(post);
        Vector to = wp != null ? wp : post.toVector();
        face(to.toLocation(world()).add(0, body.getEyeHeight(), 0), 30);
        if (wp != null) {
            nav.steer(wp, sprinting ? SPRINT : WALK);
        } else {  // no way found: straight there, as far as it goes
            steer(to.subtract(body.getLocation().toVector()), sprinting ? SPRINT : WALK);
        }
    }

    private void move(Vector want, double speed, boolean jump) {
        Vector v = body.getVelocity();
        boolean ground = body.isOnGround();
        if (body.isInWater() || body.isInLava()) {
            v.setY(Math.max(v.getY(), 0.05));
        }
        if (speed <= 0 || want.lengthSquared() < 1e-6) {
            if (ground) {
                v.setX(v.getX() * 0.5).setZ(v.getZ() * 0.5);
            }
            body.setVelocity(v);
            return;
        }
        Vector h = want.clone().setY(0).normalize().multiply(speed);
        Location ahead = body.getLocation().add(h.clone().normalize().multiply(0.8));
        if (dangerous(ahead)) {  // no walking into lava or off a cliff
            h.multiply(0);
        }
        if (ground) {
            v.setX(h.getX()).setZ(h.getZ());
            if (jump && obstacle(ahead)) {
                v.setY(0.42);
            }
        } else {
            v.setX(v.getX() + (h.getX() - v.getX()) * 0.2).setZ(v.getZ() + (h.getZ() - v.getZ()) * 0.2);
        }
        body.setVelocity(v);
    }

    private static boolean obstacle(Location ahead) {
        Block feet = ahead.getBlock();
        return feet.isSolid() && !feet.getRelative(0, 1, 0).isSolid() && !feet.getRelative(0, 2, 0).isSolid();
    }

    private boolean dangerous(Location ahead) {
        Block b = ahead.getBlock();
        if (b.getType() == Material.LAVA || b.getRelative(0, -1, 0).getType() == Material.LAVA) {
            return true;
        }
        for (int k = 1; k <= 4; k++) {
            if (!b.getRelative(0, -k, 0).isPassable()) {
                return false;
            }
        }
        // a drop: only towards a target below
        return target == null || target.getY() >= body.getY() - 1;
    }

    void face(Location at, double maxTurn) {
        Location me = body.getEyeLocation();
        Vector to = at.toVector().subtract(me.toVector());
        float yaw = (float) Math.toDegrees(Math.atan2(-to.getX(), to.getZ()));
        float pitch = (float) Math.toDegrees(-Math.atan2(to.getY(), Math.hypot(to.getX(), to.getZ())));
        float cur = body.getLocation().getYaw();
        float diff = wrap(yaw - cur);
        float step = (float) Math.max(-maxTurn, Math.min(maxTurn, diff));
        float newYaw = cur + step;
        body.setRotation(newYaw, pitch);
        body.setBodyYaw(newYaw);
    }

    private static float wrap(float a) {
        a %= 360;
        if (a >= 180) a -= 360;
        if (a < -180) a += 360;
        return a;
    }

    /** Is the target's hitbox within its reach (would a player click now)? */
    boolean inReach(LivingEntity t) {
        Vector eye = body.getEyeLocation().toVector();
        BoundingBox bb = t.getBoundingBox();
        double x = Math.max(bb.getMinX(), Math.min(eye.getX(), bb.getMaxX()));
        double y = Math.max(bb.getMinY(), Math.min(eye.getY(), bb.getMaxY()));
        double z = Math.max(bb.getMinZ(), Math.min(eye.getZ(), bb.getMaxZ()));
        return eye.distanceSquared(new Vector(x, y, z)) <= reach * reach && body.hasLineOfSight(t);
    }

    /** Is its crosshair on the target's hitbox, within reach (a player's hit test)? */
    private boolean onTarget(LivingEntity t) {
        Location eye = body.getEyeLocation();
        BoundingBox bb = t.getBoundingBox();
        Vector from = eye.toVector();
        return (bb.contains(from) || bb.rayTrace(from, eye.getDirection(), reach) != null) && body.hasLineOfSight(t);
    }

    private double horizontal(Location l) {
        Location me = body.getLocation();
        return Math.hypot(l.getX() - me.getX(), l.getZ() - me.getZ());
    }

    void lowerShield() {
        if (shieldTicks > 0 || body.isHandRaised()) {
            shieldTicks = 0;
            body.clearActiveItem();
        }
    }

    /** Puts an item in the main hand; like a player's, a new item starts its attack charge from zero. */
    void setHeld(ItemStack item) {
        if (item == null) {
            return;
        }
        if (held == null || held.getType() != item.getType()) {
            held = item.clone();
            EntityEquipment eq = body.getEquipment();
            eq.setItemInMainHand(held);
            attackTicker = 0;
        }
    }

    /** Ticks until its swing is fully charged. */
    int ticksToCharge() {
        return Math.max(0, cooldownTicks(held) - attackTicker);
    }

    static boolean isRanged(ItemStack i) {
        return i != null && (i.getType() == Material.BOW || i.getType() == Material.CROSSBOW || i.getType() == Material.TRIDENT);
    }

    static boolean isAxe(ItemStack i) {
        return i != null && i.getData(DataComponentTypes.WEAPON) != null
                && i.getData(DataComponentTypes.WEAPON).disableBlockingForSeconds() > 0;
    }

    static int level(ItemStack i, Enchantment e) {
        return i == null ? 0 : i.getEnchantmentLevel(e);
    }

    // ------------------------------------------------------------------ a player's weapon maths

    /**
     * A player's attribute with this item in the main hand: the player's base value and the item's own modifiers
     * (vanilla order: add, then multiply the base, then multiply the total), plus {@code add} (potion effects).
     */
    private static double attribute(ItemStack i, Attribute a, double base, double add) {
        double sum = base + add, mulBase = 0, mulTotal = 1;
        ItemAttributeModifiers mods = i == null ? null : i.getData(DataComponentTypes.ATTRIBUTE_MODIFIERS);
        if (mods != null) {
            for (ItemAttributeModifiers.Entry e : mods.modifiers()) {
                if (!e.attribute().equals(a) || !e.getGroup().test(EquipmentSlot.HAND)) {
                    continue;
                }
                AttributeModifier m = e.modifier();
                switch (m.getOperation()) {
                    case ADD_NUMBER -> sum += m.getAmount();
                    case ADD_SCALAR -> mulBase += m.getAmount();
                    case MULTIPLY_SCALAR_1 -> mulTotal *= 1 + m.getAmount();
                }
            }
        }
        return (sum + sum * mulBase) * mulTotal;
    }

    /** A player's attack damage with this item (base 1), with Strength (+3 a level) and Weakness (-4 a level). */
    static double attackDamage(ItemStack i, LivingEntity holder) {
        double effects = 0;
        if (holder != null) {
            PotionEffect s = holder.getPotionEffect(PotionEffectType.STRENGTH), w = holder.getPotionEffect(PotionEffectType.WEAKNESS);
            effects += s == null ? 0 : 3 * (s.getAmplifier() + 1);
            effects -= w == null ? 0 : 4 * (w.getAmplifier() + 1);
        }
        return Math.max(0, attribute(i, Attribute.ATTACK_DAMAGE, 1, effects));
    }

    /** The enchantments' extra damage against this kind of target: sharpness, smite, bane of arthropods, impaling. */
    static double enchantBonus(ItemStack i, EntityType type) {
        int sharp = level(i, Enchantment.SHARPNESS);
        double bonus = sharp > 0 ? 0.5 * sharp + 0.5 : 0;
        if (Tag.ENTITY_TYPES_SENSITIVE_TO_SMITE.isTagged(type)) {
            bonus += 2.5 * level(i, Enchantment.SMITE);
        }
        if (Tag.ENTITY_TYPES_SENSITIVE_TO_BANE_OF_ARTHROPODS.isTagged(type)) {
            bonus += 2.5 * level(i, Enchantment.BANE_OF_ARTHROPODS);
        }
        if (Tag.ENTITY_TYPES_SENSITIVE_TO_IMPALING.isTagged(type)) {
            bonus += 2.5 * level(i, Enchantment.IMPALING);
        }
        return bonus;
    }

    /** A weapon's full-charge hit on an ordinary target, as a player's (attack damage and sharpness). */
    static double damage(ItemStack i) {
        int sharp = level(i, Enchantment.SHARPNESS);
        return attackDamage(i, null) + (sharp > 0 ? 0.5 * sharp + 0.5 : 0);
    }

    /** Ticks a player's swing takes to charge with this item: 20 / attack speed (base 4). */
    private static double attackDelay(ItemStack i) {
        return 20 / Math.max(0.05, attribute(i, Attribute.ATTACK_SPEED, 4, 0));
    }

    /** Whole ticks until a full charge (a player's attack counts as full from half a tick before the delay). */
    static int cooldownTicks(ItemStack i) {
        return (int) Math.ceil(attackDelay(i) - 0.5);
    }

    Component displayName() {
        return Component.text(name, faction.color);
    }

    World world() {
        return body.getWorld();
    }
}
