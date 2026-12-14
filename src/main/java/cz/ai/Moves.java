package cz.ai;

import io.papermc.paper.datacomponent.DataComponentTypes;
import io.papermc.paper.datacomponent.item.AttackRange;
import io.papermc.paper.datacomponent.item.KineticWeapon;
import io.papermc.paper.datacomponent.item.PotionContents;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.Levelled;
import org.bukkit.damage.DamageSource;
import org.bukkit.damage.DamageType;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.AbstractArrow;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Mannequin;
import org.bukkit.entity.SplashPotion;
import org.bukkit.entity.WindCharge;
import org.bukkit.inventory.EntityEquipment;
import org.bukkit.inventory.ItemStack;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.potion.PotionType;
import org.bukkit.util.BoundingBox;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Vector;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * The techniques top 26.x players use, each on its own and only as good as the bot's {@link Bot#skill}:
 * <ul>
 * <li>the wind charge and mace smash: a wind charge at its own feet throws it up, it comes down on the target with
 * the mace - the smash bonus for the fall as the game counts it ({@link #smashBonus});</li>
 * <li>the spear: the charge (sprinting at the target with it lowered, damage from the speed it closes in at) and the
 * jab (a hit from further away than a sword's), with the item's own numbers;</li>
 * <li>the water clutch: water poured where it is about to land after a fall, picked up again (never in the nether or
 * the Underworld, where water boils away);</li>
 * <li>towering up to a target perched on blocks, and taking the tower down afterwards;</li>
 * <li>a sidestep out of the way of an arrow coming at it;</li>
 * <li>rushing a target that is eating or drawing a bow (it can't hit back meanwhile);</li>
 * <li>splash potions of healing and strength, and a totem of undying in the off hand when it gets low.</li>
 * </ul>
 * The items come from the faction's optional gear (all off by default) or from /ai move. The bot asks it every tick:
 * {@link #reflexes()} (in a fight or not) and {@link #fight} (in a fight); true means the move has the body this tick.
 */
final class Moves {

    /** a mace's smash needs more than this fall (MaceItem.SMASH_ATTACK_FALL_THRESHOLD) */
    private static final double SMASH_FALL = 1.5;
    /** a player's reach for placing blocks and pouring buckets */
    private static final double BLOCK_REACH = 4.5;

    private final Bot bot;
    private final Mannequin body;

    /** the kit: the faction's optional gear, or what /ai move hands out */
    ItemStack mace, spear, blocks;
    int windCharges, healing, strength, totems;
    boolean water;

    private int windCooldown, potionCooldown, spearCooldown, smashPrep;
    /** ticks since the wind charge threw it up (-1: not smashing) */
    private int smashTicks = -1;
    private double launchY;
    private boolean swung;
    /** ticks into a spear charge (-1: not charging) */
    private int chargeTicks = -1;
    private int lastStab = -100;
    private int age;
    private Vector lastAt, lastTargetAt, motion = new Vector(), targetMotion = new Vector();
    private LivingEntity lastTarget;
    private Block poured;
    private int pouredTicks;
    private boolean fumbled;
    private final Deque<Block> tower = new ArrayDeque<>();
    private Vector dodge;
    private int dodgeTicks;
    private final Set<UUID> arrowsSeen = new HashSet<>();
    private boolean rushing;
    private boolean totemOut;
    private ItemStack keptOffhand;

    /** for /ai move */
    int smashes, clutches, towered, dodges, rushes, potions, totemsUsed, jabs, stabs;
    double bestSmash;

    Moves(Bot bot) {
        this.bot = bot;
        this.body = bot.body;
        Faction f = bot.faction;
        this.mace = Faction.copy(f.mace);
        this.spear = Faction.copy(f.spear);
        this.blocks = Faction.copy(f.blocks);
        this.windCharges = f.windCharges;
        this.healing = f.healingPotions;
        this.strength = f.strengthPotions;
        this.totems = f.totems;
        this.water = f.waterBucket;
    }

    // ------------------------------------------------------------------ every tick

    /** The reflexes, in a fight or not: the totem, the water clutch, the tower, a sidestep. */
    boolean reflexes() {
        age++;
        windCooldown = Math.max(0, windCooldown - 1);
        potionCooldown = Math.max(0, potionCooldown - 1);
        spearCooldown = Math.max(0, spearCooldown - 1);
        Vector at = body.getLocation().toVector();
        motion = lastAt == null ? new Vector() : at.clone().subtract(lastAt);
        lastAt = at;
        LivingEntity t = bot.target;
        if (t != null && t == lastTarget) {
            targetMotion = t.getLocation().toVector().subtract(lastTargetAt);
        } else {
            targetMotion = new Vector();
        }
        lastTarget = t;
        lastTargetAt = t == null ? null : t.getLocation().toVector();
        if (t == null) {
            smashTicks = -1;
            chargeTicks = -1;
        }
        totem();
        keepTower(t);
        return clutch() || dodge(t);
    }

    /** The fight's moves, before the bot's own fighting; true when one has the body this tick. */
    boolean fight(LivingEntity t, double d) {
        return potions(d) || smash(t, d) || tower(t, d) || spear(t, d) || rush(t, d);
    }

    /** Takes away what it put into the world: its water and its tower. */
    void cleanup() {
        pickUp();
        while (!tower.isEmpty()) {
            removeBlock(tower.pop());
        }
    }

    /** How the moves went, for /ai move: only what happened. */
    String report() {
        StringBuilder sb = new StringBuilder();
        add(sb, "smashes", smashes);
        if (smashes > 0) {
            sb.append(String.format(Locale.ROOT, " (best %.1f)", bestSmash));
        }
        add(sb, "spear charges", stabs);
        add(sb, "jabs", jabs);
        add(sb, "clutches", clutches);
        add(sb, "towered", towered);
        add(sb, "dodges", dodges);
        add(sb, "rushes", rushes);
        add(sb, "potions", potions);
        add(sb, "totems", totemsUsed);
        return sb.toString();
    }

    private static void add(StringBuilder sb, String what, int n) {
        if (n > 0) {
            sb.append(", ").append(what).append(' ').append(n);
        }
    }

    /** Blocks of its tower still standing, and its water if still there (both 0 after {@link #cleanup}). */
    int leftInWorld() {
        int n = 0;
        for (Block b : tower) {
            n += blocks != null && b.getType() == blocks.getType() ? 1 : 0;
        }
        return n + (poured != null && poured.getType() == Material.WATER ? 1 : 0);
    }

    // ------------------------------------------------------------------ wind charge and mace smash

    /**
     * The mace's smash bonus for a hit with this weapon, as MaceItem.getAttackDamageBonus: only a mace, only after a
     * fall of more than 1.5 blocks and not gliding; 4 a block for the first 3 blocks, 2 a block for the next 5, 1 a
     * block beyond, plus density's 0.5 a level a block. The game adds it to the charge-scaled damage before the crit
     * multiplier (so a falling, fully charged smash is also a crit), and it isn't scaled by the charge.
     */
    static double smashBonus(ItemStack weapon, LivingEntity attacker) {
        double fall = attacker.getFallDistance();
        if (weapon == null || weapon.getType() != Material.MACE || fall <= SMASH_FALL || attacker.isGliding()) {
            return 0;
        }
        double bonus = fall <= 3 ? 4 * fall : fall <= 8 ? 12 + 2 * (fall - 3) : 22 + fall - 8;
        return bonus + 0.5 * Bot.level(weapon, Enchantment.DENSITY) * fall;
    }

    /**
     * A smash hit home (MaceItem.hurtEnemy): it stops falling, its fall is forgotten (no fall damage after a smash
     * that landed), the ground shakes, and everyone else within 3.5 blocks of the target is thrown back - twice as
     * hard after a fall of more than 5 blocks.
     */
    void smashed(LivingEntity t, double damage) {
        double fall = body.getFallDistance();
        body.setVelocity(body.getVelocity().setY(0.01));
        body.setFallDistance(0);
        World w = body.getWorld();
        w.playSound(body.getLocation(), !t.isOnGround() ? Sound.ITEM_MACE_SMASH_AIR
                : fall > 5 ? Sound.ITEM_MACE_SMASH_GROUND_HEAVY : Sound.ITEM_MACE_SMASH_GROUND, 1f, 1f);
        w.spawnParticle(Particle.EXPLOSION, t.getLocation(), 1);
        for (Entity e : t.getNearbyEntities(3.5, 3.5, 3.5)) {
            if (!(e instanceof LivingEntity near) || near == body || bot.bots.of(near) != null) {
                continue;  // not itself, and not its own side
            }
            Vector dir = near.getLocation().toVector().subtract(t.getLocation().toVector());
            double resist = 0;
            AttributeInstance kr = near.getAttribute(Attribute.KNOCKBACK_RESISTANCE);
            if (kr != null) {
                resist = kr.getValue();
            }
            double power = (3.5 - dir.length()) * 0.7 * (fall > 5 ? 2 : 1) * (1 - resist);
            if (power > 0 && dir.lengthSquared() > 1e-6) {
                Vector push = dir.normalize().multiply(power);
                near.setVelocity(near.getVelocity().add(new Vector(push.getX(), 0.7, push.getZ())));
            }
        }
        smashes++;
        bestSmash = Math.max(bestSmash, damage);
        smashTicks = -1;
    }

    /**
     * With a mace and wind charges, a skilled bot (0.6 and up) close to a target on its level: mace in hand, it
     * steps in, and once the mace will be charged by the time it comes down it throws a wind charge at its feet
     * (the blast throws it some 7 blocks up), drifts over the target and hits on the way down.
     */
    private boolean smash(LivingEntity t, double d) {
        if (smashTicks >= 0) {
            return fall(t);
        }
        boolean able = mace != null && windCharges > 0 && windCooldown == 0 && bot.skill >= 0.6
                && body.isOnGround() && !body.isInWater() && Math.abs(t.getY() - body.getY()) < 1.5
                && d < 7 && body.hasLineOfSight(t) && headroom(9);
        if (!able) {
            smashPrep = 0;
            return false;
        }
        bot.lowerShield();
        bot.setHeld(mace);
        bot.face(bot.aimPoint(t), 25 + 45 * bot.skill);
        Vector dir = flat(t.getLocation().toVector().subtract(body.getLocation().toVector()));
        if (++smashPrep > 60) {  // it doesn't work out: later
            smashPrep = 0;
            windCooldown = 100;
            return false;
        }
        // the flight up and down takes about 25 ticks: launch once the mace is charged by then
        if (d > 4.5 || bot.ticksToCharge() > 22) {
            bot.steer(d > 3 ? dir : dir.clone().multiply(-1), d > 3 ? Bot.SPRINT : Bot.WALK);
            return true;
        }
        Location feet = body.getLocation();
        WindCharge charge = body.getWorld().spawn(feet.clone().add(0, 0.25, 0), WindCharge.class, c -> c.setShooter(body));
        charge.explode();  // where a wind charge thrown at its feet would burst
        windCharges--;
        windCooldown = 10 + (int) Math.round(80 * (1.2 - bot.skill));  // the item's 0.5 s, and a pause between smashes
        body.swingMainHand();
        body.getWorld().playSound(feet, Sound.ENTITY_WIND_CHARGE_THROW, 1f, 1f);
        // the step it takes into the throw: enough to drift over the target on the way up and down
        body.setVelocity(body.getVelocity().add(dir.multiply(Math.min(d, 4) / 12)));
        launchY = feet.getY();
        bot.sprinting = false;  // a crit needs the sprint let go
        smashTicks = 0;
        smashPrep = 0;
        swung = false;
        return true;
    }

    /** In the air after the wind charge: steers over the target, hits it coming down. */
    private boolean fall(LivingEntity t) {
        smashTicks++;
        bot.face(bot.aimPoint(t), 40);
        Vector to = flat(t.getLocation().toVector().subtract(body.getLocation().toVector()));
        if (to.lengthSquared() > 0.04) {  // a player's air control
            body.setVelocity(body.getVelocity().add(to.normalize().multiply(0.02)));
        }
        boolean falling = body.getVelocity().getY() < 0 && body.getFallDistance() > SMASH_FALL;
        // the smash bonus doesn't care about the charge: a full one is still better (a crit), unless it falls past
        boolean last = body.getY() - t.getY() < 1.5;
        if (!swung && falling && bot.inReach(t) && (bot.charge(0.5f) > 0.9f || last)
                && t.getNoDamageTicks() <= t.getMaximumNoDamageTicks() / 2) {
            swung = true;
            bot.swing(t);  // a hit ends the smash (smashed); a miss falls on
            return true;
        }
        // missed: the game spares a player the fall back from their own wind charge (its impulse's impact position)
        if (body.getVelocity().getY() < 0 && body.getY() < launchY + 0.5) {
            body.setFallDistance((float) Math.max(0, launchY - body.getY()));
        }
        if (smashTicks > 3 && (body.isOnGround() || body.isInWater()) || smashTicks > 80) {
            smashTicks = -1;
        }
        return true;
    }

    /** Is there that much room above its head? */
    private boolean headroom(int blocks) {
        Block head = body.getLocation().getBlock().getRelative(0, 1, 0);
        for (int k = 1; k <= blocks; k++) {
            if (!head.getRelative(0, k, 0).isPassable()) {
                return false;
            }
        }
        return true;
    }

    // ------------------------------------------------------------------ spear

    /**
     * The spear's two attacks, with the item's own numbers (its kinetic_weapon, piercing_weapon and attack_range
     * components), its reach scaled like the bot's (reach / a player's 3.0).
     * <p>
     * The charge (from 0.4 skill): from 5-14 blocks away it sprints at the target with the spear lowered; after the
     * spear's delay, as long as the conditions hold (a player's: its own speed along its look and the speed it closes
     * in at), every target in its reach along the look is hit for 1 + floor(closing speed in blocks a second x the
     * spear's damage multiplier) (KineticWeapon.damageEntities), with knockback while it is fast enough; the same
     * target again only after the contact cooldown.
     * <p>
     * The jab: with the target between the spear's minimum and maximum reach - too far for a sword - it keeps that
     * distance and jabs at full charge (a spear needs a full one): the attack damage scaled by the charge plus the
     * enchantments, knockback, never a crit (Player.stabAttack).
     */
    private boolean spear(LivingEntity t, double d) {
        if (spear == null) {
            return false;
        }
        KineticWeapon kinetic = spear.getData(DataComponentTypes.KINETIC_WEAPON);
        AttackRange range = spear.getData(DataComponentTypes.ATTACK_RANGE);
        double scale = bot.reach / 3.0;
        double min = (range == null ? 2.0 : range.minReach()) * scale, max = (range == null ? 4.5 : range.maxReach()) * scale;
        double margin = range == null ? 0.125 : range.hitboxMargin();
        boolean level = Math.abs(t.getY() - body.getY()) < 1.5 && body.hasLineOfSight(t);
        if (chargeTicks < 0 && kinetic != null && kinetic.damageConditions() != null && spearCooldown == 0
                && bot.skill >= 0.4 && level && d > 5 && d < 14 && body.isOnGround()) {
            chargeTicks = 0;
            body.getWorld().playSound(body.getLocation(), Sound.ITEM_SPEAR_USE, 1f, 1f);
        }
        if (chargeTicks >= 0) {
            return charge(t, d, kinetic, min, max, margin);
        }
        if (!level || d < min || d > max + 0.5) {
            return false;
        }
        bot.lowerShield();
        bot.setHeld(spear);
        bot.face(bot.aimPoint(t), 25 + 45 * bot.skill);
        Vector dir = flat(t.getLocation().toVector().subtract(body.getLocation().toVector()));
        Vector side = new Vector(-dir.getZ(), 0, dir.getX());
        double keep = (min + max) / 2;
        bot.steer(side.multiply(0.8).add(dir.clone().multiply(d > keep ? 0.5 : -0.5)), Bot.SPRINT * 0.85);
        if (bot.charge(0.5f) >= 1f && lookHits(t, min, max, margin)) {
            jab(t);
        }
        return true;
    }

    private boolean charge(LivingEntity t, double d, KineticWeapon kinetic, double min, double max, double margin) {
        int used = chargeTicks++ - kinetic.delayTicks();
        KineticWeapon.Condition dmg = kinetic.damageConditions(), kb = kinetic.knockbackConditions();
        if (used > dmg.maxDurationTicks() || d > 16 || d < min || t.isDead()) {  // over, or run past
            chargeTicks = -1;
            spearCooldown = 40;
            return false;
        }
        bot.lowerShield();
        bot.setHeld(spear);
        bot.sprinting = true;
        bot.face(bot.aimPoint(t), 25 + 45 * bot.skill);
        bot.steer(flat(t.getLocation().toVector().subtract(body.getLocation().toVector())), Bot.SPRINT);
        if (used < 0 || age - lastStab < kinetic.contactCooldownTicks() || !lookHits(t, min, max, margin)) {
            return true;
        }
        // speeds in blocks a second along its look, as KineticWeapon.getMotion; a player's thresholds (factor 1)
        Vector look = body.getEyeLocation().getDirection();
        double own = look.dot(motion.clone().multiply(20));
        double closing = Math.max(0, own - look.dot(targetMotion.clone().multiply(20)));
        boolean hurts = test(dmg, used, own, closing), knocks = test(kb, used, own, closing);
        if (!hurts && !knocks) {
            return true;
        }
        lastStab = age;
        if (hurts) {
            double damage = 1 + Math.floor(closing * kinetic.damageMultiplier()) + Bot.enchantBonus(spear, t.getType());
            t.damage(damage, source(DamageType.SPEAR));
        }
        if (knocks) {
            knockback(t);
        }
        body.getWorld().playSound(body.getLocation(), Sound.ITEM_SPEAR_HIT, 1f, 1f);
        stabs++;
        return true;
    }

    private static boolean test(KineticWeapon.Condition c, int used, double own, double closing) {
        return c != null && used <= c.maxDurationTicks() && own >= c.minSpeed() && closing >= c.minRelativeSpeed();
    }

    private void jab(LivingEntity t) {
        float scale = bot.charge(0.5f);
        bot.attackTicker = 0;
        body.swingMainHand();
        double damage = Bot.attackDamage(spear, body) * (0.2 + scale * scale * 0.8) + Bot.enchantBonus(spear, t.getType()) * scale;
        double health = t.getHealth();
        t.damage(damage, source(DamageType.SPEAR));
        if (t.isDead() || t.getHealth() < health) {
            knockback(t);
        }
        body.getWorld().playSound(body.getLocation(), Sound.ITEM_SPEAR_ATTACK, 1f, 1f);
        jabs++;
    }

    /** A spear's knockback: 0.4 plus the knockback enchantment, half of it as the push (Player.causeExtraKnockback). */
    private void knockback(LivingEntity t) {
        double yaw = Math.toRadians(body.getLocation().getYaw());
        t.knockback((0.4 + Bot.level(spear, Enchantment.KNOCKBACK)) * 0.5, Math.sin(yaw), -Math.cos(yaw));
    }

    /** Does its look run into the target's hitbox (grown by the margin) between min and max blocks from its eyes? */
    private boolean lookHits(LivingEntity t, double min, double max, double margin) {
        Location eye = body.getEyeLocation();
        BoundingBox bb = t.getBoundingBox().expand(margin);
        RayTraceResult hit = bb.rayTrace(eye.toVector(), eye.getDirection(), max);
        return hit != null && hit.getHitPosition().distance(eye.toVector()) >= min && body.hasLineOfSight(t);
    }

    private DamageSource source(DamageType type) {
        return DamageSource.builder(type).withCausingEntity(body).withDirectEntity(body).build();
    }

    // ------------------------------------------------------------------ water clutch

    /**
     * Falling far enough to get hurt, with a water bucket, outside the nether: as the floor it will land on comes
     * within a player's reach, it looks down and pours water there (the fall ends in water, no damage); a few ticks
     * after landing it scoops the water up again. A less skilled bot sometimes fumbles it (from 0.5 skill only).
     */
    private boolean clutch() {
        if (poured != null) {
            pouredTicks++;
            boolean landed = body.isOnGround() || body.isInWater();
            if (landed && pouredTicks >= 3 + Math.round(6 * (1 - bot.skill)) || pouredTicks > 60) {
                pickUp();
            }
            return false;
        }
        if (body.isOnGround() || body.isInWater()) {
            fumbled = false;
            return false;
        }
        if (!water || fumbled || smashTicks >= 0 || bot.skill < 0.5 || body.getWorld().getEnvironment() == World.Environment.NETHER
                || body.getVelocity().getY() > -0.3) {
            return false;
        }
        Block feet = body.getLocation().getBlock();
        for (int k = 1; k <= 6; k++) {
            Block floor = feet.getRelative(0, -k, 0);
            if (floor.isLiquid()) {
                return false;  // it lands in water (or lava) anyway
            }
            if (floor.isPassable()) {
                continue;
            }
            Block cell = floor.getRelative(BlockFace.UP);
            double drop = body.getLocation().getY() - (floor.getY() + 1);
            Location top = cell.getLocation().add(0.5, 0, 0.5);
            // fall damage starts past 3 blocks; the floor has to be in reach first
            if (!cell.isEmpty() || body.getFallDistance() + drop <= 3.5 || body.getEyeLocation().distance(top) > BLOCK_REACH) {
                return false;
            }
            if (ThreadLocalRandom.current().nextDouble() < 0.6 * (1 - bot.skill)) {
                fumbled = true;  // too late this time
                return false;
            }
            bot.setHeld(ItemStack.of(Material.WATER_BUCKET));
            body.setRotation(body.getLocation().getYaw(), 90);
            body.swingMainHand();
            cell.setType(Material.WATER);
            poured = cell;
            pouredTicks = 0;
            clutches++;
            body.getWorld().playSound(top, Sound.ITEM_BUCKET_EMPTY, 1f, 1f);
            bot.setHeld(ItemStack.of(Material.BUCKET));
            return true;
        }
        return false;
    }

    /** Scoops its water up again (if it is still the source it poured). */
    private void pickUp() {
        if (poured == null) {
            return;
        }
        if (poured.getType() == Material.WATER && poured.getBlockData() instanceof Levelled l && l.getLevel() == 0) {
            poured.setType(Material.AIR);
            body.getWorld().playSound(poured.getLocation(), Sound.ITEM_BUCKET_FILL, 1f, 1f);
            bot.setHeld(ItemStack.of(Material.WATER_BUCKET));
        }
        poured = null;
    }

    // ------------------------------------------------------------------ towering

    /**
     * A target out of reach on top of blocks (a pillar, a ledge): with blocks of its own, a bot from 0.5 skill goes
     * next to it and towers up - jump, a block under its feet at the top of the jump - until it is on their level.
     */
    private boolean tower(LivingEntity t, double d) {
        if (blocks == null || bot.skill < 0.5 || t.getY() - body.getY() <= 1
                || t.getY() - body.getY() <= 2.5 && tower.isEmpty()
                || t.getLocation().subtract(0, 0.2, 0).getBlock().isPassable() || d > 6) {
            return false;
        }
        if (tower.size() >= Math.min(blocks.getAmount(), 16) || !headroom(2)) {
            return false;  // out of blocks or room: the bow, then
        }
        bot.lowerShield();
        bot.face(bot.aimPoint(t), 30);
        Vector to = flat(t.getLocation().toVector().subtract(body.getLocation().toVector()));
        if (tower.isEmpty() && d > 2.2) {  // first next to them
            bot.steer(to, Bot.SPRINT);
            return true;
        }
        Block cell = body.getLocation().getBlock();
        Vector center = cell.getLocation().add(0.5, 0, 0.5).toVector().subtract(body.getLocation().toVector()).setY(0);
        if (body.isOnGround()) {
            if (center.lengthSquared() > 0.04) {
                bot.steer(center, Bot.WALK * 0.5);
            } else {
                body.setVelocity(new Vector(0, 0.42, 0));  // jump straight up
            }
            return true;
        }
        // its feet above the block it jumped from: a block there (the jump's top is 1.25 up)
        Block below = body.getLocation().subtract(0, 1, 0).getBlock();
        if (below.isEmpty() && body.getY() - below.getY() >= 1.0) {
            bot.setHeld(blocks);
            body.setRotation(body.getLocation().getYaw(), 90);
            body.swingMainHand();
            below.setType(blocks.getType());
            tower.push(below);
            towered++;
            body.getWorld().playSound(below.getLocation(), Sound.BLOCK_STONE_PLACE, 1f, 1f);
        }
        return true;
    }

    /**
     * Its tower comes down when it is done with it: all at once if it has left it (knocked off, walked off), else block
     * by block from the top while it stands on it with no target above any more.
     */
    private void keepTower(LivingEntity t) {
        if (tower.isEmpty() || age % 6 != 0) {
            return;
        }
        Block top = tower.peek();
        Location me = body.getLocation();
        boolean on = Math.abs(me.getX() - (top.getX() + 0.5)) < 0.9 && Math.abs(me.getZ() - (top.getZ() + 0.5)) < 0.9
                && me.getY() >= top.getY() + 0.5;
        if (!on) {
            cleanup();
        } else if ((t == null || t.getY() < me.getY() - 1.5) && body.isOnGround()) {
            removeBlock(tower.pop());  // a step down
        }
    }

    private void removeBlock(Block b) {
        if (blocks != null && b.getType() == blocks.getType()) {
            b.setType(Material.AIR);
            b.getWorld().playSound(b.getLocation(), Sound.BLOCK_STONE_BREAK, 1f, 1f);
        }
    }

    // ------------------------------------------------------------------ arrows

    /**
     * An arrow on its way to it (followed tick by tick with the arrow's drag and gravity): a skilled bot (0.5 and up)
     * notices it once it has flown the bot's reaction time and steps aside, away from where it will pass - if it is
     * still in time. Not while its shield is up.
     */
    private boolean dodge(LivingEntity t) {
        if (dodgeTicks > 0) {
            dodgeTicks--;
            if (t != null) {
                bot.face(bot.aimPoint(t), 30);
            }
            Vector v = body.getVelocity();
            body.setVelocity(body.isOnGround() ? dodge.clone().multiply(Bot.SPRINT).setY(v.getY())
                    : v.add(dodge.clone().multiply(0.026)));
            return true;
        }
        if (bot.skill < 0.5 || body.isHandRaised()) {
            return false;
        }
        Vector me = body.getLocation().toVector().add(new Vector(0, body.getHeight() / 2, 0));
        for (Entity e : body.getNearbyEntities(32, 16, 32)) {
            if (!(e instanceof AbstractArrow a) || a.isInBlock() || a.getShooter() == body || arrowsSeen.contains(a.getUniqueId())
                    || a.getTicksLived() < bot.reaction()) {
                continue;
            }
            Vector p = a.getLocation().toVector(), v = a.getVelocity(), closest = null;
            int when = 0;
            double best = Double.MAX_VALUE;
            for (int k = 1; k <= 20; k++) {  // an arrow's flight: moves, then drag 0.99 and gravity 0.05
                p.add(v);
                v.multiply(0.99).setY(v.getY() - 0.05);
                double dist = p.distanceSquared(me);
                if (dist < best) {
                    best = dist;
                    closest = p.clone();
                    when = k;
                }
            }
            if (closest == null || best > 1.2 * 1.2) {
                continue;  // a miss anyway
            }
            arrowsSeen.add(a.getUniqueId());
            if (arrowsSeen.size() > 64) {
                arrowsSeen.clear();
            }
            if (when < 2 || ThreadLocalRandom.current().nextDouble() > bot.skill) {
                continue;  // too late, or it didn't see it
            }
            Vector fly = a.getVelocity().setY(0);
            Vector side = new Vector(-fly.getZ(), 0, fly.getX());
            if (side.lengthSquared() < 1e-6) {
                continue;
            }
            side.normalize();
            double off = me.clone().subtract(closest).dot(side);
            dodge = side.multiply(off > 0.05 ? 1 : off < -0.05 ? -1 : ThreadLocalRandom.current().nextBoolean() ? 1 : -1);
            dodgeTicks = Math.min(when, 6);
            dodges++;
            return true;
        }
        return false;
    }

    // ------------------------------------------------------------------ rushing

    /**
     * A target eating or drawing a bow can't hit back: a bot from 0.4 skill sees it after its reaction time and runs
     * straight in (no strafing, no shield) until it is in reach; the bot's own swing does the rest.
     */
    private boolean rush(LivingEntity t, double d) {
        ItemStack using = t.isHandRaised() ? t.getActiveItem() : null;
        boolean open = using != null && (using.hasData(DataComponentTypes.CONSUMABLE) || Bot.isRanged(using))
                && t.getActiveItemUsedTime() >= bot.reaction();
        if (!open || bot.skill < 0.4 || bot.faction.style == Faction.Style.ARCHER || d > 16 || bot.inReach(t)
                || !body.hasLineOfSight(t)) {
            rushing = false;
            return false;
        }
        if (!rushing) {
            rushes++;
            rushing = true;
        }
        bot.lowerShield();
        bot.sprinting = true;
        bot.face(bot.aimPoint(t), 25 + 45 * bot.skill);
        bot.steer(flat(t.getLocation().toVector().subtract(body.getLocation().toVector())), Bot.SPRINT);
        return true;
    }

    // ------------------------------------------------------------------ potions and totems

    /**
     * Splash potions thrown at its own feet (the whole effect): healing (II) when it gets low - a skilled bot a
     * little sooner - and strength (I) when it hasn't got it and the target is close, but not within the splash.
     */
    private boolean potions(double d) {
        if (potionCooldown > 0) {
            return false;
        }
        PotionType type = healing > 0 && body.getHealth() <= 6 + 3 * bot.skill ? PotionType.STRONG_HEALING
                : strength > 0 && d > 4.5 && d < 12 && !body.hasPotionEffect(PotionEffectType.STRENGTH) ? PotionType.STRENGTH : null;
        if (type == null) {
            return false;
        }
        if (type == PotionType.STRONG_HEALING) {
            healing--;
        } else {
            strength--;
        }
        bot.lowerShield();
        body.setRotation(body.getLocation().getYaw(), 90);
        ItemStack item = ItemStack.of(Material.SPLASH_POTION);
        item.setData(DataComponentTypes.POTION_CONTENTS, PotionContents.potionContents().potion(type).build());
        SplashPotion thrown = body.launchProjectile(SplashPotion.class, new Vector(0, -0.5, 0));
        thrown.setItem(item);
        body.swingMainHand();
        body.getWorld().playSound(body.getLocation(), Sound.ENTITY_SPLASH_POTION_THROW, 1f, 1f);
        potionCooldown = 20;
        potions++;
        return true;
    }

    /**
     * A totem of undying in the off hand (instead of the shield) once it gets low - the game itself then saves it
     * from a death, as a player's; after one pops, the next one, after its reaction time. Healthy again, the shield
     * goes back and the totem back into the bag. A golden apple being eaten meanwhile isn't interrupted.
     */
    private void totem() {
        EntityEquipment eq = body.getEquipment();
        ItemStack off = eq.getItemInOffHand();
        if (off.getType() == Material.TOTEM_OF_UNDYING) {
            if (body.getHealth() >= 16) {
                eq.setItemInOffHand(keptOffhand);
                keptOffhand = null;
                totemOut = false;
                totems++;
            }
            return;
        }
        if (totemOut) {  // it popped
            totemOut = false;
            totemsUsed++;
        }
        if (totems == 0 || body.getHealth() >= 6 + 6 * bot.skill || age % Math.max(1, bot.reaction()) != 0) {
            if (keptOffhand != null && totems == 0) {
                eq.setItemInOffHand(keptOffhand);
                keptOffhand = null;
            }
            return;
        }
        if (!bot.eating()) {  // a raised shield goes down first; a bite goes on (the apple is in the other hand)
            bot.lowerShield();
        }
        if (keptOffhand == null && !off.isEmpty()) {
            keptOffhand = off.clone();
        }
        eq.setItemInOffHand(ItemStack.of(Material.TOTEM_OF_UNDYING));
        totems--;
        totemOut = true;
    }

    private static Vector flat(Vector v) {
        v.setY(0);
        return v.lengthSquared() < 1e-6 ? new Vector(1, 0, 0) : v.normalize();
    }
}
