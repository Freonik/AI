package cz.ai;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * Made-up gamer tags for bots that look like players ("SilentFox27", "xXFrostXx", "lazy_panda"): 3-16 letters,
 * digits and underscores like a real Minecraft name, built from a word list of our own. A tag is never the name of a
 * well-known real player (blocked-names.txt, also with digits or an xX..Xx frame around it).
 */
final class GamerTags {

    /** what Minecraft allows in a player name */
    static final Pattern VALID = Pattern.compile("[A-Za-z0-9_]{3,16}");

    private static final String[] FIRST = {
            "silent", "lazy", "crazy", "happy", "dark", "frozen", "swift", "quick", "sneaky", "sly", "wild", "lucky",
            "cosmic", "neon", "cyber", "retro", "hyper", "turbo", "mega", "ultra", "epic", "salty", "spicy", "sleepy",
            "angry", "fuzzy", "rusty", "golden", "silver", "crimson", "azure", "mossy", "stormy", "foggy", "sunny",
            "chill", "tiny", "big", "real", "just", "mr", "lil", "iron", "stone", "frost", "ember", "night", "pixel",
            "lunar", "solar", "void", "toxic", "nova", "red", "blue", "green", "purple", "orange", "grey", "white"
    };
    private static final String[] SECOND = {
            "fox", "wolf", "tiger", "panda", "koala", "otter", "penguin", "falcon", "hawk", "raven", "viper", "cobra",
            "shark", "bear", "lion", "rabbit", "bunny", "moose", "llama", "goat", "duck", "frog", "turtle", "squid",
            "creeper", "miner", "crafter", "builder", "digger", "archer", "knight", "warrior", "hunter", "ranger",
            "wizard", "pirate", "viking", "samurai", "gamer", "player", "potato", "cookie", "taco", "pickle", "waffle",
            "noodle", "mango", "melon", "cactus", "bacon", "toast", "muffin", "pebble", "comet", "rocket", "storm",
            "ghost", "shadow", "flame", "spark", "blaze", "thunder", "cloud", "river", "pixel", "byte", "golem",
            "pickaxe", "anvil", "beacon", "redstone", "diamond", "emerald", "obsidian", "torch", "lantern"
    };
    private static final String[] SUFFIX = {"PvP", "MC", "HD", "TV", "XD", "Pro", "LP"};

    private static final List<String> BLOCKED = load();

    private GamerTags() {
    }

    /** A new tag that {@code taken} doesn't refuse (names in use by bots and players). */
    static String next(Predicate<String> taken) {
        ThreadLocalRandom r = ThreadLocalRandom.current();
        for (int attempt = 0; attempt < 100; attempt++) {
            String tag = make(r);
            if (VALID.matcher(tag).matches() && !blocked(tag) && !taken.test(tag)) {
                return tag;
            }
        }
        String tag;
        do {
            tag = "Player" + (1000 + r.nextInt(9000));
        } while (taken.test(tag));
        return tag;
    }

    private static String make(ThreadLocalRandom r) {
        String a = pick(r, FIRST), b = pick(r, SECOND);
        return switch (r.nextInt(10)) {
            case 0 -> cap(a) + cap(b);                                   // SilentFox
            case 1 -> cap(a) + cap(b) + number(r);                       // SilentFox27
            case 2 -> b + number(r);                                     // fox2011
            case 3 -> a + "_" + b;                                       // silent_fox
            case 4 -> "xX" + cap(r.nextBoolean() ? b : a + cap(b)) + "Xx"; // xXFoxXx, xXSilentFoxXx
            case 5 -> cap(b) + "_" + number(r);                          // Fox_07
            case 6 -> a + b;                                             // silentfox
            case 7 -> cap(b) + pick(r, SUFFIX);                          // FoxPvP
            case 8 -> "_" + cap(a) + cap(b) + "_";                       // _SilentFox_
            default -> cap(a) + "_" + cap(b) + r.nextInt(10);            // Silent_Fox7
        };
    }

    /** A number as players put it after their names: 1-2 digits, sometimes a birth year. */
    private static String number(ThreadLocalRandom r) {
        return switch (r.nextInt(4)) {
            case 0 -> String.valueOf(2000 + r.nextInt(16));
            case 1 -> String.format(Locale.ROOT, "%02d", r.nextInt(100));
            default -> String.valueOf(1 + r.nextInt(99));
        };
    }

    private static String pick(ThreadLocalRandom r, String[] words) {
        return words[r.nextInt(words.length)];
    }

    private static String cap(String s) {
        return Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    /** Is it a real well-known player's name, or one of those decorated with digits, underscores or xX..Xx? */
    static boolean blocked(String tag) {
        String lower = tag.toLowerCase(Locale.ROOT);
        String core = core(lower);
        for (String b : BLOCKED) {
            String bc = core(b);
            if (lower.equals(b) || core.equals(bc) || (bc.length() >= 5 && core.contains(bc))) {
                return true;
            }
        }
        return false;
    }

    /** The letters of a name without its frame (xX..Xx), digits and underscores. */
    private static String core(String lower) {
        String s = lower;
        if (s.length() > 4 && s.startsWith("xx") && s.endsWith("xx")) {
            s = s.substring(2, s.length() - 2);
        }
        return s.replaceAll("[0-9_]", "");
    }

    private static List<String> load() {
        List<String> list = new ArrayList<>();
        try (InputStream in = GamerTags.class.getResourceAsStream("/blocked-names.txt")) {
            if (in == null) {
                throw new IllegalStateException("blocked-names.txt is missing from the plugin");
            }
            BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            for (String line; (line = reader.readLine()) != null; ) {
                line = line.trim();
                if (!line.isEmpty() && !line.startsWith("#")) {
                    list.add(line.toLowerCase(Locale.ROOT));
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("can't read blocked-names.txt", e);
        }
        return List.copyOf(list);
    }
}
