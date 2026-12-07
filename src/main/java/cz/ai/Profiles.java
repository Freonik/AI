package cz.ai;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Logger;

/**
 * How each player fights, learnt from every fight with any bot and shared by all of them: the bots read it to pick
 * their tactics against that player. Kept in profiles.yml.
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

    private final File file;
    private final Logger log;
    private final Map<UUID, Profile> profiles = new HashMap<>();

    Profiles(File file, Logger log) {
        this.file = file;
        this.log = log;
        load();
    }

    Profile of(UUID player) {
        return profiles.computeIfAbsent(player, k -> new Profile());
    }

    boolean has(UUID player) {
        return profiles.containsKey(player);
    }

    void forget(UUID player) {
        profiles.remove(player);
    }

    private static final String[] FIELDS = {"hits", "crits", "sprintHits", "axeHits", "hitsTaken", "blocked", "shots",
            "pearls", "heals", "retreats", "strafeLeft", "strafeRight", "jumps", "samples", "distance", "spamming",
            "fights", "won", "lost"};

    private void load() {
        if (!file.exists()) {
            return;
        }
        YamlConfiguration y = YamlConfiguration.loadConfiguration(file);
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

    void save() {
        YamlConfiguration y = new YamlConfiguration();
        profiles.forEach((id, p) -> {
            for (String f : FIELDS) {
                y.set(id + "." + f, Math.round(get(p, f) * 100) / 100.0);
            }
        });
        try {
            y.save(file);
        } catch (IOException e) {
            log.warning("Couldn't save the player profiles: " + e.getMessage());
        }
    }

    private static double get(Profile p, String f) {
        return switch (f) {
            case "hits" -> p.hits; case "crits" -> p.crits; case "sprintHits" -> p.sprintHits;
            case "axeHits" -> p.axeHits; case "hitsTaken" -> p.hitsTaken; case "blocked" -> p.blocked;
            case "shots" -> p.shots; case "pearls" -> p.pearls; case "heals" -> p.heals;
            case "retreats" -> p.retreats; case "strafeLeft" -> p.strafeLeft; case "strafeRight" -> p.strafeRight;
            case "jumps" -> p.jumps; case "samples" -> p.samples; case "distance" -> p.distance;
            case "spamming" -> p.spamming; case "fights" -> p.fights; case "won" -> p.won; case "lost" -> p.lost;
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
            default -> { }
        }
    }
}
