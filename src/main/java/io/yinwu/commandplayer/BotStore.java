package io.yinwu.commandplayer;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;

/**
 * 假人持久化（重启后自动召回）。
 *
 * <p>文件：{@code plugins/YinwuCommandPlayer/bots.yml}
 * <pre>
 * bots:
 *   bot_Alex:
 *     creator: Alex
 *     creator-uuid: e01305f1-...
 *     dimension: minecraft:overworld
 *     x: -13.4
 *     y: 110.0
 *     z: 13.1
 *     yaw: 0.0
 *     pitch: 0.0
 * </pre>
 */
final class BotStore {

    /** 一条待召回的记录。 */
    record Entry(String name, String creator, String creatorUuid, String dimension,
                 double x, double y, double z, float yaw, float pitch) {
    }

    private final Path file;
    private final Executor executor;
    private final Object ioLock = new Object();
    // 名单包含在线、等待区域任务及暂时找不到世界的假人。只有确实移除才删除记录。
    private final Map<String, Entry> roster = new LinkedHashMap<>();
    private boolean writable;
    private boolean dirty;
    private boolean queued;
    private boolean closed;

    BotStore(File directory, Executor executor) {
        this.file = directory.toPath().resolve("bots.yml");
        this.executor = executor;
        try {
            if (!Files.notExists(file)) {
                readRoster();
            }
            writable = true;
        } catch (IOException | InvalidConfigurationException | IllegalArgumentException error) {
            roster.clear();
            Log.stack("读取 bots.yml 失败，本次不召回也不覆盖原文件，请修复后重启", error);
        }
    }

    private void readRoster() throws IOException, InvalidConfigurationException {
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.load(file.toFile());
        ConfigurationSection root = yaml.getConfigurationSection("bots");
        if (root == null) {
            throw new InvalidConfigurationException("bots.yml 缺少 bots 数据段");
        }
        for (String key : root.getKeys(false)) {
            ConfigurationSection s = root.getConfigurationSection(key);
            if (s == null) {
                throw new InvalidConfigurationException("假人记录格式错误: " + key);
            }
            Entry entry = new Entry(s.getString("name", key), s.getString("creator", "?"),
                    s.getString("creator-uuid", ""), s.getString("dimension", "minecraft:overworld"),
                    s.getDouble("x"), s.getDouble("y"), s.getDouble("z"),
                    (float) s.getDouble("yaw"), (float) s.getDouble("pitch"));
            if (roster.putIfAbsent(Names.key(entry.name()), entry) != null) {
                throw new InvalidConfigurationException("假人名单中存在重名: " + entry.name());
            }
        }
    }

    synchronized List<Entry> entries() {
        return List.copyOf(roster.values());
    }

    synchronized boolean contains(String key) {
        return roster.containsKey(key);
    }

    synchronized void remember(Entry entry) {
        if (closed) {
            return;
        }
        Entry previous = roster.put(Names.key(entry.name()), entry);
        if (!entry.equals(previous)) {
            dirty = true;
        }
    }

    synchronized void forget(String key) {
        if (!closed && roster.remove(key) != null) {
            dirty = true;
        }
    }

    /** 同一时间最多排一个待写任务。排队期间的多次变更会合并为最新快照。 */
    void saveAsync() {
        synchronized (this) {
            if (closed || !writable || !dirty || queued) {
                return;
            }
            queued = true;
        }
        try {
            executor.execute(this::flush);
        } catch (RuntimeException ex) {
            synchronized (this) {
                queued = false;
            }
            Log.stack("假人存盘任务未能入队，将在下次保存时重试", ex);
        }
    }

    /** 关服时调度器可能已停止，不能依赖已排队的异步任务。 */
    void close(boolean persist) {
        synchronized (this) {
            closed = true;
            if (!persist) {
                writable = false;
            }
        }
        flush();
    }

    private void flush() {
        // 先取得写锁再取快照，即使关服与异步任务交错，旧快照也不会覆盖最后一次保存。
        synchronized (ioLock) {
            Map<String, Entry> snapshot;
            synchronized (this) {
                queued = false;
                if (!writable || !dirty) {
                    return;
                }
                snapshot = new LinkedHashMap<>(roster);
                dirty = false;
            }
            try {
                writeSnapshot(snapshot);
            } catch (IOException | RuntimeException ex) {
                synchronized (this) {
                    dirty = true;
                }
                Log.stack("写 bots.yml 失败，保留原文件", ex);
            }
        }
    }

    private void writeSnapshot(Map<String, Entry> snapshot) throws IOException {
        YamlConfiguration yaml = new YamlConfiguration();
        ConfigurationSection root = yaml.createSection("bots");
        for (Map.Entry<String, Entry> pair : snapshot.entrySet()) {
            Entry value = pair.getValue();
            ConfigurationSection row = root.createSection(pair.getKey());
            row.set("name", value.name());
            row.set("creator", value.creator());
            row.set("creator-uuid", value.creatorUuid());
            row.set("dimension", value.dimension());
            row.set("x", value.x());
            row.set("y", value.y());
            row.set("z", value.z());
            row.set("yaw", (double) value.yaw());
            row.set("pitch", (double) value.pitch());
        }

        Files.createDirectories(file.getParent());
        Path temporary = Files.createTempFile(file.getParent(), "bots-", ".tmp");
        try {
            yaml.save(temporary.toFile());
            try {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException ex) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temporary);
        }
    }
}
