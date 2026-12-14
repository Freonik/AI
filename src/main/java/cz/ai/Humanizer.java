package cz.ai;

import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Sound;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.entity.Mannequin;
import org.bukkit.entity.Player;
import org.bukkit.entity.Pose;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.util.Vector;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * What makes a bot at peace pass for a player: it walks somewhere, pauses, and walks on with a little drift in its
 * path, sprint-jumps on longer ways, sneaks now and then, looks around and at the players near it with a turning head
 * (eased, never snapping), switches between the things on its hotbar and eats when it is hurt or has run a lot. After
 * killing a player it sometimes crouch-spams or stands a moment over them, and after a fight it sometimes says
 * something short and friendly in chat ("gg"). Bot asks it every tick of peace what to do ({@link #idle()}); Bot keeps
 * the walking itself.
 */
final class Humanizer {

    enum Gait { STAND, SNEAK, WALK, SPRINT }

    /** One tick of peace: where to walk (any length, flat), how, whether to jump, and what to hold. */
    record Step(Vector direction, Gait gait, boolean jump, ItemStack item) {
    }

    /** chat after a fight: short, friendly, never an insult */
    private static final String[] AFTER_KILL = {"gg", "gg", "gg wp", "gf", "nice try", "close one", "good fight", "wp"};
    private static final String[] AFTER_DEATH = {"gg", "gg", "gg wp", "nice", "wp", "lol", "damn", "nice one", "gf"};

    private static final Material[] FOODS = {Material.BREAD, Material.COOKED_BEEF, Material.COOKED_PORKCHOP,
            Material.GOLDEN_CARROT, Material.BAKED_POTATO, Material.COOKED_CHICKEN};
    private static final Material[] BLOCKS = {Material.COBBLESTONE, Material.OAK_PLANKS, Material.COBBLED_DEEPSLATE,
            Material.SPRUCE_PLANKS, Material.DIRT};
    private static final Material[] TOOLS = {Material.IRON_PICKAXE, Material.DIAMOND_PICKAXE, Material.STONE_PICKAXE,
            Material.IRON_SHOVEL};

    /** a mannequin can only be shown crouching if the game lets mannequins take that pose */
    private static final boolean CAN_CROUCH = Mannequin.validPoses().contains(Pose.SNEAKING);

    private final Bots bots;
    private final Bot bot;
    private final Location home;
    /** what it carries: its weapon first, then food, a block, a tool and the rest of its kit */
    private final List<ItemStack> hotbar = new ArrayList<>();
    private final ItemStack food;
    private ItemStack holding;
    private int itemTimer;

    private Location goal;
    private boolean trip;            // a longer way: sprint-jumping
    private int goalTimer;
    private double sway, swayTarget; // radians the path drifts off the straight line
    private int swayTimer;

    private int pause;               // ticks of standing still
    private int sneak;               // ticks of sneaking
    private int crouchSpam;          // ticks of crouching up and down
    private Location spot;           // where it looks while pausing after a kill
    private boolean crouched;
    private int eating;
    private int hunger;
    private float glanceYaw, glancePitch;
    private int glanceTimer;
    private boolean watching;        // follows the player near it with its eyes while walking
    private int watchTimer;
    private UUID noticed;

    Humanizer(Bots bots, Bot bot) {
        this.bots = bots;
        this.bot = bot;
        this.home = bot.body.getLocation();
        ThreadLocalRandom r = ThreadLocalRandom.current();
        Faction f = bot.faction;
        if (f.weapon != null) {
            hotbar.add(Faction.copy(f.weapon));
        }
        food = ItemStack.of(FOODS[r.nextInt(FOODS.length)], 1 + r.nextInt(32));
        hotbar.add(food);
        hotbar.add(ItemStack.of(BLOCKS[r.nextInt(BLOCKS.length)], 16 + r.nextInt(49)));
        hotbar.add(ItemStack.of(TOOLS[r.nextInt(TOOLS.length)]));
        if (f.axe != null) {
            hotbar.add(Faction.copy(f.axe));
        }
        if (f.ranged != null) {
            hotbar.add(Faction.copy(f.ranged));
        }
        if (f.pearls > 0) {
            hotbar.add(ItemStack.of(Material.ENDER_PEARL, Math.min(16, f.pearls)));
        }
        holding = hotbar.getFirst();
        itemTimer = 100 + r.nextInt(300);
    }

    // ------------------------------------------------------------------ every tick of peace

    Step idle() {
        ThreadLocalRandom r = ThreadLocalRandom.current();
        Location me = bot.body.getLocation();
        Player near = bots.nearestPlayer(me, 8);
        notice(near, r);
        switchItems(r);

        if (eating > 0) {
            return eat(near);
        }
        if (crouchSpam > 0) {
            crouchSpam--;
            crouch(crouchSpam > 0 && (crouchSpam / 3) % 2 == 0);
            look(spot != null ? spot : near != null ? near.getEyeLocation() : null, r);
            return stand();
        }
        if (pause > 0) {
            pause--;
            crouch(sneak > 0 && --sneak > 0);
            look(spot != null ? spot : near != null ? near.getEyeLocation() : null, r);
            if (pause == 0) {
                spot = null;
            }
            return stand();
        }
        spot = null;
        if (hungry() && r.nextInt(100) == 0) {
            eating = 24 + r.nextInt(6);  // done before the food would really be eaten up (32 ticks)
            holding = food;
            return eat(near);
        }

        // where to: a spot near by, now and then a longer way; standing a moment when it gets there
        if (goal == null || goal.getWorld() != me.getWorld() || --goalTimer <= 0 || flat(goal, me) < 1.5) {
            boolean arrived = goal != null && flat(goal, me) < 1.5;
            newGoal(me, r);
            if (arrived && r.nextBoolean()) {
                pause = 20 + r.nextInt(80);
                return stand();
            }
        }
        if (r.nextInt(900) == 0) {  // stops for no reason, like people do
            pause = 15 + r.nextInt(40);
        }
        if (sneak > 0) {
            sneak--;
        } else if (r.nextInt(700) == 0) {
            sneak = 20 + r.nextInt(60);
        }
        crouch(sneak > 0);

        Vector to = goal.toVector().subtract(me.toVector()).setY(0);
        double dist = to.length();
        if (dist < 1e-3) {
            return stand();
        }
        if (--swayTimer <= 0) {
            swayTarget = Math.toRadians(r.nextGaussian() * 18);
            swayTimer = 20 + r.nextInt(40);
        }
        sway += (swayTarget - sway) * 0.08;
        Vector dir = to.normalize().rotateAroundY(sway * Math.min(1, dist / 6));
        Gait gait = sneak > 0 ? Gait.SNEAK : trip && dist > 5 ? Gait.SPRINT : Gait.WALK;
        hunger += gait == Gait.SPRINT ? 4 : 1;

        // eyes: where it goes, or the player near it now and then
        if (--watchTimer <= 0) {
            watching = r.nextInt(3) > 0;
            watchTimer = 30 + r.nextInt(80);
        }
        if (near != null && watching) {
            look(near.getEyeLocation(), r);
        } else {
            turn((float) Math.toDegrees(Math.atan2(-dir.getX(), dir.getZ())), gait == Gait.SPRINT ? 4 : 10, r);
        }
        return new Step(dir, gait, gait == Gait.SPRINT, holding);
    }

    /** Where it walks to (null before its first walk); Bot finds the way there with its Navigator. */
    Location goal() {
        return goal;
    }

    /** It starts fighting: whatever it was doing stops (standing up, the food away). */
    void fightStarts() {
        if (eating > 0) {
            eating = 0;
            bot.body.clearActiveItem();
        }
        pause = 0;
        sneak = 0;
        crouchSpam = 0;
        spot = null;
        crouch(false);
    }

    /** It killed a player: now and then a crouch spam over them or a moment's look, maybe a "gg". */
    void killed(Player victim) {
        ThreadLocalRandom r = ThreadLocalRandom.current();
        spot = victim.getLocation();
        int roll = r.nextInt(10);
        if (roll < 3) {
            crouchSpam = 15 + r.nextInt(20);
        } else if (roll < 8) {
            pause = 20 + r.nextInt(50);
        }
        say(AFTER_KILL, r);
    }

    /** A player killed it: maybe a "gg" from the grave, like players do. */
    void died() {
        say(AFTER_DEATH, ThreadLocalRandom.current());
    }

    // ------------------------------------------------------------------ the parts

    private Step stand() {
        return new Step(new Vector(), crouched ? Gait.SNEAK : Gait.STAND, false, holding);
    }

    /** A player comes near: it often stops to look at them, sometimes with a crouch or two to say hello. */
    private void notice(Player near, ThreadLocalRandom r) {
        if (near == null) {
            noticed = null;
            return;
        }
        if (!near.getUniqueId().equals(noticed)) {
            noticed = near.getUniqueId();
            if (r.nextInt(5) < 3) {
                pause = Math.max(pause, 30 + r.nextInt(70));
            }
            if (r.nextInt(6) == 0) {
                crouchSpam = 12;
            }
        }
    }

    private void switchItems(ThreadLocalRandom r) {
        if (eating > 0 || --itemTimer > 0) {
            return;
        }
        itemTimer = 100 + r.nextInt(400);
        holding = r.nextInt(3) == 0 ? hotbar.get(r.nextInt(hotbar.size())) : hotbar.getFirst();
    }

    private boolean hungry() {
        AttributeInstance max = bot.body.getAttribute(Attribute.MAX_HEALTH);
        return hunger > 3000 || (max != null && bot.body.getHealth() < max.getValue() * 0.75);
    }

    private Step eat(Player near) {
        eating--;
        if (!bot.body.isHandRaised() && bot.body.getEquipment().getItemInMainHand().getType() == food.getType()) {
            bot.body.startUsingItem(EquipmentSlot.HAND);  // the food is in hand from the tick before
        }
        ThreadLocalRandom r = ThreadLocalRandom.current();
        if (near != null) {
            look(near.getEyeLocation(), r);
        } else {
            turn(bot.body.getLocation().getYaw(), 25, r);
        }
        if (eating == 0) {
            bot.body.clearActiveItem();
            bot.body.getWorld().playSound(bot.body.getLocation(), Sound.ENTITY_PLAYER_BURP, 0.5f, 1f);
            AttributeInstance max = bot.body.getAttribute(Attribute.MAX_HEALTH);
            if (max != null && bot.body.getHealth() < max.getValue()) {
                bot.body.addPotionEffect(new PotionEffect(PotionEffectType.REGENERATION, 100, 0));
            }
            hunger = 0;
            holding = hotbar.getFirst();
        }
        return new Step(new Vector(), Gait.STAND, false, food);
    }

    private void newGoal(Location me, ThreadLocalRandom r) {
        trip = r.nextInt(4) == 0;
        double reach = trip ? r.nextDouble(16, 28) : r.nextDouble(4, 10);
        double a = r.nextDouble(Math.PI * 2);
        Location g = me.clone().add(Math.cos(a) * reach, 0, Math.sin(a) * reach);
        if (flat(g, home) > 24) {  // not too far from where it came: back that way
            g = home.clone().add(r.nextDouble(-8, 8), 0, r.nextDouble(-8, 8));
        }
        goal = g;
        goalTimer = (int) (flat(g, me) * (trip ? 6 : 12)) + 40;
    }

    private void crouch(boolean on) {
        if (on == crouched) {
            return;
        }
        crouched = on;
        bot.body.setSneaking(on);
        if (CAN_CROUCH) {  // a fixed pose, or the game stands it back up
            bot.body.setPose(on ? Pose.SNEAKING : Pose.STANDING, on);
        }
    }

    /** Looks at a point, or around (now here, now there) when there is nothing to look at. */
    private void look(Location at, ThreadLocalRandom r) {
        if (at == null) {
            if (--glanceTimer <= 0) {
                glanceYaw = bot.body.getBodyYaw() + (float) (r.nextGaussian() * 50);
                glancePitch = (float) Math.max(-30, Math.min(40, 5 + r.nextGaussian() * 14));
                glanceTimer = 20 + r.nextInt(70);
            }
            turn(glanceYaw, glancePitch, r);
            return;
        }
        Vector to = at.toVector().subtract(bot.body.getEyeLocation().toVector());
        float yaw = (float) Math.toDegrees(Math.atan2(-to.getX(), to.getZ()));
        float pitch = (float) Math.toDegrees(-Math.atan2(to.getY(), Math.hypot(to.getX(), to.getZ())));
        turn(yaw, pitch, r);
    }

    /** Turns the head a part of the way there each tick - fast at first, slowing down - with a little hand tremor. */
    private void turn(float yaw, float pitch, ThreadLocalRandom r) {
        Location l = bot.body.getLocation();
        float dy = wrap(yaw - l.getYaw()), dp = pitch - l.getPitch();
        float stepYaw = clamp(dy * 0.2f, 16) + (float) r.nextGaussian() * 0.3f;
        float stepPitch = clamp(dp * 0.15f, 8) + (float) r.nextGaussian() * 0.2f;
        bot.body.setRotation(l.getYaw() + stepYaw, Math.max(-90, Math.min(90, l.getPitch() + stepPitch)));
    }

    private void say(String[] lines, ThreadLocalRandom r) {
        long now = System.currentTimeMillis();
        if (r.nextDouble() >= bots.chatChance || now < bots.quietUntil) {
            return;
        }
        bots.quietUntil = now + 20_000;  // one bot at a time, not a chorus
        String line = lines[r.nextInt(lines.length)];
        Component name = bots.lookLikePlayers ? Component.text(bot.name) : bot.displayName();
        // a moment to type it, then as a player's chat line ("<name> gg")
        Bukkit.getScheduler().runTaskLater(bots.plugin, () ->
                Bukkit.broadcast(Component.translatable("chat.type.text", name, Component.text(line))), 20 + r.nextInt(50));
    }

    private static double flat(Location a, Location b) {
        return Math.hypot(a.getX() - b.getX(), a.getZ() - b.getZ());
    }

    private static float clamp(float v, float max) {
        return Math.max(-max, Math.min(max, v));
    }

    private static float wrap(float a) {
        a %= 360;
        if (a >= 180) a -= 360;
        if (a < -180) a += 360;
        return a;
    }
}
