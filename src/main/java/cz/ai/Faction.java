package cz.ai;

import io.papermc.paper.datacomponent.DataComponentTypes;
import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import net.kyori.adventure.text.format.TextColor;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ArmorMeta;
import org.bukkit.inventory.meta.trim.ArmorTrim;
import org.bukkit.inventory.meta.trim.TrimMaterial;
import org.bukkit.inventory.meta.trim.TrimPattern;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Predicate;
import java.util.logging.Logger;

/** One faction from the config: who its bots are, where they live, what they wear and how they fight. */
final class Faction {

    enum Style {
        /** sword and shield, an axe for shields, a crossbow now and then */
        MELEE,
        /** keeps its distance with the bow, the sword up close */
        ARCHER,
        /** sets them alight: fire aspect, flame arrows */
        FIRE,
        /** unpredictable: switches weapons, throws TNT, crossbow volleys */
        CHAOS,
        /** relentless up close; its hits slow and wither */
        SOUL
    }

    enum Realm { OVERWORLD, NETHER, UNDERWORLD }

    final String id;
    final String name;
    final TextColor color;
    final Realm realm;
    final double from, to;
    final int members;
    final List<String> names;
    final String skin;
    final Style style;
    final double skill;
    /** melee reach of its bots in blocks, from the eyes to the target's hitbox (a player's is 3.0) */
    final double reach;
    final boolean alwaysHostile;
    final boolean huntsCriminals;
    final ItemStack helmet, chestplate, leggings, boots, weapon, offhand, axe, ranged;
    final int pearls, gapples, tnt;
    /** optional gear for the techniques in {@link Moves}; none unless the config gives it */
    final ItemStack mace, spear, blocks;
    final int windCharges, healingPotions, strengthPotions, totems;
    final boolean waterBucket;

