package cz.ai;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;

import java.io.File;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Logger;

/**
 * How each player fights, learnt from every fight with any bot and shared by all of them, kept in profiles.yml; and
 * which {@link Tactics} work against them, kept in tactics.yml. What it counted fades with time (a half-life), so a
 * player who changed how they fight isn't judged by what they did months ago.
 */
final class Profiles {

    /** One player's fighting habits, as counts and running averages. */
    static final class Profile {
        double hits;            // hits the player landed on bots
        double crits;           // ... of them critical (falling)
        double sprintHits;      // ... of them with sprint knockback
        double axeHits;         // ... of them with an axe
        double hitsTaken;       // bot hits that reached the player
        double blocked;         // bot hits the player's shield caught
        double shots;           // arrows / bolts the player fired in fights
        double pearls;          // pearls thrown in fights
        double heals;           // golden apples / potions in fights
        double retreats;        // times they ran off hurt
        double strafeLeft, strafeRight;
        double jumps;           // jumps while in reach
        double samples;         // looks taken during fights (for the averages below)
        double distance = 3;    // average distance they keep
        double spamming;        // hits at low attack charge
        double fights, won, lost;
        /** when the counts last faded (ms; 0: not known, from a file saved before they faded) */
        double updated;

        /** Lets every count fade for the time since the last time: halves every {@code halfLife} ms (0: never). */
        void fade(long now, double halfLife) {
            if (updated > 0 && halfLife > 0 && now > updated) {
                double k = Math.pow(0.5, (now - updated) / halfLife);
                for (String f : COUNTS) {
                    set(this, f, get(this, f) * k);
                }
            }
            updated = Math.max(updated, now);
        }

        /** 0-1: how much of what we have seen is trustworthy */
        double confidence() {
            return Math.min(1, (hits + hitsTaken + samples / 20) / 30);
        }

        double critRate() { return hits < 3 ? 0.3 : crits / hits; }
        double shieldRate() { return hitsTaken + blocked < 3 ? 0.2 : blocked / (hitsTaken + blocked); }
        double bowRate() { return fights < 1 ? 0.1 : Math.min(1, shots / (fights * 8)); }
        double pearlRate() { return fights < 1 ? 0.1 : Math.min(1, pearls / (fights * 2)); }
        double retreatRate() { return fights < 1 ? 0.2 : Math.min(1, retreats / fights); }
        double axeRate() { return hits < 3 ? 0.2 : axeHits / hits; }
        double spamRate() { return hits < 3 ? 0.2 : spamming / hits; }
        /** -1 (always left) .. 1 (always right) */
        double strafeBias() {
            double t = strafeLeft + strafeRight;
            return t < 10 ? 0 : (strafeRight - strafeLeft) / t;
        }
    }

    private final DataFile file, tacticsFile;
    private final Map<UUID, Profile> profiles = new HashMap<>();
    final Tactics tactics = new Tactics();
    /** config: how long (ms) until a count is worth half as much; 0: counts never fade */
    double halfLife = 14 * 86_400_000.0;

    Profiles(File file, Logger log) {
        this.file = new DataFile(file, log);
        this.tacticsFile = new DataFile(new File(file.getParentFile(), "tactics.yml"), log);
        load();
        loadTactics();
    }

    /** The player's profile, faded up to now. */
    Profile of(UUID player) {
        Profile p = profiles.computeIfAbsent(player, k -> new Profile());
        p.fade(System.currentTimeMillis(), halfLife);
        return p;
    }

    boolean has(UUID player) {
        return profiles.containsKey(player);
    }

    void forget(UUID player) {
        profiles.remove(player);
    }

    private static final String[] FIELDS = {"hits", "crits", "sprintHits", "axeHits", "hitsTaken", "blocked", "shots",
            "pearls", "heals", "retreats", "strafeLeft", "strafeRight", "jumps", "samples", "distance", "spamming",
            "fights", "won", "lost", "updated"};
    /** the fields that fade: all but the running average and the time */
    private static final List<String> COUNTS = List.of(FIELDS).subList(0, FIELDS.length - 1).stream()
            .filter(f -> !f.equals("distance")).toList();

