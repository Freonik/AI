package cz.ai;

import net.kyori.adventure.text.Component;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.damage.DamageSource;
import org.bukkit.damage.DamageType;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.AbstractArrow;
import org.bukkit.entity.Arrow;
import org.bukkit.entity.EnderPearl;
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
 * pearls - and picks its tactics from what the faction's bots learnt about that player.
 */
final class Bot {

    private static final double REACH = 3.0;
    private static final double WALK = 0.2, SPRINT = 0.28;

    final Faction faction;
    final Mannequin body;
    final String name;
    private final Bots bots;
    private final Location home;
    private final Navigator nav;
    /** how it passes for a player when at peace */
    final Humanizer human;

    /** whom it fights right now */
    LivingEntity target;
    /** players who attacked it, and until when it stays angry with them (ms) */
    private final java.util.Map<UUID, Long> angry = new java.util.HashMap<>();
    /** a target set from outside (/ai spar), fought whatever the reputation */
    LivingEntity forced;

    private int cooldown;            // ticks until a full-strength hit
    private int age;
    private int strafeDir = 1, strafeTimer;
    private int shieldTicks;
    private int eatTicks;
    private int drawTicks;
    private int pearlCooldown, tntCooldown, rangedCooldown;
    private int wtap;                // ticks of backing off after a sprint hit
    private boolean sprinting;
    private boolean critPlanned;
    private int gapples, pearls, tnt;
    private Location lastPos;
    private int stuckTicks;
    private Vector wander;
    private int wanderTimer;
    private double lastTargetDistance = -1;
    private int retreatWatch;
    private ItemStack held;          // what is in the main hand (weapon, axe, bow...)

    /** for /ai spar */
    int hitsDone, critsDone, ticksFighting;

