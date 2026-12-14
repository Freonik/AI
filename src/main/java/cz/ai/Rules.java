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
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.EnderPearl;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.entity.EntityShootBowEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.entity.ProjectileHitEvent;
import org.bukkit.event.entity.ProjectileLaunchEvent;
import org.bukkit.event.player.PlayerBucketEmptyEvent;
import org.bukkit.event.player.PlayerItemConsumeEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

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

    /** A block a player placed (or a bucket they emptied): where and when (ms). */
    private record Placed(Location at, long when) { }

    /** A faction as chat names it: its name or its id, as a whole word. */
    private record Mention(String faction, Pattern pattern) { }

    /** What the chat thread needs, made on the main thread and replaced as a whole, never changed. */
    private record Chat(List<Pattern> insults, List<Mention> mentions) { }

    /** player -> the last block they placed */
    private final Map<UUID, Placed> lastPlace = new HashMap<>();
    /** volatile: the chat thread reads it, /ai reload replaces it */
    private volatile Chat chat = new Chat(List.of(), List.of());

    /** Reads the insults and the factions' names (after the factions are loaded); on the main thread. */
    void read(FileConfiguration config) {
        List<Pattern> insults = new ArrayList<>();
        for (String w : config.getStringList("insults")) {
            String t = w.toLowerCase(Locale.ROOT).trim();
            if (!t.isEmpty()) {
                insults.add(word(t));
            }
        }
        List<Mention> mentions = new ArrayList<>();
        for (Faction f : bots.factions) {
            mentions.add(new Mention(f.id, word(f.name.toLowerCase(Locale.ROOT), f.id.replace('_', ' '))));
        }
        chat = new Chat(List.copyOf(insults), List.copyOf(mentions));
    }

    /** Any of these as a whole word (no letter right before or after it: "law" isn't in "lawn"). */
    private static Pattern word(String... any) {
        StringBuilder sb = new StringBuilder();
        for (String a : any) {
            sb.append(sb.isEmpty() ? "" : "|").append(Pattern.quote(a));
        }
        return Pattern.compile("(?<!\\p{L})(?:" + sb + ")(?!\\p{L})");
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent e) {
        lastPlace.put(e.getPlayer().getUniqueId(), new Placed(e.getBlockPlaced().getLocation(), System.currentTimeMillis()));
    }

    /** Lava and water poured out count as placed blocks (a trap). */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPour(PlayerBucketEmptyEvent e) {
        lastPlace.put(e.getPlayer().getUniqueId(), new Placed(e.getBlock().getLocation(), System.currentTimeMillis()));
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        lastPlace.remove(e.getPlayer().getUniqueId());
    }

    /** Did the player place a block (or pour a bucket) within that many blocks of there, that recently? */
    private boolean placedNear(UUID player, Location at, double radius, long withinMs) {
        Placed pl = lastPlace.get(player);
        return pl != null && System.currentTimeMillis() - pl.when() < withinMs && pl.at().getWorld() == at.getWorld()
                && pl.at().distanceSquared(at) < radius * radius;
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

    /** Who is behind a hit: the attacker, the one who shot the projectile or lit the TNT. */
    private static Entity cause(EntityDamageByEntityEvent e) {
        Entity causing = e.getDamageSource().getCausingEntity();
        if (causing != null) {
            return causing;
        }
        Entity damager = e.getDamager();
        return damager instanceof Projectile pr && pr.getShooter() instanceof Entity s ? s : damager;
    }

    private static boolean is(Entity e, Player p) {
        return e != null && e.getUniqueId().equals(p.getUniqueId());
    }

    // ------------------------------------------------------------------ hits

    /** Bots don't hurt each other (stray arrows, TNT) - except two set on each other (/ai duel). */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onFriendlyFire(EntityDamageByEntityEvent e) {
        Bot victim = bots.of(e.getEntity());
        if (victim == null) {
            return;
        }
        Bot attacker = bots.of(cause(e)) != null ? bots.of(cause(e)) : bots.of(e.getDamager());
        if (attacker != null && victim.forced == attacker.body && !bots.marked(e.getDamager())) {
            return;
        }
        if (attacker != null || bots.marked(e.getDamager())) {
            e.setCancelled(true);
        }
    }

    /**
     * A player hit a bot. On MONITOR and only if no one cancelled the hit: a hit that a protected area (or any other
     * plugin) stopped doesn't count.
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onHit(EntityDamageByEntityEvent e) {
        Bot victim = bots.of(e.getEntity());
        if (victim == null || !(cause(e) instanceof Player p)) {
            return;
        }
        Entity damager = e.getDamager();
        UUID id = p.getUniqueId();
        // first hit: the player started it
        if (!is(victim.target, p) && !victim.angryAt(p) && !bots.hostile(p, victim)) {
            bots.reputation.add(id, victim.faction.id, rep("first-hit", -40), "first hit");
        }
        // cheese: hitting the bot that fights them from up on blocks they just placed there themselves (pillaring) -
        // not just a bot stuck on terrain
        if (is(victim.target, p) && victim.targetAbove() && placedNear(id, p.getLocation(), 4, 15_000)
                && bots.reputation.cheeseCounts(id)) {
            bots.reputation.add(id, victim.faction.id, rep("cheese", -10), "cheese");
        }
        // the faction's bots nearby stand by their own (by id: after /ai reload old and new bots hold different
        // faction objects)
        for (Bot b : bots.all()) {
            if (b.faction.id.equals(victim.faction.id) && b.world() == victim.world()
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

    /**
     * A bot hurt by a trap of the player it fights: lava, fire, suffocation, falling blocks... - cheese, but only when
     * that player just placed a block or poured a bucket near the bot; lava or a cactus that was always there (or a
     * wall a pearl threw the bot into) isn't their doing.
     */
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
        Location at = b.body.getLocation();
        if (trap && b.target instanceof Player p && p.getWorld() == at.getWorld()
                && p.getLocation().distanceSquared(at) < 16 * 16 && placedNear(p.getUniqueId(), at, 8, 60_000)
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
    public void onBotDrops(EntityDeathEvent e) {
        if (bots.of(e.getEntity()) != null && !plugin.getConfig().getBoolean("drops", false)) {
            e.getDrops().clear();
            e.setDroppedExp(0);
        }
    }

    /** On MONITOR and only if it really died: a plugin that cancels the death keeps the bot alive (and ours). */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBotDeath(EntityDeathEvent e) {
        Bot b = bots.of(e.getEntity());
        if (b == null) {
            return;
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
            b.human.died();
        }
        bots.died(b);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerDeath(PlayerDeathEvent e) {
        Bot b = bots.of(e.getDamageSource().getCausingEntity());
        if (b != null) {
            bots.profiles.of(e.getPlayer().getUniqueId()).lost++;
            b.human.killed(e.getPlayer());
        }
    }

    // ------------------------------------------------------------------ chat

    /**
     * Runs on the chat thread: it touches only the message and the immutable {@link Chat}; the reputation is changed
     * on the main thread.
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onChat(AsyncChatEvent e) {
        Chat c = chat;
        String said = PlainTextComponentSerializer.plainText().serialize(e.message()).toLowerCase(Locale.ROOT);
        String text = said;
        Set<String> named = new HashSet<>();
        for (Mention m : c.mentions()) {  // naming a faction is no insult in itself
            String without = m.pattern().matcher(text).replaceAll(" ");
            if (!without.equals(text)) {
                named.add(m.faction());
                text = without;
            }
        }
        boolean insult = false;
        for (Pattern w : c.insults()) {
            if (w.matcher(text).find()) {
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
            Set<String> hit = new HashSet<>(named);
            Location at = p.getLocation();
            for (Bot b : bots.all()) {
                if (b.world() == at.getWorld() && b.body.getLocation().distanceSquared(at) < 24 * 24) {
                    hit.add(b.faction.id);
                }
            }
            for (String f : hit) {
                bots.reputation.add(p.getUniqueId(), f, rep("insult", -20), "insult");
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
