package cz.ai;

import io.papermc.paper.datacomponent.DataComponentTypes;
import io.papermc.paper.datacomponent.item.Weapon;
import io.papermc.paper.event.entity.EntityKnockbackEvent;
import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.damage.DamageSource;
import org.bukkit.damage.DamageType;
import org.bukkit.entity.EnderPearl;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.entity.EntityShootBowEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.entity.ProjectileHitEvent;
import org.bukkit.event.entity.ProjectileLaunchEvent;
import org.bukkit.event.player.PlayerItemConsumeEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * Watches how players treat the bots (reputation: first hits, cheese, kills, insults) and how they fight (the
 * profiles the bots learn from), and the bots' own pearls and TNT.
 */
final class Rules implements Listener {

    private final JavaPlugin plugin;
    private final Bots bots;

    Rules(JavaPlugin plugin, Bots bots) {
        this.plugin = plugin;
        this.bots = bots;
    }

    /** player -> when they last placed a block (ms) */
    private final java.util.Map<UUID, Long> lastPlace = new java.util.HashMap<>();

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlace(org.bukkit.event.block.BlockPlaceEvent e) {
        lastPlace.put(e.getPlayer().getUniqueId(), System.currentTimeMillis());
    }

    @EventHandler
    public void onQuit(org.bukkit.event.player.PlayerQuitEvent e) {
        lastPlace.remove(e.getPlayer().getUniqueId());
    }

    private double rep(String key, double def) {
        return plugin.getConfig().getDouble("reputation." + key, def);
    }

    private boolean fighting(Player p) {
        for (Bot b : bots.all()) {
            if (b.target != null && b.target.getUniqueId().equals(p.getUniqueId())) {
                return true;
            }
        }
        return false;
    }

    private static Player playerBehind(Entity damager) {
        if (damager instanceof Player p) {
            return p;
        }
        if (damager instanceof Projectile pr && pr.getShooter() instanceof Player p) {
            return p;
        }
        return null;
    }

    // ------------------------------------------------------------------ hits

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onHit(EntityDamageByEntityEvent e) {
        Bot victim = bots.of(e.getEntity());
        Entity damager = e.getDamager();
        Bot shooterBot = damager instanceof Projectile pr && pr.getShooter() instanceof Entity s ? bots.of(s) : bots.of(damager);
        // bots don't hurt each other (stray arrows, TNT) - except two set on each other (/ai duel)
        if (victim != null && (shooterBot != null || bots.marked(damager))) {
            if (shooterBot == null || victim.forced != shooterBot.body) {
                e.setCancelled(true);
            }
            return;
        }
        if (victim == null) {
            return;
        }
        Player p = playerBehind(damager);
        if (p == null) {
            return;
        }
        UUID id = p.getUniqueId();
        // first hit: the player started it
        if (victim.target != p && !victim.angryAt(p) && !bots.hostile(p, victim)) {
            bots.reputation.add(id, victim.faction.id, rep("first-hit", -40), "first hit");
        }
        // cheese: hitting a bot from up on blocks they placed themselves (pillaring) - not just a bot stuck on terrain
        Long placed = lastPlace.get(id);
        if (victim.targetAbove() && placed != null && System.currentTimeMillis() - placed < 15_000
                && bots.reputation.cheeseCounts(id)) {
            bots.reputation.add(id, victim.faction.id, rep("cheese", -10), "cheese");
        }
        // the faction's bots nearby stand by their own
        for (Bot b : bots.all()) {
            if (b.faction == victim.faction && b.world() == victim.world()
                    && b.body.getLocation().distanceSquared(victim.body.getLocation()) < 32 * 32) {
                b.angerAt(p, 60);
            }
        }
        // learning: how this player hits
        if (damager instanceof Player) {
            Profiles.Profile prof = bots.profiles.of(id);
            prof.hits++;
            if (e.isCritical()) {
                prof.crits++;
            }
            if (p.isSprinting()) {
                prof.sprintHits++;
            }
            Material hand = p.getInventory().getItemInMainHand().getType();
            if (hand.name().endsWith("_AXE")) {
                prof.axeHits++;
            }
            if (e.getDamage() < Bot.damage(p.getInventory().getItemInMainHand()) * 0.7 && !e.isCritical()) {
                prof.spamming++;
            }
        }
    }

    /** A bot hurt by the world while a player fights it: lava, fire, suffocation, falling blocks - cheese. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onWorldHurt(EntityDamageEvent e) {
        Bot b = bots.of(e.getEntity());
        if (b == null || e instanceof EntityDamageByEntityEvent) {
            return;
        }
        boolean trap = switch (e.getCause()) {
            case LAVA, SUFFOCATION, DROWNING, FALLING_BLOCK, CONTACT, HOT_FLOOR, BLOCK_EXPLOSION, CAMPFIRE, FREEZE -> true;
            default -> false;
        };
        if (trap && b.target instanceof Player p && p.getLocation().distanceSquared(b.body.getLocation()) < 16 * 16
                && bots.reputation.cheeseCounts(p.getUniqueId())) {
            bots.reputation.add(p.getUniqueId(), b.faction.id, rep("cheese", -10), "trap");
        }
    }

    /**
     * A bot's raised shield caught a hit from a weapon that disables blocking (an axe): the shield goes down for the
     * weapon's time, as a player's would (the server only does that for players).
     */
    @SuppressWarnings("deprecation")  // DamageModifier.BLOCKING is the only way to see that the shield caught it
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onShieldHit(EntityDamageByEntityEvent e) {
        Bot b = bots.of(e.getEntity());
        if (b == null || !(e.getDamager() instanceof LivingEntity attacker) || attacker.getEquipment() == null
                || e.getDamage(EntityDamageEvent.DamageModifier.BLOCKING) >= 0) {
            return;
        }
        Weapon w = attacker.getEquipment().getItemInMainHand().getData(DataComponentTypes.WEAPON);
        if (w != null && w.disableBlockingForSeconds() > 0) {
            b.shieldDisabled(w.disableBlockingForSeconds());
        }
    }

