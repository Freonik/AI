package cz.ai;

import io.papermc.paper.datacomponent.item.ResolvableProfile;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.HeightMap;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.block.Block;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EnderPearl;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Mannequin;
import org.bukkit.entity.Player;
import org.bukkit.inventory.EntityEquipment;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/** Keeps each faction's bots near the players in its territory, ticks them, and knows which entity is which bot. */
final class Bots {

    final JavaPlugin plugin;
    final Reputation reputation;
    final Profiles profiles;
    final NamespacedKey botKey, tntKey;
    List<Faction> factions = List.of();
    private final Map<UUID, Bot> byEntity = new HashMap<>();
    private final Map<UUID, Bot> pearls = new HashMap<>();
    /** faction -> when (ms) it may spawn its next bot */
    private final Map<String, Long> nextSpawn = new HashMap<>();
    /** bot -> ticks no player has been near it */
    private final Map<Bot, Integer> lonely = new HashMap<>();
    private int ticks;

    Bots(JavaPlugin plugin, Reputation reputation, Profiles profiles) {
        this.plugin = plugin;
        this.reputation = reputation;
        this.profiles = profiles;
        this.botKey = new NamespacedKey(plugin, "bot");
        this.tntKey = new NamespacedKey(plugin, "tnt");
    }

    void start() {
        // bots aren't saved with the world; any left over from a crash go
        for (World w : Bukkit.getWorlds()) {
            for (Mannequin m : w.getEntitiesByClass(Mannequin.class)) {
                if (m.getPersistentDataContainer().has(botKey)) {
                    m.remove();
                }
            }
        }
        Bukkit.getScheduler().runTaskTimer(plugin, this::tick, 1L, 1L);
    }

    Bot of(Entity e) {
        return e == null ? null : byEntity.get(e.getUniqueId());
    }

    List<Bot> all() {
        return new ArrayList<>(byEntity.values());
    }

    Faction faction(String id) {
        for (Faction f : factions) {
            if (f.id.equalsIgnoreCase(id)) {
                return f;
            }
        }
        return null;
    }

    void pearlOf(EnderPearl pearl, Bot bot) {
        pearls.put(pearl.getUniqueId(), bot);
    }

    Bot pearlOwner(Entity pearl) {
        return pearls.remove(pearl.getUniqueId());
    }

    void mark(Entity e) {
        e.getPersistentDataContainer().set(tntKey, PersistentDataType.BYTE, (byte) 1);
    }

    boolean marked(Entity e) {
        return e.getPersistentDataContainer().has(tntKey);
    }

    // ------------------------------------------------------------------ every tick

    private void tick() {
        ticks++;
        for (Bot b : all()) {
            if (!b.alive()) {
                forget(b);
                continue;
            }
            try {
                b.tick();
            } catch (RuntimeException e) {
                plugin.getLogger().warning("Bot " + b.name + " failed: " + e);
                b.body.remove();
                forget(b);
            }
        }
        if (ticks % 40 == 0) {
            populate();
        }
        if (ticks % 1200 == 0) {
            reputation.recover(id -> all().stream().anyMatch(b -> b.target != null && b.target.getUniqueId().equals(id)));
        }
        if (ticks % 6000 == 0) {
            reputation.save();
            profiles.save();
        }
    }

    void forget(Bot b) {
        byEntity.remove(b.body.getUniqueId());
        lonely.remove(b);
    }

    /** Whom does this bot fight: the nearest player within 32 blocks that its faction is hostile to or that hit it. */
    LivingEntity pickTarget(Bot bot) {
        Location at = bot.body.getLocation();
        if (bot.target instanceof Player p && valid(p) && p.getWorld() == at.getWorld()
                && p.getLocation().distanceSquared(at) < 48 * 48 && (hostile(p, bot) || bot.angryAt(p))) {
            return p;  // stay on the one we fight
        }
        Player best = null;
        double bestD = 32 * 32;
        for (Player p : at.getWorld().getPlayers()) {
            if (!valid(p)) {
                continue;
            }
            double d = p.getLocation().distanceSquared(at);
            if (d < bestD && (hostile(p, bot) || bot.angryAt(p))) {
                best = p;
                bestD = d;
            }
        }
        return best;
    }

    boolean hostile(Player p, Bot bot) {
        return reputation.hostile(p.getUniqueId(), bot.faction);
    }

    private static boolean valid(Player p) {
        return p.isValid() && !p.isDead() && (p.getGameMode() == GameMode.SURVIVAL || p.getGameMode() == GameMode.ADVENTURE);
    }

    Player nearestPlayer(Location at, double radius) {
        Player best = null;
        double bestD = radius * radius;
        for (Player p : at.getWorld().getPlayers()) {
            double d = p.getLocation().distanceSquared(at);
            if (d < bestD && p.getGameMode() != GameMode.SPECTATOR) {
                best = p;
                bestD = d;
            }
        }
        return best;
    }

    // ------------------------------------------------------------------ coming and going

