package io.yinwu.commandplayer;

import org.bukkit.Bukkit;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * YinwuCommandPlayer —— Carpet 假人（{@code /player}）的 Canvas/Paper 插件移植。
 *
 * <p><b>命令面（0.3.1 起就是 {@code /bot}）</b>：
 * <pre>
 *   /bot spawn [at &lt;x y z&gt;] [facing &lt;yaw pitch&gt;] [in &lt;世界&gt;]   不带参数 = 原地；at/in 仅管理员
 *   /bot tp &lt;x&gt; &lt;y&gt; &lt;z&gt; [in &lt;世界&gt;]                       仅管理员（作用于自己的假人）
 *   /bot kill [创建者名]        不带参数 = 移除自己的；带参数仅管理员
 *   /bot status [创建者名]      不带参数 = 看自己的；带参数仅管理员
 *   /bot list                   普通玩家看自己的，管理员看全部
 *   /bot reload                 仅管理员
 * </pre>
 *
 * <p><b>P1</b>：假人一律**强制生存 + 禁飞**；所在区块按配置半径**加载 + tick**；
 * 支持同世界/跨维度传送（跨维度走"移除 + 重建"）；重启后自动召回；写 bots.log 审计。
 */
public final class YinwuCommandPlayer extends JavaPlugin implements Listener, TabExecutor {

    public static final String PERM_USE = "yinwu.commandplayer.use";
    public static final String PERM_ADMIN = "yinwu.commandplayer.admin";

    private static final List<String> BOT_SUBS = List.of(
            "spawn", "tp", "kill", "status", "list", "reload", "inv", "echest",
            "move", "stop", "sneak", "unsneak", "sprint", "unsprint", "jump",
            "look", "turn", "hotbar", "mount", "dismount", "follow",
            "use", "attack", "drop", "dropStack", "swapHands");
    private static final List<String> ACTION_MODES = List.of("once", "continuous", "interval");
    private static final List<String> POSITION_ARGS = List.of("at", "facing", "in");
    private static final List<String> MOVE_DIRECTIONS = List.of("forward", "backward", "left", "right", "stop");
    private static final List<String> LOOK_TARGETS = List.of("at", "north", "south", "east", "west", "up", "down");
    private static final List<String> TURN_DIRECTIONS = List.of("left", "right", "back");
    /** 普通玩家能用的子命令（P2 的移动/视角都是管理员专属）。 */
    private static final List<String> BASIC_SUBS = List.of("spawn", "kill", "status", "list", "inv");

    private FakePlayerManager manager;
    /** 0.8.0：假人背包界面（GCA 的 openFakePlayerInventory）。 */
    private BotInventoryService inventoryService;

    @Override
    public void onEnable() {
        Log.LOGGER = getLogger();
        saveDefaultConfig();
        Config.reload(this);
        Skins.init(this);
        Audit.init(this);

        this.manager = new FakePlayerManager(this);
        this.inventoryService = new BotInventoryService(this, this.manager);
        this.manager.setInventoryService(this.inventoryService);
        getServer().getPluginManager().registerEvents(this.inventoryService, this);   // 潜行右键 + 掉线/传送销账
        getServer().getPluginManager().registerEvents(this, this);                     // 登录时缓存召唤者皮肤

        if (getCommand("bot") != null) {
            getCommand("bot").setExecutor(this);
            getCommand("bot").setTabCompleter(this);
        }

        Log.info("已启用（" + getPluginMeta().getVersion() + "）Canvas/Folia=" + isFolia()
                + " 前缀=" + Config.current().prefix
                + " 强制生存=" + Config.current().forceSurvival
                + " 区块半径=" + Config.current().chunkRadius
                + " 持久化=" + Config.current().persistEnabled
                + " " + Skins.stats());

        // P1：看门狗（防止假人被 vanilla 换成普通 ServerPlayer）+ 定期持久化
        Bukkit.getGlobalRegionScheduler().runAtFixedRate(this, task -> {
            try {
                this.manager.watchdogTick();
            } catch (Throwable t) {
                Log.stack("看门狗执行失败", t);
            }
            try {
                // 0.8.0：背包界面的销账兜底（掉线/传送门/被顶掉/假人没了都靠它归零）
                this.inventoryService.reconcile();
            } catch (Throwable t) {
                Log.stack("背包界面销账失败", t);
            }
        }, 40L, 40L);
        Bukkit.getGlobalRegionScheduler().runAtFixedRate(this, task -> {
            try {
                this.manager.persistNow();
            } catch (Throwable t) {
                Log.stack("定期持久化失败", t);
            }
        }, 600L, 600L);

        // P1：重启召回
        this.manager.recallPersisted();

        if (Boolean.getBoolean("yinwu.selftest")) {
            Log.info("开发者自检已启用（-Dyinwu.selftest=true）");
            new SelfTest(this, this.manager).schedule();
        }
    }