    private Faction(String id, ConfigurationSection c, Logger log) {
        this.id = id;
        this.name = c.getString("name", id);
        TextColor parsed = TextColor.fromHexString(c.getString("color", "#ffffff"));
        this.color = parsed != null ? parsed : TextColor.color(0xffffff);
        ConfigurationSection t = c.getConfigurationSection("territory");
        String world = t == null ? "overworld" : t.getString("world", "overworld");
        this.realm = switch (world.toLowerCase(Locale.ROOT)) {
            case "nether" -> Realm.NETHER;
            case "underworld" -> Realm.UNDERWORLD;
            default -> Realm.OVERWORLD;
        };
        this.from = t == null ? 0 : t.getDouble("from", 0);
        this.to = t == null ? Double.MAX_VALUE : t.getDouble("to", Double.MAX_VALUE);
        this.members = Math.max(0, c.getInt("members", 3));
        List<String> n = c.getStringList("names");
        this.names = n.isEmpty() ? List.of(this.name) : n;
        this.skin = c.getString("skin", "");
        Style s;
        try {
            s = Style.valueOf(c.getString("style", "melee").toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            log.warning("Faction " + id + ": unknown style " + c.getString("style") + " (melee instead)");
            s = Style.MELEE;
        }
        this.style = s;
        this.skill = Math.max(0, Math.min(1, c.getDouble("skill", 0.7)));
        this.reach = Math.max(1, Math.min(6, c.getDouble("reach", 2.8)));
        this.alwaysHostile = c.getBoolean("always-hostile", false);
        this.huntsCriminals = c.getBoolean("hunts-criminals", false);
        ConfigurationSection g = c.getConfigurationSection("gear");
        this.helmet = item(g, "helmet", log);
        this.chestplate = item(g, "chestplate", log);
        this.leggings = item(g, "leggings", log);
        this.boots = item(g, "boots", log);
        this.weapon = item(g, "weapon", log);
        this.offhand = item(g, "offhand", log);
        this.axe = item(g, "axe", log);
        this.ranged = item(g, "ranged", log);
        this.pearls = g == null ? 0 : g.getInt("pearls", 0);
        this.gapples = g == null ? 0 : g.getInt("gapples", 0);
        this.tnt = g == null ? 0 : g.getInt("tnt", 0);
        this.mace = only(item(g, "mace", log), "mace", i -> i.getType() == Material.MACE, log);
        this.spear = only(item(g, "spear", log), "spear", i -> i.hasData(DataComponentTypes.KINETIC_WEAPON), log);
        this.blocks = only(item(g, "blocks", log), "blocks", i -> i.getType().isBlock() && i.getType().isSolid(), log);
        this.windCharges = g == null ? 0 : Math.max(0, g.getInt("wind-charges", 0));
        this.healingPotions = g == null ? 0 : Math.max(0, g.getInt("healing-potions", 0));
        this.strengthPotions = g == null ? 0 : Math.max(0, g.getInt("strength-potions", 0));
        this.totems = g == null ? 0 : Math.max(0, g.getInt("totems", 0));
        this.waterBucket = g != null && g.getBoolean("water-bucket", false);
    }

    /** The item if it is of the kind the key wants (a mace, a spear, solid blocks), else none and a warning. */
    private ItemStack only(ItemStack item, String key, Predicate<ItemStack> kind, Logger log) {
        if (item != null && !kind.test(item)) {
            log.warning("Faction " + id + ": " + item.getType().name().toLowerCase(Locale.ROOT) + " can't be its " + key);
            return null;
        }
        return item;
    }

    static List<Faction> load(ConfigurationSection root, Logger log) {
        List<Faction> list = new ArrayList<>();
        if (root == null) {
            return list;
        }
        for (String id : root.getKeys(false)) {
            ConfigurationSection c = root.getConfigurationSection(id);
            if (c != null) {
                list.add(new Faction(id, c, log));
            }
        }
        return list;
    }

    /** Is this spot this faction's land? */
    boolean owns(Location l) {
        World w = l.getWorld();
        if (w == null) {
            return false;
        }
        return switch (realm) {
            case OVERWORLD -> w.getEnvironment() == World.Environment.NORMAL && inRange(distance(l.getX(), l.getZ()));
            case NETHER -> w.getEnvironment() == World.Environment.NETHER && l.getY() >= 0 && inRange(Math.hypot(l.getX(), l.getZ()));
            case UNDERWORLD -> w.getEnvironment() == World.Environment.NETHER && l.getY() < 0 && inRange(Math.hypot(l.getX(), l.getZ()));
        };
    }

    private boolean inRange(double d) {
        return d >= from && d < to;
    }

    /** Realmshift's rings: circles up to 24,500 blocks, from there squares (the bigger of |x| and |z|). */
    static double distance(double x, double z) {
        double d = Math.hypot(x, z);
        return d < 24500 ? d : Math.max(24500, Math.max(Math.abs(x), Math.abs(z)));
    }

    /** "<material> [enchantment=level ...] [trim=<material>:<pattern>] [count=<n>]", or null for none. */
    private ItemStack item(ConfigurationSection g, String key, Logger log) {
        String spec = g == null ? "" : g.getString(key, "");
        if (spec == null || spec.isBlank()) {
            return null;
        }
        String[] parts = spec.trim().split("\\s+");
        Material m = Material.matchMaterial(parts[0]);
        if (m == null || !m.isItem()) {
            log.warning("Faction " + id + ": unknown item " + parts[0] + " for " + key);
            return null;
        }
        ItemStack item = ItemStack.of(m);
        for (int i = 1; i < parts.length; i++) {
            String[] kv = parts[i].split("=", 2);
            if (kv.length != 2) {
                continue;
            }
            String k = kv[0].toLowerCase(Locale.ROOT), v = kv[1].toLowerCase(Locale.ROOT);
            try {
                if (k.equals("count")) {
                    item.setAmount(Integer.parseInt(v));
                } else if (k.equals("trim")) {
                    String[] mp = v.split(":", 2);
                    TrimMaterial tm = RegistryAccess.registryAccess().getRegistry(RegistryKey.TRIM_MATERIAL)
                            .get(NamespacedKey.minecraft(mp[0]));
                    TrimPattern tp = RegistryAccess.registryAccess().getRegistry(RegistryKey.TRIM_PATTERN)
                            .get(NamespacedKey.minecraft(mp.length > 1 ? mp[1] : "sentry"));
                    if (tm != null && tp != null && item.getItemMeta() instanceof ArmorMeta meta) {
                        meta.setTrim(new ArmorTrim(tm, tp));
                        item.setItemMeta(meta);
                    } else {
                        log.warning("Faction " + id + ": unknown trim " + v + " for " + key);
                    }
                } else {
                    Enchantment e = RegistryAccess.registryAccess().getRegistry(RegistryKey.ENCHANTMENT)
                            .get(NamespacedKey.minecraft(k));
                    if (e == null) {
                        log.warning("Faction " + id + ": unknown enchantment " + k + " for " + key);
                    } else {
                        item.addUnsafeEnchantment(e, Integer.parseInt(v));
                    }
                }
            } catch (RuntimeException e) {
                log.warning("Faction " + id + ": can't read " + parts[i] + " for " + key + ": " + e.getMessage());
            }
        }
        return item;
    }

    static ItemStack copy(ItemStack item) {
        return item == null ? null : item.clone();
    }
}