    /** Every two seconds: each faction keeps its bots near the players on its land; bots without players leave. */
    private void populate() {
        int far = plugin.getConfig().getInt("despawn-distance", 128);
        for (Bot b : all()) {
            if (b.forced != null) {
                continue;
            }
            boolean near = nearestPlayer(b.body.getLocation(), far) != null;
            int t = near ? 0 : lonely.getOrDefault(b, 0) + 40;
            lonely.put(b, t);
            if (t >= 1200) {
                b.body.remove();
                forget(b);
            }
        }
        long now = System.currentTimeMillis();
        for (Faction f : factions) {
            List<Player> on = new ArrayList<>();
            for (Player p : Bukkit.getOnlinePlayers()) {
                if (valid(p) && f.owns(p.getLocation())) {
                    on.add(p);
                }
            }
            long have = byEntity.values().stream().filter(b -> b.faction == f && b.forced == null).count();
            if (on.isEmpty() || have >= f.members || now < nextSpawn.getOrDefault(f.id, 0L)) {
                continue;
            }
            Player p = on.get(ThreadLocalRandom.current().nextInt(on.size()));
            Location spot = spotNear(f, p.getLocation());
            if (spot != null) {
                spawn(f, spot);
                nextSpawn.put(f.id, now + 5_000L);  // not all at once
            }
        }
    }

    void died(Bot b) {
        forget(b);
        nextSpawn.put(b.faction.id, System.currentTimeMillis() + plugin.getConfig().getInt("respawn-seconds", 60) * 1000L);
    }

    /** A place to stand 24-40 blocks from the player, on the faction's land, in a loaded chunk. */
    private Location spotNear(Faction f, Location around) {
        World w = around.getWorld();
        ThreadLocalRandom r = ThreadLocalRandom.current();
        for (int attempt = 0; attempt < 12; attempt++) {
            double a = r.nextDouble(Math.PI * 2), dist = r.nextDouble(24, 40);
            int x = (int) Math.floor(around.getX() + Math.cos(a) * dist), z = (int) Math.floor(around.getZ() + Math.sin(a) * dist);
            if (!w.isChunkLoaded(x >> 4, z >> 4)) {
                continue;
            }
            Location spot;
            if (f.realm == Faction.Realm.OVERWORLD) {
                Block top = w.getHighestBlockAt(x, z, HeightMap.MOTION_BLOCKING_NO_LEAVES);
                if (!top.isSolid() || top.isLiquid()) {
                    continue;
                }
                spot = top.getLocation().add(0.5, 1, 0.5);
            } else {
                spot = floorNear(w, x, (int) around.getY(), z);
                if (spot == null) {
                    continue;
                }
            }
            if (f.owns(spot)) {
                return spot;
            }
        }
        return null;
    }

    /** In the nether (and below it): a solid floor with two blocks of air above, near that height. */
    private static Location floorNear(World w, int x, int y, int z) {
        for (int dy = 0; dy <= 12; dy++) {
            for (int s : new int[]{-1, 1}) {
                int fy = y + s * dy;
                Block floor = w.getBlockAt(x, fy, z);
                if (floor.isSolid() && floor.getRelative(0, 1, 0).isPassable() && floor.getRelative(0, 2, 0).isPassable()
                        && !floor.getRelative(0, 1, 0).isLiquid()) {
                    return floor.getLocation().add(0.5, 1, 0.5);
                }
            }
        }
        return null;
    }

    Bot spawn(Faction f, Location at) {
        String name = f.names.get(ThreadLocalRandom.current().nextInt(f.names.size()));
        Mannequin body = at.getWorld().spawn(at, Mannequin.class, m -> {
            m.setPersistent(false);
            m.getPersistentDataContainer().set(botKey, PersistentDataType.STRING, f.id);
            m.customName(Component.text(name, f.color));
            m.setCustomNameVisible(true);
            m.setDescription(Component.text(f.name, f.color));
            m.setImmovable(false);
            m.setInvulnerable(false);
            m.setRemoveWhenFarAway(false);
            if (f.skin != null && !f.skin.isBlank()) {
                m.setProfile(ResolvableProfile.resolvableProfile().name(f.skin).build());
            }
            EntityEquipment eq = m.getEquipment();
            eq.setHelmet(Faction.copy(f.helmet));
            eq.setChestplate(Faction.copy(f.chestplate));
            eq.setLeggings(Faction.copy(f.leggings));
            eq.setBoots(Faction.copy(f.boots));
            eq.setItemInMainHand(Faction.copy(f.weapon));
            eq.setItemInOffHand(Faction.copy(f.offhand));
            for (EquipmentSlot s : EquipmentSlot.values()) {
                try {
                    eq.setDropChance(s, 0f);
                } catch (IllegalArgumentException ignored) {
                    // a slot mannequins don't have
                }
            }
            AttributeInstance hp = m.getAttribute(Attribute.MAX_HEALTH);
            if (hp != null) {
                hp.setBaseValue(20);
            }
            m.setHealth(20);
        });
        Bot bot = new Bot(this, f, body, name);
        byEntity.put(body.getUniqueId(), bot);
        return bot;
    }

    void clear() {
        for (Bot b : all()) {
            b.body.remove();
            forget(b);
        }
    }
}