    @Override
    public void onDisable() {
        if (this.manager != null) {
            // 即使刚移除了最后一个假人，也要等未完成的名单变更落盘。
            this.manager.finishPersistence();
            if (this.manager.size() > 0) {
                Log.info("插件卸载：清理 " + this.manager.size() + " 个假人");
                this.manager.killAll("插件卸载", true);
            }
        }
        Bukkit.getGlobalRegionScheduler().cancelTasks(this);
    }

    /**
     * 玩家登录时把他们的皮肤记进落盘缓存。
     *
     * <p>为什么必须在这里记：离线服（且没有外网）拿不到 Mojang 的皮肤，玩家档案里的 textures
     * 只在他们**在线时**由代理转发过来 —— 重启召回假人时他们通常不在线，只能靠这份缓存。
     */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onPlayerJoin(PlayerJoinEvent event) {
        try {
            com.mojang.authlib.properties.Property property = Skins.fromPlayer(event.getPlayer());
            if (property != null) {
                Skins.remember(event.getPlayer().getName(), property);
            }
        } catch (Throwable t) {
            Log.debug("记录玩家皮肤失败：" + t);
        }
    }
    private static boolean isFolia() {
        try {
            Class.forName("io.papermc.paper.threadedregions.RegionizedServer");
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    // ================================================================ 命令

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        Config cfg = Config.current();
        if (args.length == 0) {
            usage(sender);
            return true;
        }

        switch (args[0].toLowerCase(Locale.ROOT)) {
            case "spawn" -> handleSpawn(sender, args);
            case "tp" -> handleTeleport(sender, args);
            case "kill" -> {
                if (args.length >= 2) {
                    this.manager.requestKillOf(sender, args[1]);
                } else {
                    this.manager.requestKillOwn(sender);
                }
            }
            case "status" -> this.manager.sendStatus(sender, args.length >= 2 ? args[1] : null);
            case "inv" -> this.manager.requestOpenInventory(sender, args.length >= 2 ? args[1] : null);
            case "echest" -> this.manager.requestOpenEnderChest(sender, args.length >= 2 ? args[1] : null);
            case "list" -> this.manager.sendList(sender);
            case "move" -> this.manager.move(sender, args.length >= 2 ? args[1].toLowerCase(Locale.ROOT) : "stop");
            case "stop" -> this.manager.stop(sender);
            case "sneak" -> this.manager.toggleSneak(sender, true);
            case "unsneak" -> this.manager.toggleSneak(sender, false);
            case "sprint" -> this.manager.toggleSprint(sender, true);
            case "unsprint" -> this.manager.toggleSprint(sender, false);
            case "jump" -> this.manager.jump(sender);
            case "look" -> handleLook(sender, args);
            case "turn" -> handleTurn(sender, args);
            case "hotbar" -> handleHotbar(sender, args);
            case "mount" -> this.manager.mount(sender);
            case "dismount" -> this.manager.dismount(sender);
            case "follow" -> this.manager.follow(sender, args.length >= 2 && args[1].equalsIgnoreCase("stop"));
            case "use" -> handleAction(sender, args, BotActionPack.Type.USE);
            case "attack" -> handleAction(sender, args, BotActionPack.Type.ATTACK);
            case "drop" -> handleAction(sender, args, BotActionPack.Type.DROP_ITEM);
            case "dropstack" -> handleAction(sender, args, BotActionPack.Type.DROP_STACK);
            case "swaphands" -> handleAction(sender, args, BotActionPack.Type.SWAP_HANDS);
            case "reload" -> {
                if (!sender.hasPermission(PERM_ADMIN)) {
                    this.manager.reply(sender, cfg.messagePrefix + "§c你没有权限重载配置");
                    return true;
                }
                Config.reload(this);
                this.manager.reply(sender, cfg.messagePrefix + "§a配置已重载（前缀=" + Config.current().prefix
                        + "，强制生存=" + Config.current().forceSurvival
                        + "，区块半径=" + Config.current().chunkRadius
                        + "，" + Skins.stats() + "）");
            }
            default -> {
                this.manager.reply(sender, cfg.messagePrefix + "§c未知子命令：§f" + args[0]);
                usage(sender);
            }
        }
        return true;
    }

    // ---------------------------------------------------------------- spawn

    private void handleSpawn(CommandSender sender, String[] args) {
        Config cfg = Config.current();
        boolean admin = sender.hasPermission(PERM_ADMIN);

        Double x = null;
        Double y = null;
        Double z = null;
        Float yawArg = null;
        Float pitchArg = null;
        World world = null;
        boolean sawRestrictedArg = false;

        int i = 1;
        while (i < args.length) {
            String token = args[i].toLowerCase(Locale.ROOT);
            switch (token) {
                case "at" -> {
                    if (i + 3 >= args.length) {
                        this.manager.reply(sender, cfg.messagePrefix + "§c用法：/bot spawn at <x> <y> <z>");
                        return;
                    }
                    Double px = parseDouble(args[i + 1]);
                    Double py = parseDouble(args[i + 2]);
                    Double pz = parseDouble(args[i + 3]);
                    if (px == null || py == null || pz == null) {
                        this.manager.reply(sender, cfg.messagePrefix + "§c坐标必须是数字");
                        return;
                    }
                    x = px;
                    y = py;
                    z = pz;
                    sawRestrictedArg = true;
                    i += 4;
                }
                case "facing" -> {
                    if (i + 2 >= args.length) {
                        this.manager.reply(sender, cfg.messagePrefix + "§c用法：facing <yaw> <pitch>");
                        return;
                    }
                    Float py = parseFloat(args[i + 1]);
                    Float pp = parseFloat(args[i + 2]);
                    if (py == null || pp == null) {
                        this.manager.reply(sender, cfg.messagePrefix + "§c朝向必须是数字");
                        return;
                    }
                    yawArg = py;
                    pitchArg = pp;
                    i += 3;
                }
                case "in" -> {
                    if (i + 1 >= args.length) {
                        this.manager.reply(sender, cfg.messagePrefix + "§c用法：in <世界>");
                        return;
                    }
                    world = resolveWorld(args[i + 1]);
                    if (world == null) {
                        this.manager.reply(sender, cfg.messagePrefix + "§c找不到世界：§f" + args[i + 1]);
                        return;
                    }
                    sawRestrictedArg = true;
                    i += 2;
                }
                default -> {
                    this.manager.reply(sender, cfg.messagePrefix + "§c无法识别的参数：§f" + args[i]);
                    usage(sender);
                    return;
                }
            }
        }

        if (sawRestrictedArg && !admin) {
            this.manager.reply(sender, cfg.messagePrefix
                    + "§c你没有权限使用 at / in 参数（普通玩家只能在原地生成假人）");
            return;
        }

        Player playerSender = (sender instanceof Player p) ? p : null;
        Location target = buildTarget(playerSender, world, x, y, z, yawArg, pitchArg);
        if (target == null) {
            this.manager.reply(sender, cfg.messagePrefix + "§c没有可用世界");
            return;
        }
        this.manager.requestSpawn(sender, target);
    }

    // ---------------------------------------------------------------- tp

    private void handleTeleport(CommandSender sender, String[] args) {
        Config cfg = Config.current();
        if (!sender.hasPermission(PERM_ADMIN)) {
            this.manager.reply(sender, cfg.messagePrefix + "§c你没有权限使用 /bot tp（仅管理员）");
            return;
        }
        if (args.length < 4) {
            this.manager.reply(sender, cfg.messagePrefix + "§c用法：/bot tp <x> <y> <z> [in <世界>]");
            return;
        }
        Double x = parseDouble(args[1]);
        Double y = parseDouble(args[2]);
        Double z = parseDouble(args[3]);
        if (x == null || y == null || z == null) {
            this.manager.reply(sender, cfg.messagePrefix + "§c坐标必须是数字");
            return;
        }
        World world = null;
        int i = 4;
        while (i < args.length) {
            if (args[i].equalsIgnoreCase("in") && i + 1 < args.length) {
                world = resolveWorld(args[i + 1]);
                if (world == null) {
                    this.manager.reply(sender, cfg.messagePrefix + "§c找不到世界：§f" + args[i + 1]);
                    return;
                }
                i += 2;
            } else {
                this.manager.reply(sender, cfg.messagePrefix + "§c无法识别的参数：§f" + args[i]);
                return;
            }
        }

        Player playerSender = (sender instanceof Player p) ? p : null;
        Location target = buildTarget(playerSender, world, x, y, z, null, null);
        if (target == null) {
            this.manager.reply(sender, cfg.messagePrefix + "§c没有可用世界");
            return;
        }
        this.manager.requestTeleport(sender, target);
    }

    // ---------------------------------------------------------------- look / turn / hotbar（P2）

    private void handleLook(CommandSender sender, String[] args) {
        Config cfg = Config.current();
        if (args.length < 2) {
            this.manager.reply(sender, cfg.messagePrefix
                    + "§c用法：/bot look <yaw> <pitch> | look at <x> <y> <z> | look at me | look north|south|east|west|up|down");
            return;
        }
        String first = args[1].toLowerCase(Locale.ROOT);

        if (first.equals("at")) {
            if (args.length >= 3 && args[2].equalsIgnoreCase("me")) {
                if (sender instanceof Player player) {
                    Location eye = player.getEyeLocation();
                    this.manager.lookAt(sender, eye.getX(), eye.getY(), eye.getZ());
                } else {
                    this.manager.reply(sender, cfg.messagePrefix + "§c控制台没有位置，改用手动坐标");
                }
                return;
            }
            if (args.length < 5) {
                this.manager.reply(sender, cfg.messagePrefix + "§c用法：/bot look at <x> <y> <z>");
                return;
            }
            Double x = parseDouble(args[2]);
            Double y = parseDouble(args[3]);
            Double z = parseDouble(args[4]);
            if (x == null || y == null || z == null) {
                this.manager.reply(sender, cfg.messagePrefix + "§c坐标必须是数字");
                return;
            }
            this.manager.lookAt(sender, x, y, z);
            return;
        }

        switch (first) {
            case "north" -> {
                this.manager.look(sender, 180.0F, 0.0F);
                return;
            }
            case "south" -> {
                this.manager.look(sender, 0.0F, 0.0F);
                return;
            }
            case "west" -> {
                this.manager.look(sender, 90.0F, 0.0F);
                return;
            }
            case "east" -> {
                this.manager.look(sender, -90.0F, 0.0F);
                return;
            }
            case "up" -> {
                this.manager.look(sender, 0.0F, -90.0F);
                return;
            }
            case "down" -> {
                this.manager.look(sender, 0.0F, 90.0F);
                return;
            }
            default -> {
                // 落到下面的"原始角度"分支
            }
        }

        if (args.length < 3) {
            this.manager.reply(sender, cfg.messagePrefix + "§c用法：/bot look <yaw> <pitch>");
            return;
        }
        Float yaw = parseFloat(args[1]);
        Float pitch = parseFloat(args[2]);
        if (yaw == null || pitch == null) {
            this.manager.reply(sender, cfg.messagePrefix + "§c角度必须是数字");
            return;
        }
        this.manager.look(sender, yaw, pitch);
    }

    private void handleTurn(CommandSender sender, String[] args) {
        Config cfg = Config.current();
        if (args.length < 2) {
            this.manager.reply(sender, cfg.messagePrefix + "§c用法：/bot turn left|right|back 或 /bot turn <yaw> <pitch>");
            return;
        }
        switch (args[1].toLowerCase(Locale.ROOT)) {
            case "left" -> this.manager.turn(sender, -90.0F);
            case "right" -> this.manager.turn(sender, 90.0F);
            case "back" -> this.manager.turn(sender, 180.0F);
            default -> {
                Float yaw = parseFloat(args[1]);
                Float pitch = (args.length >= 3) ? parseFloat(args[2]) : 0.0F;
                if (yaw == null || pitch == null) {
                    this.manager.reply(sender, cfg.messagePrefix + "§c角度必须是数字");
                    return;
                }
                this.manager.look(sender, yaw, pitch);
            }
        }
    }

    private void handleHotbar(CommandSender sender, String[] args) {
        Config cfg = Config.current();
        if (args.length < 2) {
            this.manager.reply(sender, cfg.messagePrefix + "§c用法：/bot hotbar <1-9>");
            return;
        }
        try {
            int slot = Integer.parseInt(args[1]);
            if (slot < 1 || slot > 9) {
                this.manager.reply(sender, cfg.messagePrefix + "§c快捷栏是 1-9");
                return;
            }
            this.manager.hotbar(sender, slot);
        } catch (NumberFormatException e) {
            this.manager.reply(sender, cfg.messagePrefix + "§c快捷栏是 1-9 的数字");
        }
    }

    // ---------------------------------------------------------------- P3 动作

    /** {@code /bot <use|attack|drop|dropStack|swapHands> [all|mainhand|offhand|<slot>] [once|continuous|interval <ticks>]}。 */
    private void handleAction(CommandSender sender, String[] args, BotActionPack.Type type) {
        Config cfg = Config.current();
        int slot = -1;                  // -1 = 当前选中槽（Carpet 语义）
        int index = 1;

        // drop / dropStack 支持槽位形式：all / mainhand / offhand / <0-40>
        if ((type == BotActionPack.Type.DROP_ITEM || type == BotActionPack.Type.DROP_STACK) && args.length > 1) {
            String token = args[1].toLowerCase(Locale.ROOT);
            if (token.equals("all")) {
                slot = -2;
                index = 2;
            } else if (token.equals("mainhand")) {
                slot = -1;
                index = 2;
            } else if (token.equals("offhand")) {
                slot = 40;
                index = 2;
            } else if (token.matches("\\d{1,2}")) {
                slot = Integer.parseInt(token);
                if (slot > 40) {
                    this.manager.reply(sender, cfg.messagePrefix + "§c槽位范围是 0-40（40 = 副手）");
                    return;
                }
                index = 2;
            }
        }

        String mode = null;
        int interval = 1;
        if (args.length > index) {
            switch (args[index].toLowerCase(Locale.ROOT)) {
                case "once" -> mode = "once";
                case "continuous" -> mode = "continuous";
                case "interval" -> {
                    if (args.length <= index + 1) {
                        this.manager.reply(sender, cfg.messagePrefix + "§c用法：/bot " + type.command + " interval <ticks>");
                        return;
                    }
                    try {
                        interval = Math.max(1, Integer.parseInt(args[index + 1]));
                    } catch (NumberFormatException e) {
                        this.manager.reply(sender, cfg.messagePrefix + "§cticks 必须是数字");
                        return;
                    }
                    mode = "interval";
                }
                default -> {
                    this.manager.reply(sender, cfg.messagePrefix
                            + "§c模式只能是 §fonce§c / §fcontinuous§c / §finterval <ticks>§c（不带 = once）");
                    return;
                }
            }
        }
        this.manager.action(sender, type, mode, interval, slot);
    }

    /** 组装目标位置：显式坐标优先；否则玩家位置；否则世界出生点。 */    private Location buildTarget(Player sender, World world, Double x, Double y, Double z, Float yaw, Float pitch) {
        if (world == null) {
            world = (sender != null) ? sender.getWorld()
                    : (Bukkit.getWorlds().isEmpty() ? null : Bukkit.getWorlds().get(0));
        }
        if (world == null) {
            return null;
        }
        if (x != null && y != null && z != null) {
            return new Location(world, x, y, z,
                    yaw != null ? yaw : 0.0F, pitch != null ? pitch : 0.0F);
        }
        if (sender != null) {
            Location loc = sender.getLocation().clone();
            if (yaw != null) {
                loc.setYaw(yaw);
            }
            if (pitch != null) {
                loc.setPitch(pitch);
            }
            return loc;
        }
        Location loc = world.getSpawnLocation().clone().add(0.5D, 0.0D, 0.5D);
        if (yaw != null) {
            loc.setYaw(yaw);
        }
        if (pitch != null) {
            loc.setPitch(pitch);
        }
        return loc;
    }

    // ================================================================ 工具

    private static World resolveWorld(String token) {
        if (token == null || token.isEmpty()) {
            return null;
        }
        String name = token.startsWith("minecraft:") ? token.substring("minecraft:".length()) : token;
        World direct = Bukkit.getWorld(name);
        if (direct != null) {
            return direct;
        }
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.equals("overworld")) {
            return Bukkit.getWorlds().isEmpty() ? null : Bukkit.getWorlds().get(0);
        }
        World.Environment wanted = null;
        if (lower.equals("nether") || lower.equals("the_nether")) {
            wanted = World.Environment.NETHER;
        } else if (lower.equals("end") || lower.equals("the_end")) {
            wanted = World.Environment.THE_END;
        }
        if (wanted != null) {
            for (World world : Bukkit.getWorlds()) {
                if (world.getEnvironment() == wanted) {
                    return world;
                }
            }
        }
        return null;
    }