    Bot(Bots bots, Faction faction, Mannequin body, String name) {
        this.bots = bots;
        this.faction = faction;
        this.body = body;
        this.name = name;
        this.home = body.getLocation();
        this.gapples = faction.gapples;
        this.pearls = faction.pearls;
        this.tnt = faction.tnt;
        this.held = Faction.copy(faction.weapon);
        this.lastPos = home.clone();
        this.nav = new Navigator(body);
        this.human = new Humanizer(bots, this);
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

    // ------------------------------------------------------------------ every tick

    void tick() {
        age++;
        cooldown = Math.max(0, cooldown - 1);
        pearlCooldown = Math.max(0, pearlCooldown - 1);
        tntCooldown = Math.max(0, tntCooldown - 1);
        rangedCooldown = Math.max(0, rangedCooldown - 1);
        trackStuck();
        LivingEntity t = forced != null && forced.isValid() && !forced.isDead() ? forced : bots.pickTarget(this);
        if (t != target) {
            if (t instanceof Player p) {
                bots.profiles.of(p.getUniqueId()).fights++;
            }
            if (t != null) {
                human.fightStarts();
            }
            target = t;
            lastTargetDistance = -1;
            critPlanned = false;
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
            boolean wanted = target != null && horizontal(target.getLocation()) > 2.5;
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

    // ------------------------------------------------------------------ war

    private void fight(LivingEntity t) {
        Profiles.Profile p = t instanceof Player pl ? bots.profiles.of(pl.getUniqueId()) : null;
        double conf = p == null ? 0 : p.confidence();
        double skill = faction.skill;
        ThreadLocalRandom r = ThreadLocalRandom.current();
        Location me = body.getLocation();
        double d = horizontal(t.getLocation());
        Vector toTarget = t.getLocation().toVector().subtract(me.toVector()).setY(0);
        Vector dir = toTarget.lengthSquared() < 1e-6 ? new Vector(1, 0, 0) : toTarget.clone().normalize();
        Vector side = new Vector(-dir.getZ(), 0, dir.getX());
        boolean targetBlocking = t instanceof Player pl && pl.isBlocking();
        boolean targetDrawing = t instanceof Player pl && pl.isHandRaised() && isRanged(pl.getActiveItem());

        if (p != null && age % 5 == 0) {
            learn(p, (Player) t, dir, d);
        }

        // golden apple when it gets low and has a moment
        if (body.getHealth() < 8 && gapples > 0 && (d > 4 || cooldown > 8)) {
            startEating();
            return;
        }
        // a pearl after a target that runs off (sooner against a player known to run)
        double pearlAt = 18 - 8 * (p == null ? 0 : p.retreatRate() * conf);
        if (pearls > 0 && pearlCooldown == 0 && d > pearlAt && d < 45 && body.hasLineOfSight(t)) {
            throwPearl(t);
        }
        // TNT for the chaotic ones
        if (faction.style == Faction.Style.CHAOS && tnt > 0 && tntCooldown == 0 && d > 3 && d < 9 && r.nextDouble() < 0.05) {
            throwTnt(t);
        }

        if (navigate(t, d)) {
            return;
        }

        // ranged: archers at a distance, others now and then against someone out of reach
        boolean useRanged = faction.ranged != null && rangedCooldown == 0 && (
                (faction.style == Faction.Style.ARCHER && d > 7)
                        || (d > 10 && r.nextDouble() < 0.02)
                        || (cantReach() && d < 30)
                        || drawTicks > 0);
        if (useRanged) {
            shoot(t, d, dir, side, p);
            return;
        }
        drawTicks = 0;

        // melee: an axe against a raised shield (and as the main weapon against a shield user)
        boolean axe = faction.axe != null && (targetBlocking || (p != null && p.shieldRate() * conf > 0.45));
        setHeld(axe ? faction.axe : faction.weapon);
        face(aimPoint(t), 25 + 45 * skill);

        // the shield: up while the target's swing is charged or it draws a bow, down just before our own hit
        boolean hasShield = faction.offhand != null && faction.offhand.getType() == Material.SHIELD;
        if (hasShield) {
            boolean threat = (t instanceof Player pl && pl.getAttackCooldown() > 0.85 && d < 4.2)
                    || (targetDrawing && d > 5);
            double blockSkill = skill * (0.35 + 0.5 * (p == null ? 0.3 : p.critRate() * conf + 0.2));
            if (shieldTicks > 0) {
                shieldTicks--;
                if (shieldTicks == 0 || cooldown <= 2 || !threat) {
                    lowerShield();
                }
            } else if (threat && cooldown > 4 && r.nextDouble() < blockSkill * 0.25) {
                body.startUsingItem(EquipmentSlot.OFF_HAND);
                shieldTicks = 8 + r.nextInt(10);
            }
        }

        // where to go: in, around (strafing), and a step back after a sprint hit
        if (--strafeTimer <= 0) {
            double bias = p == null ? 0 : p.strafeBias() * conf;
            strafeDir = bias > 0.3 ? -1 : bias < -0.3 ? 1 : (r.nextBoolean() ? 1 : -1);
            strafeTimer = 15 + r.nextInt(30);
        }
        double keep = 2.6 + (p != null && p.spamRate() * conf > 0.5 ? 0.4 : 0);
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
            sprinting = true;
        } else {
            want = side.clone().multiply(strafeDir).add(dir.clone().multiply(d < keep - 0.5 ? -0.5 : 0.2));
            speed = SPRINT * 0.85;
        }
        if (shieldTicks > 0) {
            speed *= 0.4;  // walking with a raised shield is slow
            sprinting = false;
        }

        // a jump for a critical hit when the swing is nearly charged
        double critChance = 0.35 + 0.6 * skill;
        if (!critPlanned && body.isOnGround() && cooldown <= 5 && d < REACH + 1.2 && shieldTicks == 0
                && r.nextDouble() < critChance) {
            critPlanned = true;
            Vector v = body.getVelocity();
            body.setVelocity(v.setY(0.42));
        }
        move(want, speed, true);

        // the hit: full charge, in reach, target not still invulnerable; falling for a crit when one was planned
        if (cooldown == 0 && inReach(t) && t.getNoDamageTicks() <= 10 && shieldTicks == 0) {
            boolean falling = !body.isOnGround() && body.getVelocity().getY() < -0.05;
            boolean rising = !body.isOnGround() && body.getVelocity().getY() >= -0.05;
            if (critPlanned && rising && d < REACH) {
                return;  // wait for the top of the jump
            }
            hit(t, falling, targetBlocking && axe, p);
        }
    }

    private void hit(LivingEntity t, boolean crit, boolean breakShield, Profiles.Profile p) {
        ItemStack w = held;
        double dmg = damage(w);
        if (crit) {
            dmg *= 1.5;
            critsDone++;
        }
        body.swingMainHand();
        if (breakShield && t instanceof Player pl) {
            pl.setCooldown(Material.SHIELD, 100);
            pl.clearActiveItem();
            t.getWorld().playSound(t.getLocation(), Sound.ITEM_SHIELD_BREAK, 1f, 1f);
        }
        boolean blocked = t instanceof Player pl && pl.isBlocking();
        double before = t.getHealth();
        DamageSource src = DamageSource.builder(DamageType.MOB_ATTACK).withCausingEntity(body).withDirectEntity(body).build();
        t.damage(dmg, src);
        if (sprinting && !blocked) {
            Vector away = t.getLocation().toVector().subtract(body.getLocation().toVector());
            t.knockback(0.5, -away.getX(), -away.getZ());
            wtap = 3 + ThreadLocalRandom.current().nextInt(3);
        }
        int fire = level(w, Enchantment.FIRE_ASPECT);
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
        if (p != null) {
            if (blocked) {
                p.blocked++;
            } else if (t.getHealth() < before || t.isDead()) {
                p.hitsTaken++;
            }
        }
        hitsDone++;
        cooldown = cooldownTicks(w);
        critPlanned = false;
        sprinting = false;
    }

    // ------------------------------------------------------------------ the extras

    private void shoot(LivingEntity t, double d, Vector dir, Vector side, Profiles.Profile p) {
        lowerShield();
        setHeld(faction.ranged);
        boolean crossbow = faction.ranged.getType() == Material.CROSSBOW;
        int draw = crossbow ? Math.max(5, 25 - 5 * level(faction.ranged, Enchantment.QUICK_CHARGE)) : 20;
        face(aimPoint(t), 30 + 40 * faction.skill);
        if (drawTicks == 0) {
            body.startUsingItem(EquipmentSlot.HAND);
        }
        drawTicks++;
        // keep a distance while drawing, sideways
        Vector want = side.clone().multiply(strafeDir).add(dir.clone().multiply(d < 8 ? -0.6 : d > 18 ? 0.6 : 0));
        move(want, WALK, true);
        if (drawTicks < draw) {
            return;
        }
        body.clearActiveItem();
        drawTicks = 0;
        rangedCooldown = crossbow ? 15 : 8;
        int arrows = crossbow && level(faction.ranged, Enchantment.MULTISHOT) > 0 ? 3 : 1;
        double speed = crossbow ? 3.15 : 3.0;
        for (int i = 0; i < arrows; i++) {
            Vector v = lead(t, speed);
            if (i > 0) {
                v.rotateAroundY(Math.toRadians(i == 1 ? 10 : -10));
            }
            Arrow a = body.launchProjectile(Arrow.class, v);
            a.setShooter(body);
            a.setPickupStatus(AbstractArrow.PickupStatus.DISALLOWED);
            a.setDamage(2.0 + 0.5 * level(faction.ranged, Enchantment.POWER) + (level(faction.ranged, Enchantment.POWER) > 0 ? 0.5 : 0));
            a.setCritical(true);
            if (level(faction.ranged, Enchantment.FLAME) > 0) {
                a.setFireTicks(100);
            }
        }
        body.getWorld().playSound(body.getLocation(), crossbow ? Sound.ITEM_CROSSBOW_SHOOT : Sound.ENTITY_ARROW_SHOOT, 1f, 1f);
    }

    /** Where to send a projectile of that speed to meet the target (its motion and the drop). */
    private Vector lead(LivingEntity t, double speed) {
        Location from = body.getEyeLocation();
        Vector aim = t.getLocation().add(0, t.getHeight() * 0.6, 0).toVector();
        double dist = aim.distance(from.toVector());
        double ticks = dist / speed;
        aim.add(t.getVelocity().clone().setY(0).multiply(ticks * (0.6 + 0.4 * faction.skill)));
        aim.add(new Vector(0, 0.025 * ticks * ticks, 0));  // gravity
        double miss = (1 - faction.skill) * 0.08 * dist / 10;
        ThreadLocalRandom r = ThreadLocalRandom.current();
        aim.add(new Vector(r.nextGaussian() * miss, r.nextGaussian() * miss, r.nextGaussian() * miss));
        return aim.subtract(from.toVector()).normalize().multiply(speed);
    }

    private void throwPearl(LivingEntity t) {
        pearls--;
        pearlCooldown = 200;
        Vector v = lead(t, 1.5);
        EnderPearl pearl = body.launchProjectile(EnderPearl.class, v);
        pearl.setShooter(body);
        bots.pearlOf(pearl, this);
        body.swingMainHand();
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

    private void startEating() {
        lowerShield();
        drawTicks = 0;
        gapples--;
        eatTicks = 32;
        setHeld(ItemStack.of(Material.GOLDEN_APPLE));
        body.startUsingItem(EquipmentSlot.HAND);
    }

    private void eat() {
        eatTicks--;
        if (target != null) {  // back off while eating
            Vector away = body.getLocation().toVector().subtract(target.getLocation().toVector()).setY(0);
            if (away.lengthSquared() > 1e-6) {
                move(away.normalize().add(new Vector(-away.getZ(), 0, away.getX()).normalize().multiply(strafeDir * 0.5)), WALK, true);
            }
        }
        if (eatTicks % 4 == 0) {
            body.getWorld().playSound(body.getLocation(), Sound.ENTITY_GENERIC_EAT, 0.6f, 1f);
        }
        if (eatTicks == 0) {
            body.clearActiveItem();
            body.addPotionEffect(new PotionEffect(PotionEffectType.REGENERATION, 100, 1));
            body.addPotionEffect(new PotionEffect(PotionEffectType.ABSORPTION, 2400, 0));
            body.getWorld().playSound(body.getLocation(), Sound.ENTITY_PLAYER_BURP, 0.6f, 1f);
            setHeld(faction.weapon);
        }
    }

    // ------------------------------------------------------------------ learning

    /** A look at how the player fights, every 5 ticks of a fight. */
    private void learn(Profiles.Profile p, Player pl, Vector dir, double d) {
        p.samples++;
        p.distance += (d - p.distance) * 0.02;
        Vector v = pl.getVelocity();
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
        boolean shooting = seen && level && faction.style == Faction.Style.ARCHER && faction.ranged != null && d > 7;
        if (close || shooting) {
            return false;
        }
        Vector wp = nav.waypoint(t.getLocation());
        if (wp == null) {
            return false;
        }
        lowerShield();
        sprinting = true;
        face(wp.toLocation(world()).add(0, body.getEyeHeight(), 0), 30);
        nav.steer(wp, SPRINT);
        return true;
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

    private void face(Location at, double maxTurn) {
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

    private Location aimPoint(LivingEntity t) {
        return t.getLocation().add(0, t.getHeight() * 0.8, 0);
    }

    private boolean inReach(LivingEntity t) {
        Vector eye = body.getEyeLocation().toVector();
        BoundingBox bb = t.getBoundingBox();
        double x = Math.max(bb.getMinX(), Math.min(eye.getX(), bb.getMaxX()));
        double y = Math.max(bb.getMinY(), Math.min(eye.getY(), bb.getMaxY()));
        double z = Math.max(bb.getMinZ(), Math.min(eye.getZ(), bb.getMaxZ()));
        return eye.distanceSquared(new Vector(x, y, z)) <= REACH * REACH && body.hasLineOfSight(t);
    }

    private double horizontal(Location l) {
        Location me = body.getLocation();
        return Math.hypot(l.getX() - me.getX(), l.getZ() - me.getZ());
    }

    private void lowerShield() {
        if (shieldTicks > 0 || body.isHandRaised()) {
            shieldTicks = 0;
            body.clearActiveItem();
        }
    }

    private void setHeld(ItemStack item) {
        if (item == null) {
            return;
        }
        if (held == null || held.getType() != item.getType()) {
            held = item.clone();
            EntityEquipment eq = body.getEquipment();
            eq.setItemInMainHand(held);
        }
    }

    static boolean isRanged(ItemStack i) {
        return i != null && (i.getType() == Material.BOW || i.getType() == Material.CROSSBOW || i.getType() == Material.TRIDENT);
    }

    static int level(ItemStack i, Enchantment e) {
        return i == null ? 0 : i.getEnchantmentLevel(e);
    }

    /** A weapon's hit, as a player's (base damage of the item, sharpness). */
    static double damage(ItemStack i) {
        if (i == null) {
            return 1;
        }
        String n = i.getType().name();
        double base;
        if (n.endsWith("_SWORD")) {
            base = n.startsWith("NETHERITE") ? 8 : n.startsWith("DIAMOND") ? 7 : n.startsWith("IRON") ? 6
                    : n.startsWith("STONE") || n.startsWith("COPPER") ? 5 : 4;
        } else if (n.endsWith("_AXE")) {
            base = n.startsWith("NETHERITE") ? 10 : n.startsWith("DIAMOND") || n.startsWith("IRON") ? 9
                    : n.startsWith("STONE") || n.startsWith("COPPER") ? 9 : 7;
        } else if (n.equals("MACE")) {
            base = 6;
        } else if (n.equals("TRIDENT")) {
            base = 9;
        } else {
            base = 1;
        }
        int sharp = level(i, Enchantment.SHARPNESS);
        return base + (sharp > 0 ? 0.5 * sharp + 0.5 : 0);
    }

    /** Ticks a weapon needs to recharge, as a player's. */
    static int cooldownTicks(ItemStack i) {
        if (i == null) {
            return 5;
        }
        String n = i.getType().name();
        if (n.endsWith("_SWORD")) return 13;
        if (n.equals("NETHERITE_AXE") || n.equals("DIAMOND_AXE")) return 20;
        if (n.endsWith("_AXE")) return n.startsWith("IRON") ? 23 : 25;
        if (n.equals("TRIDENT")) return 18;
        if (n.equals("MACE")) return 34;
        return 5;
    }

    Component displayName() {
        return Component.text(name, faction.color);
    }

    World world() {
        return body.getWorld();
    }
}
