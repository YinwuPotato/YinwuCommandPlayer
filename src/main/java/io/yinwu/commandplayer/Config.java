package io.yinwu.commandplayer;

import org.bukkit.configuration.file.FileConfiguration;

/**
 * 配置快照。每次 reload 生成一个新实例并一次性发布（volatile），
 * 避免运行中读到"改了一半"的配置。
 */
final class Config {

    private static volatile Config current = new Config();

    private Config() {
    }

    static Config current() {
        return current;
    }

    static void reload(YinwuCommandPlayer plugin) {
        plugin.reloadConfig();
        FileConfiguration c = plugin.getConfig();

        Config next = new Config();
        next.debug = c.getBoolean("debug", false);

        String prefix = c.getString("naming.prefix", "bot_");
        next.prefix = (prefix == null) ? "bot_" : prefix;
        next.maxLength = Math.max(1, c.getInt("naming.max-length", 16));

        next.perPlayer = Math.max(0, c.getInt("limits.per-player", 1));
        next.maxTotal = Math.max(0, c.getInt("limits.max-total", 0));

        // P1：假人一律生存 + 禁飞（不再跟随创建者）
        next.forceSurvival = c.getBoolean("spawn.force-survival", true);
        next.offsetY = c.getDouble("spawn.offset-y", 0.0D);
        // 体型：用原版 scale 属性等比缩放（模型 + 碰撞箱一起变）。
        // 决策：假人 = **正常玩家的一半** → 0.5（高 0.9 格、宽 0.3 格，能钻 1 格空间）；1.0 = 原版
        next.botScale = Math.max(0.05D, c.getDouble("spawn.scale", 0.5D));

        // P3：动作包（use/attack/drop/dropStack/swapHands）
        next.actionsRequireAdmin = c.getBoolean("actions.require-admin", false);
        // 0.8.0：GCA 的 fakePlayerAutoReplenishment —— 手上一叠用完自动从背包补同一种物品
        next.autoReplenish = c.getBoolean("actions.auto-replenish", true);

        // 0.8.0：GCA 的 openFakePlayerInventory —— /bot inv + 右键假人打开它的背包
        next.inventoryEnabled = c.getBoolean("inventory.enabled", true);
        // 0.8.1：右键直接开（不用潜行）—— 用户要的是 GCA 客户端那种手感
        //   right-click（默认）| sneak-right-click | both
        String openWith = c.getString("inventory.open-with", null);
        if (openWith == null || openWith.isBlank()) {
            // 兼容 0.8.0 的写法 inventory.sneak-open
            openWith = c.getBoolean("inventory.sneak-open", true) ? "both" : "right-click";
        }
        next.inventoryOpenWith = openWith.trim().toLowerCase(java.util.Locale.ROOT);
        next.inventoryOpensOnPlain = !next.inventoryOpenWith.equals("sneak-right-click");
        next.inventoryOpensOnSneak = !next.inventoryOpenWith.equals("right-click");
        // GCA：潜行 + 右键 = 末影箱（open-with: right-click 时生效）
        next.inventoryEnderChest = c.getBoolean("inventory.ender-chest", true);

        // P1：区块加载（PLUGIN 票 = LOADING|SIMULATION，即"加载 + tick"）
        next.chunkLoading = c.getBoolean("chunk-loading.enabled", true);
        next.chunkRadius = Math.max(0, c.getInt("chunk-loading.radius", 3));

        // P1：位置同步间隔（Carpet 是 10 tick）
        next.syncIntervalTicks = Math.max(1, c.getInt("sync.interval-ticks", 10));

        // P2：跟随（启发式：撞墙跳 / 沿墙滑行 / 水里上浮 / 卡住脱困 / 跟丢传送）
        next.followDistance = Math.max(1.0D, c.getDouble("follow.distance", 3.0D));
        next.followAutoJump = c.getBoolean("follow.auto-jump", true);
        next.followTeleportDistance = Math.max(0.0D, c.getDouble("follow.teleport-distance", 24.0D));
        next.followStuckTicks = Math.max(20, c.getInt("follow.stuck-ticks", 40));
        next.followStuckTeleport = c.getBoolean("follow.stuck-teleport", true);

        // P1：重启召回
        next.persistEnabled = c.getBoolean("persist.enabled", true);
        next.persistDelaySeconds = Math.max(1, c.getInt("persist.delay-seconds", 5));

        // 皮肤
        next.skinEnabled = c.getBoolean("skin.enabled", true);
        String consoleName = c.getString("skin.console-name", "");
        next.skinConsoleName = (consoleName == null) ? "" : consoleName.trim();
        next.skinTimeoutMs = Math.max(500, c.getInt("skin.timeout-ms", 4000));
        next.skinEndpointName = String.valueOf(c.getString("skin.endpoint-name",
                "https://api.mojang.com/users/profiles/minecraft/%s"));
        next.skinEndpointProfile = String.valueOf(c.getString("skin.endpoint-profile",
                "https://sessionserver.mojang.com/session/minecraft/profile/%s?unsigned=false"));

        next.hideFromServerList = c.getBoolean("listing.hide-from-server-list", true);

        String msgPrefix = c.getString("messages.prefix", "§e[假人] §r");
        next.messagePrefix = (msgPrefix == null) ? "§e[假人] §r" : msgPrefix;

        Log.DEBUG = next.debug || Boolean.getBoolean("yinwu.debug");
        current = next;
        Log.info("配置已加载：前缀=" + next.prefix + " 每人上限=" + next.perPlayer
                + " 全服上限=" + (next.maxTotal == 0 ? "不限" : String.valueOf(next.maxTotal))
                + " 强制生存=" + next.forceSurvival
                + " 区块半径=" + (next.chunkLoading ? next.chunkRadius : "关")
                + " 重启召回=" + next.persistEnabled
                + " 背包界面=" + (next.inventoryEnabled ? ("开(" + next.inventoryOpenWith + ")") : "关")
                + " 自动补货=" + next.autoReplenish
                + " 皮肤=" + next.skinEnabled + " debug=" + next.debug);
    }

    boolean debug = false;
    String prefix = "bot_";
    int maxLength = 16;
    int perPlayer = 1;
    int maxTotal = 0;
    boolean forceSurvival = true;
    double offsetY = 0.0D;
    double botScale = 0.5D;
    boolean actionsRequireAdmin = false;
    boolean autoReplenish = true;
    boolean inventoryEnabled = true;
    /** 0.8.1：右键直接开 / 潜行右键开 / 两者都行。 */
    String inventoryOpenWith = "right-click";
    boolean inventoryOpensOnPlain = true;
    boolean inventoryOpensOnSneak = false;
    /** GCA 的 openFakePlayerEnderChest：潜行 + 右键打开末影箱。 */
    boolean inventoryEnderChest = true;
    boolean chunkLoading = true;
    int chunkRadius = 3;
    int syncIntervalTicks = 10;
    double followDistance = 3.0D;
    boolean followAutoJump = true;
    double followTeleportDistance = 24.0D;
    int followStuckTicks = 40;
    boolean followStuckTeleport = true;
    boolean persistEnabled = true;
    int persistDelaySeconds = 5;
    boolean skinEnabled = true;
    String skinConsoleName = "";
    long skinTimeoutMs = 4000L;
    String skinEndpointName = "https://api.mojang.com/users/profiles/minecraft/%s";
    String skinEndpointProfile = "https://sessionserver.mojang.com/session/minecraft/profile/%s?unsigned=false";
    boolean hideFromServerList = true;
    String messagePrefix = "§e[假人] §r";
}
