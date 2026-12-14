package cz.ai;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.arguments.DoubleArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.suggestion.SuggestionProvider;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.World;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.block.Block;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.AbstractArrow;
import org.bukkit.entity.Arrow;
import org.bukkit.entity.Husk;
import org.bukkit.entity.LivingEntity;
import org.bukkit.inventory.EntityEquipment;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.Vector;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Consumer;

public final class AiPlugin extends JavaPlugin {

    /** the techniques /ai move tries out */
    private static final List<String> MOVES = List.of("smash", "spear", "tower", "potions", "clutch", "dodge", "totem");
    /** the bites of a golden apple /ai eat tries, each disturbed its own way */
    private static final List<String> BITES = List.of("still", "switch", "cleared", "totem", "knockback", "pearl", "frozen");
    /** ticks a test fight's bot stays after the fight, to take down what it built */
    private static final int LINGER = 60;

    private Reputation reputation;
    private Profiles profiles;
    private Bots bots;
    private Rules rules;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        reputation = new Reputation(new File(getDataFolder(), "reputation.yml"), getLogger());
        profiles = new Profiles(new File(getDataFolder(), "profiles.yml"), getLogger());
        bots = new Bots(this, reputation, profiles);
        rules = new Rules(this, bots);
        readConfig();
        getServer().getPluginManager().registerEvents(rules, this);
        getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, event ->
                event.registrar().register(command().build(), "The faction bots", List.of()));
        Bukkit.getScheduler().runTask(this, bots::start);
        getLogger().info("Factions: " + String.join(", ", bots.factions.stream().map(f -> f.id + " (" + f.members + ")").toList()));
    }

    @Override
    public void onDisable() {
        if (bots != null) {
            bots.clear();
        }
        // right now: a disabled plugin can't start tasks
        if (reputation != null) {
            reputation.save(this, false);
        }
        if (profiles != null) {
            profiles.save(this, false);
        }
    }

    /**
     * (Re)reads config.yml. The bots, reputations and profiles stay; bots already out keep the gear they came with,
     * new ones come as the config says.
     */
    private void readConfig() {
        reloadConfig();
        reputation.hostileBelow = getConfig().getDouble("hostile-below", -30);
        reputation.criminalBelow = getConfig().getDouble("criminal-below", -100);
        reputation.recovery = getConfig().getDouble("recovery-per-minute", 1);
        bots.factions = List.copyOf(Faction.load(getConfig().getConfigurationSection("factions"), getLogger()));
        rules.read(getConfig());
        bots.lookLikePlayers = getConfig().getBoolean("look-like-players", true);
        bots.actLikePlayers = getConfig().getBoolean("act-like-players", true);
        bots.chatChance = getConfig().getDouble("chat-after-fights", 0.2);
        profiles.halfLife = Math.max(0, getConfig().getDouble("learning.profile-half-life-days", 14)) * 86_400_000;
        profiles.tactics.window = (int) Math.round(Math.max(1, getConfig().getDouble("learning.tactic-window-seconds", 10)) * 20);
        profiles.tactics.discount = Math.max(0, Math.min(1, getConfig().getDouble("learning.tactic-memory", 0.95)));
    }

    /** Why config.yml can't be read, or null if it can (a broken file would otherwise load as no factions at all). */
    private String configProblem() {
        try {
            new YamlConfiguration().load(new File(getDataFolder(), "config.yml"));
            return null;
        } catch (IOException | InvalidConfigurationException e) {
            return e.getMessage();
        }
    }

    // ------------------------------------------------------------------ /ai

    private LiteralArgumentBuilder<CommandSourceStack> command() {
        SuggestionProvider<CommandSourceStack> factions = (ctx, b) -> {
            bots.factions.forEach(f -> b.suggest(f.id));
            return b.buildFuture();
        };
        SuggestionProvider<CommandSourceStack> moves = (ctx, b) -> {
            MOVES.forEach(b::suggest);
            return b.buildFuture();
        };
        SuggestionProvider<CommandSourceStack> players = (ctx, b) -> {
            Bukkit.getOnlinePlayers().forEach(p -> b.suggest(p.getName()));
            return b.buildFuture();
        };
        return Commands.literal("ai")
                .requires(s -> s.getSender().hasPermission("ai.admin"))
                .then(Commands.literal("list").executes(this::list))
                .then(Commands.literal("reload").executes(ctx -> {
                    String problem = configProblem();
                    if (problem != null) {
                        say(ctx, "config.yml is broken, nothing reloaded: " + problem);
                        getLogger().warning("Reload refused, config.yml is broken: " + problem);
                        return 0;
                    }
                    readConfig();
                    say(ctx, "Reloaded: " + bots.factions.size() + " factions.");
                    return Command.SINGLE_SUCCESS;
                }))
                .then(Commands.literal("clear").executes(ctx -> {
                    int n = bots.all().size();
                    bots.clear();
                    say(ctx, "Removed " + n + " bots.");
                    return Command.SINGLE_SUCCESS;
                }))
                .then(Commands.literal("spawn").then(Commands.argument("faction", StringArgumentType.word()).suggests(factions)
                        .executes(ctx -> spawn(ctx, here(ctx)))
                        .then(Commands.argument("x", DoubleArgumentType.doubleArg())
                                .then(Commands.argument("y", DoubleArgumentType.doubleArg())
                                        .then(Commands.argument("z", DoubleArgumentType.doubleArg())
                                                .executes(ctx -> spawn(ctx, at(ctx))))))))
                .then(Commands.literal("spar").then(Commands.argument("faction", StringArgumentType.word()).suggests(factions)
                        .executes(ctx -> spar(ctx, here(ctx)))
                        .then(Commands.argument("x", DoubleArgumentType.doubleArg())
                                .then(Commands.argument("y", DoubleArgumentType.doubleArg())
                                        .then(Commands.argument("z", DoubleArgumentType.doubleArg())
                                                .executes(ctx -> spar(ctx, at(ctx))))))))
                .then(Commands.literal("duel").then(Commands.argument("faction", StringArgumentType.word()).suggests(factions)
                        .then(Commands.argument("skill1", DoubleArgumentType.doubleArg(0, 1))
                                .then(Commands.argument("skill2", DoubleArgumentType.doubleArg(0, 1))
                                        .executes(ctx -> skillDuel(ctx, here(ctx)))
                                        .then(Commands.argument("x", DoubleArgumentType.doubleArg())
                                                .then(Commands.argument("y", DoubleArgumentType.doubleArg())
                                                        .then(Commands.argument("z", DoubleArgumentType.doubleArg())
                                                                .executes(ctx -> skillDuel(ctx, at(ctx))))))))))
                .then(Commands.literal("drill").then(Commands.argument("faction", StringArgumentType.word()).suggests(factions)
                        .executes(ctx -> drill(ctx, here(ctx)))
                        .then(Commands.argument("x", DoubleArgumentType.doubleArg())
                                .then(Commands.argument("y", DoubleArgumentType.doubleArg())
                                        .then(Commands.argument("z", DoubleArgumentType.doubleArg())
                                                .executes(ctx -> drill(ctx, at(ctx))))))))
                .then(Commands.literal("course").then(Commands.argument("faction", StringArgumentType.word()).suggests(factions)
                        .then(Commands.argument("x", DoubleArgumentType.doubleArg())
                                .then(Commands.argument("y", DoubleArgumentType.doubleArg())
                                        .then(Commands.argument("z", DoubleArgumentType.doubleArg())
                                                .then(Commands.argument("tx", DoubleArgumentType.doubleArg())
                                                        .then(Commands.argument("ty", DoubleArgumentType.doubleArg())
                                                                .then(Commands.argument("tz", DoubleArgumentType.doubleArg())
                                                                        .executes(ctx -> duel(ctx, at(ctx), at(ctx, "tx", "ty", "tz"), true, "Course", b -> { }))))))))))
                .then(Commands.literal("move").then(Commands.argument("move", StringArgumentType.word()).suggests(moves)
                        .then(Commands.argument("faction", StringArgumentType.word()).suggests(factions)
                                .then(Commands.argument("x", DoubleArgumentType.doubleArg())
                                        .then(Commands.argument("y", DoubleArgumentType.doubleArg())
                                                .then(Commands.argument("z", DoubleArgumentType.doubleArg())
                                                        .executes(ctx -> move(ctx, at(ctx)))))))))
                .then(Commands.literal("eat").then(Commands.argument("faction", StringArgumentType.word()).suggests(factions)
                        .then(Commands.argument("x", DoubleArgumentType.doubleArg())
                                .then(Commands.argument("y", DoubleArgumentType.doubleArg())
                                        .then(Commands.argument("z", DoubleArgumentType.doubleArg())
                                                .executes(ctx -> eat(ctx, at(ctx))))))))
                .then(Commands.literal("rep").then(Commands.argument("player", StringArgumentType.word()).suggests(players)
                        .executes(ctx -> rep(ctx, false))
                        .then(Commands.literal("reset").executes(ctx -> rep(ctx, true)))))
                .then(Commands.literal("profile").then(Commands.argument("player", StringArgumentType.word()).suggests(players)
                        .executes(this::profile)));
    }

    private static void say(CommandContext<CommandSourceStack> ctx, String text) {
        ctx.getSource().getSender().sendMessage(Component.text(text));
    }

    private static Location here(CommandContext<CommandSourceStack> ctx) {
        return ctx.getSource().getLocation();
    }

    private static Location at(CommandContext<CommandSourceStack> ctx) {
        return at(ctx, "x", "y", "z");
    }

    private static Location at(CommandContext<CommandSourceStack> ctx, String x, String y, String z) {
        World w = ctx.getSource().getLocation().getWorld();
        if (w == null) {
            w = Bukkit.getWorlds().getFirst();
        }
        return new Location(w, DoubleArgumentType.getDouble(ctx, x), DoubleArgumentType.getDouble(ctx, y),
                DoubleArgumentType.getDouble(ctx, z));
    }

    private Faction faction(CommandContext<CommandSourceStack> ctx) {
        Faction f = bots.faction(StringArgumentType.getString(ctx, "faction"));
        if (f == null) {
            say(ctx, "No such faction. Factions: " + String.join(", ", bots.factions.stream().map(x -> x.id).toList()));
        }
        return f;
    }

    /** Every bot with its faction - the one place that still names it when the bots look like players. */
    private int list(CommandContext<CommandSourceStack> ctx) {
        List<Bot> all = bots.all();
        CommandSender s = ctx.getSource().getSender();
        s.sendMessage(Component.text(all.size() + " bots:", NamedTextColor.GRAY));
        for (Bot b : all) {
            Location l = b.body.getLocation();
            s.sendMessage(b.displayName().append(Component.text(" [" + b.faction.name + "]", b.faction.color))
                    .append(Component.text(String.format(Locale.ROOT, " (%s) %s %.0f %.0f %.0f, health %.1f, %s",
                            b.faction.id, l.getWorld().getName(), l.getX(), l.getY(), l.getZ(), b.body.getHealth(),
                            b.target == null ? "at peace" : "fighting " + b.target.getName()), NamedTextColor.GRAY)));
        }
        long described = all.stream().filter(b -> b.body.getDescription() != null).count();
        getLogger().info("Bots: " + all.size() + ", " + described + " with a faction line under the name");
        return Command.SINGLE_SUCCESS;
    }

    private int spawn(CommandContext<CommandSourceStack> ctx, Location at) {
        Faction f = faction(ctx);
        if (f == null) {
            return 0;
        }
        Bot b = bots.spawn(f, at);
        say(ctx, "Spawned " + b.name + " (" + f.id + ").");
        getLogger().info("Spawned " + b.name + " (" + f.id + ") at " + at.getBlockX() + " " + at.getBlockY() + " " + at.getBlockZ());
        return Command.SINGLE_SUCCESS;
    }

    /** A test fight: the faction's bot against a husk in iron armour with an iron sword; the result is logged. */
    private int spar(CommandContext<CommandSourceStack> ctx, Location at) {
        return duel(ctx, at, at.clone().add(6, 0, 0), false, "Spar", b -> { });
    }

    /**
     * The test fight, with the husk at a given place; on a course (/ai course) the husk stands still there (no AI),
     * so the bot has to find its way to it - around walls, through gaps, up steps.
     */
    private int duel(CommandContext<CommandSourceStack> ctx, Location at, Location huskAt, boolean course, String label,
                     Consumer<Bot> setup) {
        Faction f = faction(ctx);
        if (f == null) {
            return 0;
        }
        Bot b = bots.spawn(f, at);
        setup.accept(b);
        Husk husk = at.getWorld().spawn(huskAt, Husk.class, h -> {
            EntityEquipment eq = h.getEquipment();
            eq.setHelmet(ItemStack.of(Material.IRON_HELMET));
            eq.setChestplate(ItemStack.of(Material.IRON_CHESTPLATE));
            eq.setLeggings(ItemStack.of(Material.IRON_LEGGINGS));
            eq.setBoots(ItemStack.of(Material.IRON_BOOTS));
            eq.setItemInMainHand(ItemStack.of(Material.IRON_SWORD));
            h.setPersistent(false);
            h.setRemoveWhenFarAway(false);
            h.setAI(!course);
        });
        b.forced = husk;
        husk.setTarget(b.body);
        say(ctx, label + ": " + b.name + " against a husk.");
        BukkitTask[] task = new BukkitTask[1];
        int[] t = {0, 0};  // ticks, and the tick it ended
        String[] result = {null};
        task[0] = Bukkit.getScheduler().runTaskTimer(this, () -> {
            t[0]++;
            if (husk.isValid() && !husk.isDead()) {
                husk.setTarget(b.body);
            }
            boolean botDown = !b.alive(), huskDown = !husk.isValid() || husk.isDead();
            if (result[0] == null && (botDown || huskDown || t[0] >= 1200)) {
                result[0] = huskDown && !botDown ? "won" : botDown && !huskDown ? "lost" : "no winner";
                t[1] = t[0];
                husk.remove();
            }
            // after the fight a few seconds to itself: what it put into the world (a tower) it takes down again
            if (result[0] != null && (botDown || t[0] - t[1] >= LINGER)) {
                String line = String.format(Locale.ROOT, "%s %s: %s in %d ticks (hits %d, crits %d, missed %d, health %.1f, moved %.1f, apples %d/%d%s, left %d)",
                        label, f.id, result[0], t[1], b.hitsDone, b.critsDone, b.missed, botDown ? 0 : b.body.getHealth(),
                        b.body.getLocation().distance(at), b.applesEaten, b.applesDone, b.moves.report(), b.moves.leftInWorld());
                getLogger().info(line);
                say(ctx, line);
                husk.remove();
                b.body.remove();
                bots.forget(b);
                task[0].cancel();
            }
        }, 1L, 1L);
        return Command.SINGLE_SUCCESS;
    }

    /**
     * A try of one of the techniques ({@link Moves}), the bot of that faction handed the kit for it, the result
     * logged: smash (a mace and wind charges), spear, tower (16 blocks; the husk stands on a 6-block pillar next to
     * it) and potions (healing and strength; it starts at 6 health) are test fights against a husk; clutch knocks it
     * off a 20-block pillar with a water bucket; dodge shoots 6 arrows at it from 21 blocks; totem gives it one and
     * then a deadly hit.
     */
    private int move(CommandContext<CommandSourceStack> ctx, Location at) {
        String move = StringArgumentType.getString(ctx, "move").toLowerCase(Locale.ROOT);
        String label = move.substring(0, 1).toUpperCase(Locale.ROOT) + move.substring(1);
        return switch (move) {
            case "smash" -> duel(ctx, at, at.clone().add(6, 0, 0), false, label, b -> {
                b.moves.mace = ItemStack.of(Material.MACE);
                b.moves.windCharges = 8;
            });
            case "spear" -> duel(ctx, at, at.clone().add(10, 0, 0), false, label,
                    b -> b.moves.spear = ItemStack.of(Material.NETHERITE_SPEAR));
            case "tower" -> {
                Location top = at.getBlock().getLocation().add(3, 0, 0);
                for (int k = 0; k < 6; k++) {
                    top.getBlock().setType(Material.STONE);
                    top.add(0, 1, 0);
                }
                yield duel(ctx, at, top.add(0.5, 0, 0.5), true, label, b -> b.moves.blocks = ItemStack.of(Material.COBBLESTONE, 16));
            }
            case "potions" -> duel(ctx, at, at.clone().add(6, 0, 0), false, label, b -> {
                b.moves.healing = 2;
                b.moves.strength = 1;
                b.body.setHealth(6);
            });
            case "clutch" -> clutch(ctx, at);
            case "dodge" -> dodge(ctx, at);
            case "totem" -> totem(ctx, at);
            default -> {
                say(ctx, "No such move. Moves: " + String.join(", ", MOVES));
                yield 0;
            }
        };
    }

    /** A bot with a water bucket on a 20-block pillar, knocked off it: the fall, its health and the water after. */
    private int clutch(CommandContext<CommandSourceStack> ctx, Location at) {
        Faction f = faction(ctx);
        if (f == null) {
            return 0;
        }
        Block base = at.getBlock();
        for (int k = 0; k < 20; k++) {
            base.getRelative(0, k, 0).setType(Material.STONE);
        }
        Location top = base.getLocation().add(0.5, 20, 0.5);
        Bot b = bots.spawn(f, top);
        b.moves.water = true;
        int[] t = {0, 0};  // ticks, and ticks on the ground since it came down
        BukkitTask[] task = new BukkitTask[1];
        task[0] = Bukkit.getScheduler().runTaskTimer(this, () -> {
            t[0]++;
            if (t[0] <= 6 && b.body.getY() > top.getY() - 1) {  // knocked off the edge
                b.body.setVelocity(new Vector(0.45, b.body.getVelocity().getY(), 0));
            }
            boolean down = b.body.getY() < top.getY() - 5 && (b.body.isOnGround() || b.body.isInWater());
            t[1] = down ? t[1] + 1 : 0;
            if (!b.alive() || t[1] >= 40 || t[0] >= 400) {
                String line = String.format(Locale.ROOT, "Clutch %s: health %.1f, fell %.1f%s, left %d", f.id,
                        b.alive() ? b.body.getHealth() : 0, top.getY() - b.body.getY(), b.moves.report(), b.moves.leftInWorld());
                getLogger().info(line);
                say(ctx, line);
                b.body.remove();
                bots.forget(b);
                task[0].cancel();
            }
        }, 1L, 1L);
        return Command.SINGLE_SUCCESS;
    }

    /** Six arrows shot at a bot standing at peace, from 21 blocks, aimed at its middle with the drop allowed for. */
    private int dodge(CommandContext<CommandSourceStack> ctx, Location at) {
        Faction f = faction(ctx);
        if (f == null) {
            return 0;
        }
        Bot b = bots.spawn(f, at);
        int[] t = {0, 0, 0};  // ticks, arrows, hits
        BukkitTask[] task = new BukkitTask[1];
        task[0] = Bukkit.getScheduler().runTaskTimer(this, () -> {
            t[0]++;
            if (b.body.getHealth() < 20) {  // the last arrow got it
                t[2]++;
                b.body.setHealth(20);
            }
            if (t[0] % 40 == 0 && t[1] < 6) {
                Location me = b.body.getLocation();
                Location from = me.clone().add(21, 1.5, 0);
                // 7 ticks at 3 blocks a tick: aimed 1.3 blocks high for the drop
                Vector dir = me.clone().add(0, 0.9 + 1.3, 0).toVector().subtract(from.toVector());
                Arrow a = from.getWorld().spawnArrow(from, dir, 3f, 0f);
                a.setPickupStatus(AbstractArrow.PickupStatus.DISALLOWED);
                t[1]++;
            }
            if (!b.alive() || t[0] >= 6 * 40 + 40) {
                String line = String.format(Locale.ROOT, "Dodge %s: hit %d of %d%s", f.id, t[2], t[1], b.moves.report());
                getLogger().info(line);
                say(ctx, line);
                b.body.remove();
                bots.forget(b);
                task[0].cancel();
            }
        }, 1L, 1L);
        return Command.SINGLE_SUCCESS;
    }

    /** A bot with a totem of undying at 4 health, then a deadly hit: does the game save it? */
    private int totem(CommandContext<CommandSourceStack> ctx, Location at) {
        Faction f = faction(ctx);
        if (f == null) {
            return 0;
        }
        Bot b = bots.spawn(f, at);
        b.moves.totems = 1;
        b.body.setHealth(4);
        int[] t = {0};
        BukkitTask[] task = new BukkitTask[1];
        task[0] = Bukkit.getScheduler().runTaskTimer(this, () -> {
            t[0]++;
            if (t[0] == 20 && b.alive()) {
                b.body.damage(100);
            }
            if (t[0] >= 40) {
                String line = String.format(Locale.ROOT, "Totem %s: %s, health %.1f%s", f.id,
                        b.alive() ? "alive" : "dead", b.alive() ? b.body.getHealth() : 0, b.moves.report());
                getLogger().info(line);
                say(ctx, line);
                b.body.remove();
                bots.forget(b);
                task[0].cancel();
            }
        }, 1L, 1L);
        return Command.SINGLE_SUCCESS;
    }

    /**
     * Golden apples eaten under fire: a bot with an apple for each of {@link #BITES}, each bite (from 6 health, its
     * effects cleared) disturbed its own way: not at all (still); 10 ticks in another item in hand (switch), the use
     * cleared (cleared), a hit with knockback (knockback), its pearl landing (pearl); a totem going into the off hand
     * (totem, a bot that gets low); or the whole bite in a loaded chunk that doesn't tick entities, so the server
     * never ticks its body (frozen). Logs how each bite ended - eaten (an apple fewer, with its effects), kept (cut
     * short: no apple used, no effects) or wrong - and the apples eaten, with effects, cut short and left.
     */
    private int eat(CommandContext<CommandSourceStack> ctx, Location at) {
        Faction f = faction(ctx);
        if (f == null) {
            return 0;
        }
        Bot b = bots.spawn(f, at);
        b.gapples = BITES.size();
        Location frozen = frozenSpot(at);
        List<String> ends = new ArrayList<>();
        int[] s = {-1, 0, 0, 0, 0, 0};  // the bite, ticks into it; apples left, eaten, with effects, cut short before it
        BukkitTask[] task = new BukkitTask[1];
        task[0] = Bukkit.getScheduler().runTaskTimer(this, () -> {
            if (s[0] >= 0 && b.alive()) {
                String bite = BITES.get(s[0]);
                if (++s[1] == 10) {
                    switch (bite) {
                        case "switch" -> b.setHeld(f.weapon);
                        case "cleared" -> b.body.clearActiveItem();
                        case "knockback" -> {
                            b.body.damage(2);
                            b.body.knockback(0.5, 1, 0);
                        }
                        case "pearl" -> b.pearlLanded(b.body.getLocation().add(3, 0, 0));
                        default -> { }
                    }
                }
                if (b.eating() && s[1] < 60) {
                    return;
                }
                int used = s[2] - b.gapples, ate = b.applesDone - s[3], good = b.applesEaten - s[4], cut = b.bitesCut - s[5];
                boolean effects = b.body.hasPotionEffect(PotionEffectType.ABSORPTION);
                boolean tested = switch (bite) {
                    case "totem" -> b.body.getEquipment().getItemInOffHand().getType() == Material.TOTEM_OF_UNDYING;
                    case "frozen" -> frozen != null;
                    default -> true;
                };
                ends.add(bite + " " + (!tested ? "untested" : used == 1 && ate == 1 && good == 1 && cut == 0 ? "eaten"
                        : used == 0 && ate == 0 && cut == 1 && !effects ? "kept" : "wrong"));
                if (frozen != null && bite.equals("frozen")) {
                    b.body.teleport(at);
                }
            }
            if (!b.alive() || ++s[0] == BITES.size()) {
                String line = String.format(Locale.ROOT, "Eat %s: %s; apples %d/%d, cut short %d, left %d of %d", f.id,
                        b.alive() ? String.join(", ", ends) : "died", b.applesEaten, b.applesDone, b.bitesCut, b.gapples,
                        BITES.size());
                getLogger().info(line);
                say(ctx, line);
                b.body.remove();
                bots.forget(b);
                task[0].cancel();
                return;
            }
            String bite = BITES.get(s[0]);
            b.body.clearActivePotionEffects();
            b.body.setHealth(6);
            if (bite.equals("totem")) {
                b.moves.totems = 1;
            } else if (bite.equals("frozen") && frozen != null) {
                b.body.teleport(frozen);
            }
            s[1] = 0;
            s[2] = b.gapples;
            s[3] = b.applesDone;
            s[4] = b.applesEaten;
            s[5] = b.bitesCut;
            b.startEating();
        }, 1L, 1L);
        return Command.SINGLE_SUCCESS;
    }

    /**
     * A spot east of there in a loaded chunk that doesn't tick entities (as just past a force-loaded area), or null.
     */
    private static Location frozenSpot(Location at) {
        World w = at.getWorld();
        for (int k = 1; k <= 8; k++) {
            Location l = at.clone().add(16 * k, 0, 0);
            int cx = l.getBlockX() >> 4, cz = l.getBlockZ() >> 4;
            if (w.isChunkLoaded(cx, cz) && w.getChunkAt(cx, cz).getLoadLevel() != Chunk.LoadLevel.ENTITY_TICKING) {
                return l;
            }
        }
        return null;
    }

    /**
     * A test of teamwork: three of the faction's bots against a buffed husk (iron armour and sword, 60 health,
     * Strength), and 32 blocks off one bot alone against another. Logs how long each took, and how the three spread
     * round their husk: each tick that one of them is at it and two are within 16 blocks of it, the widest angle
     * between two of them as seen from the husk - its median and how often it was 90 degrees or more.
     */
    private int drill(CommandContext<CommandSourceStack> ctx, Location at) {
        Faction f = faction(ctx);
        if (f == null) {
            return 0;
        }
        Location soloAt = at.clone().add(0, 0, 32);
        Husk squadHusk = buffedHusk(at.clone().add(10, 0, 0)), soloHusk = buffedHusk(soloAt.clone().add(10, 0, 0));
        List<Bot> squad = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            Bot b = bots.spawn(f, at.clone().add(0, 0, 1.5 * i - 1.5));
            b.forced = squadHusk;
            squad.add(b);
        }
        Bot solo = bots.spawn(f, soloAt);
        solo.forced = soloHusk;
        say(ctx, "Drill: three " + f.id + " bots against a husk, one alone against another.");
        List<Double> spread = new ArrayList<>();
        BukkitTask[] task = new BukkitTask[1];
        int[] t = {0}, squadDone = {0}, soloDone = {0};
        String[] squadResult = {null}, soloResult = {null};
        task[0] = Bukkit.getScheduler().runTaskTimer(this, () -> {
            t[0]++;
            if (squadResult[0] == null) {
                List<Bot> up = squad.stream().filter(Bot::alive).toList();
                boolean huskDown = !squadHusk.isValid() || squadHusk.isDead();
                if (up.isEmpty() || huskDown || t[0] >= 1200) {
                    squadResult[0] = huskDown && !up.isEmpty() ? "won" : up.isEmpty() && !huskDown ? "lost" : "no winner";
                    squadDone[0] = t[0];
                    squadHusk.remove();
                } else {
                    Location h = squadHusk.getLocation();  // the husk goes for the nearest of them
                    squadHusk.setTarget(up.stream().min(Comparator.comparingDouble(
                            b -> b.body.getLocation().distanceSquared(h))).orElseThrow().body);
                    double s = spread(squadHusk, up);
                    if (s >= 0) {
                        spread.add(s);
                    }
                }
            }
            if (soloResult[0] == null) {
                boolean botDown = !solo.alive(), huskDown = !soloHusk.isValid() || soloHusk.isDead();
                if (botDown || huskDown || t[0] >= 1200) {
                    soloResult[0] = huskDown && !botDown ? "won" : botDown && !huskDown ? "lost" : "no winner";
                    soloDone[0] = t[0];
                    soloHusk.remove();
                } else {
                    soloHusk.setTarget(solo.body);
                }
            }
            if (squadResult[0] != null && soloResult[0] != null) {
                List<Double> sorted = spread.stream().sorted().toList();
                double median = sorted.isEmpty() ? 0 : sorted.get(sorted.size() / 2);
                long wide = sorted.stream().filter(a -> a >= 90).count();
                String line = String.format(Locale.ROOT,
                        "Drill %s: squad %s in %d ticks, solo %s in %d ticks; spread median %.0f degrees, 90 or more %.0f%% of %d ticks (hits %s/%d, crits %d/%d)",
                        f.id, squadResult[0], squadDone[0], soloResult[0], soloDone[0], median,
                        sorted.isEmpty() ? 0 : 100.0 * wide / sorted.size(), sorted.size(),
                        String.join("+", squad.stream().map(b -> String.valueOf(b.hitsDone)).toList()), solo.hitsDone,
                        squad.stream().mapToInt(b -> b.critsDone).sum(), solo.critsDone);
                getLogger().info(line);
                say(ctx, line);
                for (Bot b : squad) {
                    b.body.remove();
                    bots.forget(b);
                }
                solo.body.remove();
                bots.forget(solo);
                task[0].cancel();
            }
        }, 1L, 1L);
        return Command.SINGLE_SUCCESS;
    }

    /** A husk to fight in a drill: iron armour and sword, 60 health, Strength I, an adult. */
    private static Husk buffedHusk(Location at) {
        return at.getWorld().spawn(at, Husk.class, h -> {
            EntityEquipment eq = h.getEquipment();
            eq.setHelmet(ItemStack.of(Material.IRON_HELMET));
            eq.setChestplate(ItemStack.of(Material.IRON_CHESTPLATE));
            eq.setLeggings(ItemStack.of(Material.IRON_LEGGINGS));
            eq.setBoots(ItemStack.of(Material.IRON_BOOTS));
            eq.setItemInMainHand(ItemStack.of(Material.IRON_SWORD));
            h.setAdult();
            h.setPersistent(false);
            h.setRemoveWhenFarAway(false);
            AttributeInstance hp = h.getAttribute(Attribute.MAX_HEALTH);
            if (hp != null) {
                hp.setBaseValue(60);
            }
            h.setHealth(60);
            h.addPotionEffect(new PotionEffect(PotionEffectType.STRENGTH, PotionEffect.INFINITE_DURATION, 0));
        });
    }

    /**
     * The widest angle (degrees) between two of the bots within 16 blocks of the entity, as seen from it; -1 unless
     * one of them is at it (within 4 blocks) and two are within 16.
     */
    private static double spread(LivingEntity around, List<Bot> squad) {
        Location c = around.getLocation();
        List<Double> bearings = new ArrayList<>();
        boolean at = false;
        for (Bot b : squad) {
            Location l = b.body.getLocation();
            double dx = l.getX() - c.getX(), dz = l.getZ() - c.getZ(), d = Math.hypot(dx, dz);
            if (d < 16) {
                bearings.add(Math.atan2(dz, dx));
                at |= d < 4;
            }
        }
        if (!at || bearings.size() < 2) {
            return -1;
        }
        double widest = 0;
        for (int i = 0; i < bearings.size(); i++) {
            for (int j = i + 1; j < bearings.size(); j++) {
                double a = Math.abs(bearings.get(i) - bearings.get(j));
                widest = Math.max(widest, a > Math.PI ? 2 * Math.PI - a : a);
            }
        }
        return Math.toDegrees(widest);
    }

    /**
     * A test of skill: two bots of the same faction (the same gear), one with skill1 and one with skill2, fight each
     * other; the result is logged.
     */
    private int skillDuel(CommandContext<CommandSourceStack> ctx, Location at) {
        Faction f = faction(ctx);
        if (f == null) {
            return 0;
        }
        double s1 = DoubleArgumentType.getDouble(ctx, "skill1"), s2 = DoubleArgumentType.getDouble(ctx, "skill2");
        Bot a = bots.spawn(f, at);
        Location there = at.clone().add(6, 0, 0);
        Bot b = bots.spawn(f, there);
        a.skill = s1;
        b.skill = s2;
        a.forced = b.body;
        b.forced = a.body;
        String name = String.format(Locale.ROOT, "Duel %s %.2f vs %.2f", f.id, s1, s2);
        say(ctx, name + ": " + a.name + " against " + b.name + ".");
        BukkitTask[] task = new BukkitTask[1];
        int[] t = {0};
        task[0] = Bukkit.getScheduler().runTaskTimer(this, () -> {
            t[0]++;
            boolean aDown = !a.alive(), bDown = !b.alive();
            if (aDown || bDown || t[0] >= 2400) {
                String winner = aDown == bDown ? "nobody" : String.format(Locale.ROOT, "%.2f", aDown ? s2 : s1);
                String line = String.format(Locale.ROOT,
                        "%s: %s won in %d ticks (hits %d/%d, crits %d/%d, missed %d/%d, health %.1f/%.1f, apples %d/%d %d/%d, bites cut short %d/%d)",
                        name, winner, t[0], a.hitsDone, b.hitsDone, a.critsDone, b.critsDone, a.missed, b.missed,
                        aDown ? 0 : a.body.getHealth(), bDown ? 0 : b.body.getHealth(),
                        a.applesEaten, a.applesDone, b.applesEaten, b.applesDone, a.bitesCut, b.bitesCut);
                getLogger().info(line);
                say(ctx, line);
                for (Bot x : List.of(a, b)) {
                    x.body.remove();
                    bots.forget(x);
                }
                task[0].cancel();
            }
        }, 1L, 1L);
        return Command.SINGLE_SUCCESS;
    }

    /**
     * The player of that name if the server knows them (online or played here before), else null and a message. Never
     * asks Mojang: that would block the server thread.
     */
    private static OfflinePlayer player(CommandContext<CommandSourceStack> ctx) {
        String name = StringArgumentType.getString(ctx, "player");
        OfflinePlayer p = Bukkit.getPlayerExact(name);
        if (p == null) {
            p = Bukkit.getOfflinePlayerIfCached(name);
        }
        if (p == null) {
            say(ctx, "No player called " + name + " has played here.");
        }
        return p;
    }

    private int rep(CommandContext<CommandSourceStack> ctx, boolean reset) {
        OfflinePlayer p = player(ctx);
        if (p == null) {
            return 0;
        }
        UUID id = p.getUniqueId();
        if (reset) {
            reputation.reset(id);
            say(ctx, "Reputation of " + p.getName() + " reset.");
            return Command.SINGLE_SUCCESS;
        }
        StringBuilder sb = new StringBuilder("Reputation of " + p.getName() + ":");
        for (Faction f : bots.factions) {
            double v = reputation.get(id, f.id);
            sb.append(String.format(Locale.ROOT, "\n  %s: %.0f%s", f.name, v, reputation.hostile(id, f) ? " (hostile)" : ""));
        }
        sb.append(String.format(Locale.ROOT, "\n  total: %.0f", reputation.total(id)));
        say(ctx, sb.toString());
        return Command.SINGLE_SUCCESS;
    }

    private int profile(CommandContext<CommandSourceStack> ctx) {
        OfflinePlayer p = player(ctx);
        if (p == null) {
            return 0;
        }
        if (!profiles.has(p.getUniqueId())) {
            say(ctx, "No fights with " + p.getName() + " yet.");
            return Command.SINGLE_SUCCESS;
        }
        Profiles.Profile pr = profiles.of(p.getUniqueId());
        StringBuilder sb = new StringBuilder(String.format(Locale.ROOT, """
                        How %s fights (%.0f%% sure, %.0f fights, %.0f won, %.0f lost):
                          crits %.0f%%, shield %.0f%%, axe %.0f%%, spam-clicking %.0f%%
                          bow %.0f%%, pearls %.0f%%, runs off hurt %.0f%%, strafes %s, keeps %.1f blocks away""",
                p.getName(), pr.confidence() * 100, pr.fights, pr.won, pr.lost, pr.critRate() * 100, pr.shieldRate() * 100,
                pr.axeRate() * 100, pr.spamRate() * 100, pr.bowRate() * 100, pr.pearlRate() * 100, pr.retreatRate() * 100,
                pr.strafeBias() > 0.3 ? "right" : pr.strafeBias() < -0.3 ? "left" : "both ways", pr.distance));
        for (Faction f : bots.factions) {  // what works against them: expected score (0-100%) and windows behind it
            String tactics = profiles.tactics.summary(f.id, p.getUniqueId());
            if (tactics != null) {
                sb.append("\n  tactics of ").append(f.name).append(": ").append(tactics);
            }
        }
        say(ctx, sb.toString());
        return Command.SINGLE_SUCCESS;
    }
}
