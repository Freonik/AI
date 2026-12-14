package cz.ai;

import org.bukkit.Bukkit;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.Plugin;

import java.io.File;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Logger;

/**
 * One of the plugin's YAML data files (reputation.yml, profiles.yml, tactics.yml), read and written so that nothing
 * gets lost: a file that can't be read is kept aside instead of being overwritten with nothing at the next save, and a
 * save goes to a temporary file first and then replaces the old one in one step, so a crash halfway leaves the old file
 * whole.
 * Saves can run in the background; a slower older save never overwrites a newer one.
 */
final class DataFile {

    private final File file;
    private final Logger log;
    /** numbers the snapshots in the order they were taken */
    private final AtomicLong taken = new AtomicLong();
    /** the newest snapshot on disk (guarded by this) */
    private long written;

    DataFile(File file, Logger log) {
        this.file = file;
        this.log = log;
    }

    /** The file's content: empty if there is none yet, or if it is broken (then it is renamed to *.broken-<time>). */
    YamlConfiguration load() {
        YamlConfiguration y = new YamlConfiguration();
        if (!file.exists()) {
            return y;
        }
        try {
            y.load(file);
            return y;
        } catch (IOException | InvalidConfigurationException e) {
            File aside = new File(file.getParentFile(), file.getName() + ".broken-" + System.currentTimeMillis());
            boolean kept = file.renameTo(aside);
            log.severe("Couldn't read " + file.getName() + " (" + e.getMessage() + "); "
                    + (kept ? "kept it as " + aside.getName() + ", " : "") + "starting with an empty one");
            return new YamlConfiguration();
        }
    }

    /**
     * Writes a snapshot, on a background thread or right now. The snapshot must not be touched by anyone else
     * afterwards. Right now is for onDisable, where the plugin may no longer schedule tasks.
     */
    void save(YamlConfiguration snapshot, Plugin plugin, boolean background) {
        long n = taken.incrementAndGet();
        if (background) {
            Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> write(snapshot, n));
        } else {
            write(snapshot, n);
        }
    }

    private synchronized void write(YamlConfiguration snapshot, long n) {
        if (n < written) {
            return;  // a newer one is already on disk
        }
        Path to = file.toPath(), tmp = to.resolveSibling(file.getName() + ".tmp");
        try {
            Files.createDirectories(to.getParent());
            Files.writeString(tmp, snapshot.saveToString(), StandardCharsets.UTF_8);
            try (FileChannel c = FileChannel.open(tmp, StandardOpenOption.WRITE)) {
                c.force(true);  // on the disk before it replaces the old file
            }
            try {
                Files.move(tmp, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, to, StandardCopyOption.REPLACE_EXISTING);
            }
            written = n;
        } catch (IOException e) {
            log.warning("Couldn't save " + file.getName() + ": " + e);
        }
    }
}
