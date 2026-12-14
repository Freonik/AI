package cz.ai;

import io.papermc.paper.datacomponent.item.ResolvableProfile;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.GameMode;
import org.bukkit.HeightMap;
import org.bukkit.Location;
import org.bukkit.Material;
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
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/** Keeps each faction's bots near the players in its territory, ticks them, and knows which entity is which bot. */
final class Bots {

    final JavaPlugin plugin;
    final Reputation reputation;
    final Profiles profiles;
    final NamespacedKey botKey, tntKey;
    /** how the bots of a faction fight together */
    final Squad squad = new Squad(this);
    /** replaced as a whole on /ai reload; volatile because the chat thread reads it too */
    volatile List<Faction> factions = List.of();
    private final Map<UUID, Bot> byEntity = new HashMap<>();
    private final Map<UUID, Bot> pearls = new HashMap<>();
    /** faction -> when (ms) it may spawn its next bot */
    private final Map<String, Long> nextSpawn = new HashMap<>();
    /** bot -> ticks no player has been near it */
    private final Map<Bot, Integer> lonely = new HashMap<>();
    private int ticks;

    /** config: bots look like ordinary players (gamer tags, white names, default skins), act like them at peace */
    boolean lookLikePlayers = true, actLikePlayers = true;
    /** config: the chance of a short line in chat after a fight */
    double chatChance = 0.2;
    /** no bot chats again before this (ms), so they don't all say "gg" at once */
    long quietUntil;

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
        squad.tick();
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
            Set<UUID> fighting = new HashSet<>();
            for (Bot b : byEntity.values()) {
                if (b.target != null) {
                    fighting.add(b.target.getUniqueId());
                }
            }
            reputation.recover(fighting);
            pearls.keySet().removeIf(id -> Bukkit.getEntity(id) == null);  // pearls that never landed
        }
        if (ticks % 6000 == 0) {
            reputation.save(plugin, true);
            profiles.save(plugin, true);
        }
    }

    void forget(Bot b) {
        b.moves.cleanup();  // its water and tower blocks go with it
        b.endFight();
        byEntity.remove(b.body.getUniqueId());
        lonely.remove(b);
    }

    /**
     * Whom does this bot fight: the nearest player within 32 blocks that its faction is hostile to or that hit it - or
     * the one its mates fight ({@link Squad#focus}).
     */
    LivingEntity pickTarget(Bot bot) {
        Location at = bot.body.getLocation();
        if (bot.target instanceof Player p && valid(p) && p.getWorld() == at.getWorld()
                && p.getLocation().distanceSquared(at) < 48 * 48 && (hostile(p, bot) || bot.angryAt(p))) {
            return squad.focus(bot, p);  // stay on the one we fight - unless more of its mates fight another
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
        return squad.focus(bot, best);
    }

    boolean hostile(Player p, Bot bot) {
        return reputation.hostile(p.getUniqueId(), bot.faction);
    }

    static boolean valid(Player p) {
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
            // by id: after /ai reload the bots still hold the faction objects they were spawned with
            long have = byEntity.values().stream().filter(b -> b.faction.id.equals(f.id) && b.forced == null).count();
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

    /**
     * A place to stand 24-40 blocks from the player, on the faction's land, in a chunk where entities move (a bot in
     * a chunk that is only loaded would stand frozen), not in the spawn protection, on a safe floor with room above.
     */
    private Location spotNear(Faction f, Location around) {
        World w = around.getWorld();
        ThreadLocalRandom r = ThreadLocalRandom.current();
        for (int attempt = 0; attempt < 12; attempt++) {
            double a = r.nextDouble(Math.PI * 2), dist = r.nextDouble(24, 40);
            int x = (int) Math.floor(around.getX() + Math.cos(a) * dist), z = (int) Math.floor(around.getZ() + Math.sin(a) * dist);
            if (!w.isChunkLoaded(x >> 4, z >> 4)
                    || w.getChunkAt(x >> 4, z >> 4).getLoadLevel() != Chunk.LoadLevel.ENTITY_TICKING
                    || spawnProtected(w, x, z)) {
                continue;
            }
            Location spot;
            if (f.realm == Faction.Realm.OVERWORLD) {
                Block top = w.getHighestBlockAt(x, z, HeightMap.MOTION_BLOCKING_NO_LEAVES);
                spot = standable(top) ? top.getLocation().add(0.5, 1, 0.5) : null;
            } else {
                spot = floorNear(w, x, (int) around.getY(), z);
            }
            if (spot != null && f.owns(spot)) {
                return spot;
            }
        }
        return null;
    }

    /** Within the server's spawn protection (server.properties), around the main world's spawn? */
    private static boolean spawnProtected(World w, int x, int z) {
        int radius = Bukkit.getSpawnRadius();
        if (radius <= 0 || w != Bukkit.getWorlds().getFirst()) {
            return false;
        }
        Location spawn = w.getSpawnLocation();
        return Math.max(Math.abs(x - spawn.getBlockX()), Math.abs(z - spawn.getBlockZ())) <= radius;
    }

    /**
     * In the nether (and below it): a safe floor near that height, below the roof (the bedrock top of the nether is
     * no place for a bot).
     */
    private static Location floorNear(World w, int x, int y, int z) {
        int roof = w.getMinHeight() + w.getLogicalHeight();
        for (int dy = 0; dy <= 12; dy++) {
            for (int s : new int[]{-1, 1}) {
                int fy = y + s * dy;
                if (fy + 1 >= roof) {
                    continue;
                }
                Block floor = w.getBlockAt(x, fy, z);
                if (standable(floor)) {
                    return floor.getLocation().add(0.5, 1, 0.5);
                }
            }
        }
        return null;
    }

    /** Blocks that hurt or hold whoever stands on or in them: no bot should start out in one. */
    private static final Set<Material> HARMFUL = EnumSet.of(Material.MAGMA_BLOCK, Material.CAMPFIRE,
            Material.SOUL_CAMPFIRE, Material.CACTUS, Material.FIRE, Material.SOUL_FIRE, Material.SWEET_BERRY_BUSH,
            Material.WITHER_ROSE, Material.POWDER_SNOW, Material.COBWEB, Material.POINTED_DRIPSTONE);

    /** Can a bot stand on this block: solid, harmless, with two free (not solid, not liquid, harmless) blocks above? */
    private static boolean standable(Block floor) {
        if (!floor.isSolid() || HARMFUL.contains(floor.getType())) {
            return false;
        }
        for (int dy = 1; dy <= 2; dy++) {
            Block b = floor.getRelative(0, dy, 0);
            if (!b.isPassable() || b.isLiquid() || HARMFUL.contains(b.getType())) {
                return false;
            }
        }
        return true;
    }

    /**
     * A new bot. Looking like a player, it has a made-up gamer tag in white, no faction line under it and one of the
     * default skins (a random profile id picks it; a faction's {@code skin} still wins) - only its gear and trims (and
     * /ai list) tell its faction. Otherwise it has one of the faction's names in its colour with the faction below.
     */
    Bot spawn(Faction f, Location at) {
        boolean player = lookLikePlayers;
        String name = player ? GamerTags.next(this::nameTaken) : f.names.get(ThreadLocalRandom.current().nextInt(f.names.size()));
        Mannequin body = at.getWorld().spawn(at, Mannequin.class, m -> {
            m.setPersistent(false);
            m.getPersistentDataContainer().set(botKey, PersistentDataType.STRING, f.id);
            m.customName(player ? Component.text(name) : Component.text(name, f.color));
            m.setCustomNameVisible(true);
            m.setDescription(player ? null : Component.text(f.name, f.color));  // null hides the line
            m.setImmovable(false);
            m.setInvulnerable(false);
            m.setRemoveWhenFarAway(false);
            if (f.skin != null && !f.skin.isBlank()) {
                m.setProfile(ResolvableProfile.resolvableProfile().name(f.skin).build());
            } else if (player) {
                // id and name without textures: a static profile (nothing to look up), drawn with the default skin
                // that the id picks; an id alone would be a dynamic profile that clients look up at Mojang
                m.setProfile(ResolvableProfile.resolvableProfile().uuid(UUID.randomUUID()).name(name).build());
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

    /** Is the name in use: by a bot, an online player, or a player who has been on this server? */
    private boolean nameTaken(String name) {
        for (Bot b : byEntity.values()) {
            if (b.name.equalsIgnoreCase(name)) {
                return true;
            }
        }
        return Bukkit.getPlayerExact(name) != null || Bukkit.getOfflinePlayerIfCached(name) != null;
    }

    void clear() {
        for (Bot b : all()) {
            b.body.remove();
            forget(b);
        }
    }
}