    private void load() {
        YamlConfiguration y = file.load();
        for (String id : y.getKeys(false)) {
            ConfigurationSection s = y.getConfigurationSection(id);
            if (s == null) {
                continue;
            }
            try {
                Profile p = new Profile();
                for (String f : FIELDS) {
                    set(p, f, s.getDouble(f, get(p, f)));
                }
                profiles.put(UUID.fromString(id), p);
            } catch (IllegalArgumentException ignored) {
                // not a player id
            }
        }
    }

    /** tactics.yml: faction -> player id or "prior" -> tactic -> [windows, sum of the scores, sum of their squares] */
    private void loadTactics() {
        YamlConfiguration y = tacticsFile.load();
        for (String faction : y.getKeys(false)) {
            ConfigurationSection f = y.getConfigurationSection(faction);
            for (String player : f == null ? List.<String>of() : f.getKeys(false)) {
                ConfigurationSection p = f.getConfigurationSection(player);
                for (String tactic : p == null ? List.<String>of() : p.getKeys(false)) {
                    List<Double> v = p.getDoubleList(tactic);
                    if (v.size() == 3) {
                        tactics.restore(faction, player, tactic, v.get(0), v.get(1), v.get(2));
                    }
                }
            }
        }
    }

    /** Saves the profiles and the tactics: the snapshots are taken now, the writing can happen in the background. */
    void save(Plugin plugin, boolean background) {
        YamlConfiguration y = new YamlConfiguration();
        profiles.forEach((id, p) -> {
            for (String f : FIELDS) {
                y.set(id + "." + f, f.equals("updated") ? get(p, f) : Math.round(get(p, f) * 100) / 100.0);
            }
        });
        file.save(y, plugin, background);
        YamlConfiguration t = new YamlConfiguration();
        tactics.export().forEach((key, v) -> t.set(String.join(".", key),
                List.of(round(v[0]), round(v[1]), round(v[2]))));
        tacticsFile.save(t, plugin, background);
    }

    private static double round(double v) {
        return Math.round(v * 10_000) / 10_000.0;
    }

    private static double get(Profile p, String f) {
        return switch (f) {
            case "hits" -> p.hits; case "crits" -> p.crits; case "sprintHits" -> p.sprintHits;
            case "axeHits" -> p.axeHits; case "hitsTaken" -> p.hitsTaken; case "blocked" -> p.blocked;
            case "shots" -> p.shots; case "pearls" -> p.pearls; case "heals" -> p.heals;
            case "retreats" -> p.retreats; case "strafeLeft" -> p.strafeLeft; case "strafeRight" -> p.strafeRight;
            case "jumps" -> p.jumps; case "samples" -> p.samples; case "distance" -> p.distance;
            case "spamming" -> p.spamming; case "fights" -> p.fights; case "won" -> p.won; case "lost" -> p.lost;
            case "updated" -> p.updated;
            default -> 0;
        };
    }

    private static void set(Profile p, String f, double v) {
        switch (f) {
            case "hits" -> p.hits = v; case "crits" -> p.crits = v; case "sprintHits" -> p.sprintHits = v;
            case "axeHits" -> p.axeHits = v; case "hitsTaken" -> p.hitsTaken = v; case "blocked" -> p.blocked = v;
            case "shots" -> p.shots = v; case "pearls" -> p.pearls = v; case "heals" -> p.heals = v;
            case "retreats" -> p.retreats = v; case "strafeLeft" -> p.strafeLeft = v; case "strafeRight" -> p.strafeRight = v;
            case "jumps" -> p.jumps = v; case "samples" -> p.samples = v; case "distance" -> p.distance = v;
            case "spamming" -> p.spamming = v; case "fights" -> p.fights = v; case "won" -> p.won = v; case "lost" -> p.lost = v;
            case "updated" -> p.updated = v;
            default -> { }
        }
    }
}