    private static Double parseDouble(String raw) {
        try {
            return Double.parseDouble(raw);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Float parseFloat(String raw) {
        try {
            return Float.parseFloat(raw);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private void usage(CommandSender sender) {
        Config cfg = Config.current();
        boolean admin = sender.hasPermission(PERM_ADMIN);
        this.manager.reply(sender, cfg.messagePrefix + "§7用法：");
        this.manager.reply(sender, "  §f/bot spawn §7- 生成你的假人（名字 = " + cfg.prefix + "你的名字，生存模式）");
        if (admin) {
            this.manager.reply(sender, "  §f/bot spawn at <x> <y> <z> [facing <yaw> <pitch>] [in <世界>]");
            this.manager.reply(sender, "  §f/bot tp <x> <y> <z> [in <世界>] §7- 传送你的假人（跨维度也可以）");
            this.manager.reply(sender, "  §f/bot move forward|backward|left|right §7- 让它走（持续）");
            this.manager.reply(sender, "  §f/bot stop §7- 停掉它所有动作（移动/跟随/潜行/疾跑/跳跃）");
            this.manager.reply(sender, "  §f/bot follow [stop] §7- 让它跟着你走（撞墙会自动跳）");
            this.manager.reply(sender, "  §f/bot sneak|unsneak §f sprint|unsprint §f jump");
            this.manager.reply(sender, "  §f/bot look <yaw> <pitch> | look at <x> <y> <z> | look at me | look north…up|down");
            this.manager.reply(sender, "  §f/bot turn left|right|back | turn <yaw> <pitch>");
            this.manager.reply(sender, "  §f/bot hotbar <1-9> §f mount §f dismount");
        }
        this.manager.reply(sender, "  §f/bot kill §7- 移除你的假人");
        this.manager.reply(sender, "  §f/bot inv [创建者名] §7- 打开假人背包（9x6，含 13 个控制按钮）");
        this.manager.reply(sender, "  §f/bot echest [创建者名] §7- 打开假人末影箱");
        this.manager.reply(sender, "      §7也可 §f右键假人§7 开背包 / §f潜行右键§7 开末影箱（和 GCA 一样）");
        this.manager.reply(sender, "  §f/bot use|attack|drop|dropStack|swapHands [once|continuous|interval <ticks>]");
        this.manager.reply(sender, "      §7动作（不带模式 = once；attack 会真的挖你看向的方块）");
        this.manager.reply(sender, "      §7drop/dropStack 可加 §fall|mainhand|offhand|<0-40>§7 指定槽位");
        this.manager.reply(sender, "  §f/bot stop §7- 停掉它所有动作");
        this.manager.reply(sender, "  §f/bot status §7- 查看你的假人（含区块票/是否已加载）");
        this.manager.reply(sender, "  §f/bot list §7- 列出假人");
        if (admin) {
            this.manager.reply(sender, "  §f/bot kill|status <创建者名> §7- 管理别人的假人");
            this.manager.reply(sender, "  §f/bot reload §7- 热重载配置");
        }
    }

    // ================================================================ tab 补全

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        boolean admin = sender.hasPermission(PERM_ADMIN);

        if (args.length == 0) {
            return BOT_SUBS;
        }
        if (args.length == 1) {
            return filter(admin ? BOT_SUBS : BASIC_SUBS, args[0]);
        }
        String sub = args[0].toLowerCase(Locale.ROOT);

        if (sub.equals("move")) {
            return admin ? filter(MOVE_DIRECTIONS, args[args.length - 1]) : List.of();
        }
        if (sub.equals("look")) {
            if (!admin) {
                return List.of();
            }
            if (args.length == 2) {
                return filter(LOOK_TARGETS, args[1]);
            }
            if (!args[1].equalsIgnoreCase("at")) {
                return List.of();
            }
            // 坐标补全：at 之后依次是 x / y / z，值取自"准星看着的方块命中点"（带小数）。
            // 当前这一段已经有输入就不补（否则会把玩家输入的同一个数再补一遍）。
            if (args.length >= 3 && args.length <= 5 && sender instanceof Player player
                    && args[args.length - 1].isEmpty()) {
                double[] target = crosshairTarget(player);
                int index = args.length - 3;          // 3 → x, 4 → y, 5 → z
                if (index >= 0 && index <= 2) {
                    return List.of(String.format(Locale.ROOT, "%.2f", target[index]));
                }
            }
            return List.of();
        }
        if (sub.equals("turn")) {
            return admin ? filter(TURN_DIRECTIONS, args[args.length - 1]) : List.of();
        }
        if (sub.equals("hotbar")) {
            return admin ? filter(List.of("1", "2", "3", "4", "5", "6", "7", "8", "9"), args[args.length - 1]) : List.of();
        }
        if (sub.equals("follow")) {
            return admin ? filter(List.of("stop"), args[args.length - 1]) : List.of();
        }
        if (sub.equals("use") || sub.equals("attack") || sub.equals("drop")
                || sub.equals("dropstack") || sub.equals("swaphands")) {
            List<String> options = new ArrayList<>(ACTION_MODES);
            if (sub.equals("drop") || sub.equals("dropstack")) {
                options.add("all");
                options.add("mainhand");
                options.add("offhand");
            }
            return filter(options, args[args.length - 1]);
        }

        if (sub.equals("spawn")) {
            if (!admin) {
                return List.of();
            }
            return filter(positionOptions(args), args[args.length - 1]);
        }
        if (sub.equals("tp")) {
            if (!admin) {
                return List.of();
            }
            List<String> options = new ArrayList<>();
            options.add("in");
            if (args[args.length - 2].equalsIgnoreCase("in")) {
                for (World world : Bukkit.getWorlds()) {
                    options.add(world.getName());
                }
            }
            return filter(options, args[args.length - 1]);
        }
        if ((sub.equals("kill") || sub.equals("status") || sub.equals("inv") || sub.equals("echest"))
                && args.length == 2 && admin) {
            Set<String> names = new LinkedHashSet<>(this.manager.ownerNames());
            for (Player player : Bukkit.getOnlinePlayers()) {
                names.add(player.getName());
            }
            return filter(new ArrayList<>(names), args[1]);
        }
        return List.of();
    }

    private static List<String> positionOptions(String[] args) {
        List<String> options = new ArrayList<>(POSITION_ARGS);
        if (args.length >= 2 && args[args.length - 2].equalsIgnoreCase("in")) {
            for (World world : Bukkit.getWorlds()) {
                options.add(world.getName());
            }
        }
        return options;
    }

    /**
     * 准星看着的方块的命中点（带小数）。用 {@code LivingEntity#rayTraceBlocks} 拿到精确交点；
     * 没看着方块（对着天空/超出距离）时退回玩家眼睛的位置，保证 TAB 永远有东西可补。
     */
    private static double[] crosshairTarget(Player player) {
        try {
            org.bukkit.util.RayTraceResult hit = player.rayTraceBlocks(6.0D);
            if (hit != null && hit.getHitPosition() != null) {
                org.bukkit.util.Vector pos = hit.getHitPosition();
                return new double[]{pos.getX(), pos.getY(), pos.getZ()};
            }
        } catch (Throwable ignored) {
            // 某些实现不支持就退回眼睛坐标
        }
        Location eye = player.getEyeLocation();
        return new double[]{eye.getX(), eye.getY(), eye.getZ()};
    }
    private static List<String> filter(List<String> options, String prefix) {
        String p = prefix.toLowerCase(Locale.ROOT);
        List<String> out = new ArrayList<>();
        for (String option : options) {
            if (option.toLowerCase(Locale.ROOT).startsWith(p)) {
                out.add(option);
            }
        }
        return out;
    }
}
