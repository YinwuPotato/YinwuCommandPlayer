package io.yinwu.commandplayer;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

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

    private BotStore() {
    }

    private static File file(YinwuCommandPlayer plugin) {
        return new File(plugin.getDataFolder(), "bots.yml");
    }

    /** 读全部记录（文件不存在/坏掉都返回空表，绝不让插件起不来）。 */
    static List<Entry> load(YinwuCommandPlayer plugin) {
        List<Entry> out = new ArrayList<>();
        try {
            File f = file(plugin);
            if (!f.isFile()) {
                return out;
            }
            YamlConfiguration yaml = YamlConfiguration.loadConfiguration(f);
            ConfigurationSection root = yaml.getConfigurationSection("bots");
            if (root == null) {
                return out;
            }
            for (String key : root.getKeys(false)) {
                ConfigurationSection s = root.getConfigurationSection(key);
                if (s == null) {
                    continue;
                }
                out.add(new Entry(
                        s.getString("name", key),
                        s.getString("creator", "?"),
                        s.getString("creator-uuid", ""),
                        s.getString("dimension", "minecraft:overworld"),
                        s.getDouble("x"), s.getDouble("y"), s.getDouble("z"),
                        (float) s.getDouble("yaw"), (float) s.getDouble("pitch")));
            }
        } catch (Throwable t) {
            Log.stack("读 bots.yml 失败（本次不召回任何假人）", t);
        }
        return out;
    }

    /** 覆盖写整份（调用点都在非区域线程或按间隔调用，量很小）。 */
    static void save(YinwuCommandPlayer plugin, Map<String, Entry> bots) {
        try {
            File f = file(plugin);
            if (!f.getParentFile().isDirectory() && !f.getParentFile().mkdirs()) {
                Log.warn("建插件数据目录失败，无法持久化假人");
                return;
            }
            YamlConfiguration yaml = new YamlConfiguration();
            Map<String, Object> root = new LinkedHashMap<>();
            for (Map.Entry<String, Entry> e : bots.entrySet()) {
                Entry v = e.getValue();
                Map<String, Object> one = new LinkedHashMap<>();
                one.put("name", v.name());
                one.put("creator", v.creator());
                one.put("creator-uuid", v.creatorUuid());
                one.put("dimension", v.dimension());
                one.put("x", v.x());
                one.put("y", v.y());
                one.put("z", v.z());
                one.put("yaw", (double) v.yaw());
                one.put("pitch", (double) v.pitch());
                root.put(e.getKey(), one);
            }
            yaml.set("bots", root);
            yaml.save(f);
        } catch (Throwable t) {
            Log.stack("写 bots.yml 失败", t);
        }
    }
}
