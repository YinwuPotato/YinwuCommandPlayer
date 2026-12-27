package io.yinwu.commandplayer;

import org.bukkit.Location;

import java.io.File;
import java.io.FileWriter;
import java.io.PrintWriter;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * 审计日志：把假人的关键操作写进 {@code plugins/YinwuCommandPlayer/bots.log}。
 *
 * <p>因为"所有人都能召假人"，出问题时得能查是谁干的。控制台只保留一行 info（不刷屏）。
 * 每行格式：
 * <pre>
 * 2026-10-07 11:20:31  spawn  by=Alex  bot=bot_Alex  at=overworld -13.4/110.0/13.1
 * </pre>
 */
final class Audit {

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static YinwuCommandPlayer plugin;

    private Audit() {
    }

    static void init(YinwuCommandPlayer owner) {
        plugin = owner;
    }

    static void log(String action, String who, String bot, Location at) {
        if (plugin == null) {
            return;
        }
        String where = (at == null || at.getWorld() == null)
                ? "-"
                : at.getWorld().getName() + " " + String.format("%.1f/%.1f/%.1f", at.getX(), at.getY(), at.getZ());
        String line = LocalDateTime.now().format(TIME)
                + "  " + action
                + "  by=" + (who == null ? "?" : who)
                + "  bot=" + (bot == null ? "?" : bot)
                + "  at=" + where;
        try {
            File dir = plugin.getDataFolder();
            if (!dir.isDirectory() && !dir.mkdirs()) {
                return;
            }
            try (PrintWriter out = new PrintWriter(new FileWriter(new File(dir, "bots.log"), true))) {
                out.println(line);
            }
        } catch (Throwable t) {
            Log.warn("写 bots.log 失败：" + t);
        }
    }
}
