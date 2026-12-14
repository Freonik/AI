package cz.ai;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;

import java.io.File;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;

/**
 * What each faction thinks of each player: 0 is neutral, below hostile-below the faction attacks them. Dropped by
 * playing dirty against its bots, recovering slowly towards 0. Kept in reputation.yml.
 */
final class Reputation {

    private final DataFile file;
    private final Logger log;
    /** player -> faction -> score */
    private final Map<UUID, Map<String, Double>> scores = new HashMap<>();
    /** player -> faction -> when they last killed one of its bots (ms) */
    private final Map<UUID, Map<String, Long>> lastKill = new HashMap<>();
    /** player -> when they last cheesed (ms), so one trick doesn't count every tick */
    private final Map<UUID, Long> lastCheese = new HashMap<>();
    double hostileBelow = -30, criminalBelow = -100, recovery = 1;

    Reputation(File file, Logger log) {
        this.file = new DataFile(file, log);
        this.log = log;
        load();
    }

    double get(UUID player, String faction) {
        return scores.getOrDefault(player, Map.of()).getOrDefault(faction, 0.0);
    }

    double total(UUID player) {
        return scores.getOrDefault(player, Map.of()).values().stream().mapToDouble(Double::doubleValue).sum();
    }

    void add(UUID player, String faction, double delta, String why) {
        if (delta == 0) {
            return;
        }
        Map<String, Double> m = scores.computeIfAbsent(player, k -> new HashMap<>());
        double v = Math.max(-1000, Math.min(1000, m.getOrDefault(faction, 0.0) + delta));
        m.put(faction, v);
        log.fine(() -> player + " " + faction + " " + delta + " (" + why + ") -> " + v);
    }

    boolean hostile(UUID player, Faction f) {
        return f.alwaysHostile || get(player, f.id) <= hostileBelow || (f.huntsCriminals && total(player) <= criminalBelow);
    }

    /** Was it the player's second kill of this faction's bots within ten minutes? (and remember this one) */
    boolean killedRecently(UUID player, String faction) {
        long now = System.currentTimeMillis();
        Long before = lastKill.computeIfAbsent(player, k -> new HashMap<>()).put(faction, now);
        return before != null && now - before < 10 * 60_000L;
    }

    /** Has the player not cheesed for ten seconds? (and remember this time) */
    boolean cheeseCounts(UUID player) {
        long now = System.currentTimeMillis();
        Long before = lastCheese.put(player, now);
        return before == null || now - before > 10_000L;
    }

    /**
     * A minute passed: every score moves towards 0, except for players in a fight right now. Scores back at 0 and
     * kills and cheese too old to matter are forgotten, so the maps don't grow with every player ever seen.
     */
    void recover(Set<UUID> fighting) {
        scores.entrySet().removeIf(e -> {
            if (!fighting.contains(e.getKey())) {
                e.getValue().replaceAll((f, v) -> v < 0 ? Math.min(0, v + recovery) : Math.max(0, v - recovery));
                e.getValue().values().removeIf(v -> v == 0);
            }
            return e.getValue().isEmpty();
        });
        long now = System.currentTimeMillis();
        lastKill.values().forEach(m -> m.values().removeIf(t -> now - t >= 10 * 60_000L));
        lastKill.values().removeIf(Map::isEmpty);
        lastCheese.values().removeIf(t -> now - t > 10_000L);
    }

    Map<String, Double> of(UUID player) {
        return scores.getOrDefault(player, Map.of());
    }

    void reset(UUID player) {
        scores.remove(player);
        lastKill.remove(player);
    }

    private void load() {
        YamlConfiguration y = file.load();
        for (String id : y.getKeys(false)) {
            ConfigurationSection s = y.getConfigurationSection(id);
            if (s == null) {
                continue;
            }
            try {
                Map<String, Double> m = new HashMap<>();
                for (String f : s.getKeys(false)) {
                    m.put(f, s.getDouble(f));
                }
                scores.put(UUID.fromString(id), m);
            } catch (IllegalArgumentException ignored) {
                // not a player id
            }
        }
    }

    /** Saves the scores: the snapshot is taken now, the writing can happen in the background. */
    void save(Plugin plugin, boolean background) {
        YamlConfiguration y = new YamlConfiguration();
        scores.forEach((id, m) -> m.forEach((f, v) -> {
            if (v != 0) {
                y.set(id + "." + f, Math.round(v * 10) / 10.0);
            }
        }));
        file.save(y, plugin, background);
    }
}