    /** Knockback reached a bot: it lets itself fly with it instead of walking over it. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onKnockback(EntityKnockbackEvent e) {
        Bot b = bots.of(e.getEntity());
        if (b != null) {
            b.knockedBack();
        }
    }

    // ------------------------------------------------------------------ deaths

    @EventHandler
    public void onBotDeath(EntityDeathEvent e) {
        Bot b = bots.of(e.getEntity());
        if (b == null) {
            return;
        }
        if (!plugin.getConfig().getBoolean("drops", false)) {
            e.getDrops().clear();
            e.setDroppedExp(0);
        }
        Player killer = e.getEntity().getKiller();
        if (killer == null && e.getDamageSource().getCausingEntity() instanceof Player p) {
            killer = p;
        }
        if (killer != null && b.forced == null) {
            UUID id = killer.getUniqueId();
            bots.reputation.add(id, b.faction.id, rep("kill", -15), "kill");
            if (bots.reputation.killedRecently(id, b.faction.id)) {
                bots.reputation.add(id, b.faction.id, rep("repeated-kill", -25), "repeated kill");
            }
            bots.profiles.of(id).won++;
        }
        bots.died(b);
    }

    @EventHandler
    public void onPlayerDeath(PlayerDeathEvent e) {
        Bot b = bots.of(e.getDamageSource().getCausingEntity());
        if (b != null) {
            bots.profiles.of(e.getPlayer().getUniqueId()).lost++;
        }
    }

    // ------------------------------------------------------------------ chat

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onChat(AsyncChatEvent e) {
        String said = PlainTextComponentSerializer.plainText().serialize(e.message()).toLowerCase(Locale.ROOT);
        String text = said;
        List<String> words = plugin.getConfig().getStringList("insults");
        boolean insult = false;
        for (Faction f : bots.factions) {  // naming a faction is no insult in itself
            text = text.replace(f.name.toLowerCase(Locale.ROOT), " ").replace(f.id.replace('_', ' '), " ");
        }
        for (String w : words) {
            String t = w.toLowerCase(Locale.ROOT).trim();
            if (!t.isEmpty() && (" " + text + " ").matches("(?s).*[^\\p{L}]" + java.util.regex.Pattern.quote(t) + "[^\\p{L}].*")) {
                insult = true;
                break;
            }
        }
        if (!insult) {
            return;
        }
        Player p = e.getPlayer();
        Bukkit.getScheduler().runTask(plugin, () -> {
            // the factions it was aimed at: named in the message, or with a bot within 24 blocks
            Set<Faction> hit = new HashSet<>();
            for (Faction f : bots.factions) {
                if (said.contains(f.id.replace('_', ' ')) || said.contains(f.name.toLowerCase(Locale.ROOT))) {
                    hit.add(f);
                }
            }
            Location at = p.getLocation();
            for (Bot b : bots.all()) {
                if (b.world() == at.getWorld() && b.body.getLocation().distanceSquared(at) < 24 * 24) {
                    hit.add(b.faction);
                }
            }
            for (Faction f : hit) {
                bots.reputation.add(p.getUniqueId(), f.id, rep("insult", -20), "insult");
            }
        });
    }

    // ------------------------------------------------------------------ learning: the rest of their kit

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onShoot(EntityShootBowEvent e) {
        if (e.getEntity() instanceof Player p && fighting(p)) {
            bots.profiles.of(p.getUniqueId()).shots++;
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onLaunch(ProjectileLaunchEvent e) {
        if (e.getEntity() instanceof EnderPearl pearl && pearl.getShooter() instanceof Player p && fighting(p)) {
            bots.profiles.of(p.getUniqueId()).pearls++;
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onConsume(PlayerItemConsumeEvent e) {
        Material m = e.getItem().getType();
        if ((m == Material.GOLDEN_APPLE || m == Material.ENCHANTED_GOLDEN_APPLE || m == Material.POTION)
                && fighting(e.getPlayer())) {
            bots.profiles.of(e.getPlayer().getUniqueId()).heals++;
        }
    }

    // ------------------------------------------------------------------ the bots' own pearls and TNT

    @EventHandler
    public void onPearl(ProjectileHitEvent e) {
        if (!(e.getEntity() instanceof EnderPearl pearl)) {
            return;
        }
        Bot b = bots.pearlOwner(pearl);
        if (b == null || !b.alive()) {
            return;
        }
        Location to = pearl.getLocation();
        to.setYaw(b.body.getLocation().getYaw());
        to.setPitch(b.body.getLocation().getPitch());
        pearl.remove();
        e.setCancelled(true);
        // as a player's pearl: there, the fall forgotten, 5 damage
        b.body.teleport(to);
        b.body.setFallDistance(0);
        b.body.damage(5, DamageSource.builder(DamageType.ENDER_PEARL).build());
        b.body.getWorld().playSound(to, org.bukkit.Sound.ENTITY_PLAYER_TELEPORT, 1f, 1f);
    }

    @EventHandler(ignoreCancelled = true)
    public void onBotTnt(EntityExplodeEvent e) {
        if (bots.marked(e.getEntity())) {
            e.blockList().clear();  // the clowns' TNT hurts, but doesn't grief
        }
    }
}
