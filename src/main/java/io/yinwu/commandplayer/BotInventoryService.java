package io.yinwu.commandplayer;

import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.SimpleMenuProvider;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.inventory.EquipmentSlot;

import java.util.ArrayList;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 「打开假人背包」的服务端入口（GCA {@code openFakePlayerInventory} / {@code openFakePlayerEnderChest}
 * 里背包那一半）：{@code /bot inv} 与**潜行右键假人**都走这里。
 *
 * <p><b>为什么单独一个类</b>：这件事跨了两个区域线程 —— 菜单挂在**查看者**身上（必须在查看者的区域线程上开、
 * 由查看者的 tick 同步），但槽位指向的是**假人**的背包对象。所以：
 * <ul>
 *   <li>开菜单：调度到查看者自己的区域线程（{@code viewer.getScheduler().execute(...)}）；</li>
 *   <li>假人那一侧：打开期间把它的动作包 / 自动补货停掉（{@link FakePlayer#setInventoryOpen(boolean)}）；</li>
 *   <li>销账兜底：掉线（{@link PlayerQuitEvent}）、传送门 / 跨维度（{@link PlayerChangedWorldEvent}）、
 *       被别的容器顶掉、假人被 kill / 死亡 / 跨维度重建 —— 任何一条路都保证"计数归零"，
 *       否则假人会永远停着不动。</li>
 * </ul>
 *
 * <p>兜底有两层：{@link FakePlayerInventoryMenu#removed} 的即时回调 + 看门狗每 40 tick 的
 * {@link #reconcile()}（直接比对"查看者当前的 containerMenu 还是不是我们那个菜单"）。
 */
final class BotInventoryService implements Listener {

    private final YinwuCommandPlayer plugin;
    private final FakePlayerManager manager;

    /** 查看者 UUID → 正在看的那份假人背包（key 是假人的全名）。 */
    private final Map<UUID, Open> open = new ConcurrentHashMap<>();

    private record Open(String botName, FakePlayerInventoryMenu menu) {
    }

    BotInventoryService(YinwuCommandPlayer plugin, FakePlayerManager manager) {
        this.plugin = plugin;
        this.manager = manager;
    }

    // ================================================================ 打开

    /**
     * 把假人的背包推给查看者（任意线程可调）。
     *
     * <p>⚠️ 延迟：右键/命令**本来就是在查看者自己的区域线程上**触发的，那就直接开
     * （省掉"排到下一 tick"的那 1 tick 延迟）；只有确实在别的线程上（比如别的插件异步调）才排队。
     * Canvas 的 {@code ServerPlayer#openMenu} 里有 {@code TickGuard}（"Cannot open menu async"），
     * 所以这里必须先判 {@link Bukkit#isOwnedByCurrentRegion(org.bukkit.entity.Entity)} 再就地开。
     */
    void open(Player viewer, FakePlayer bot) {
        UUID viewerId = viewer.getUniqueId();
        String botName = bot.fullName();
        if (openImmediately(viewer, bot)) {
            return;
        }
        try {
            boolean accepted = viewer.getScheduler().execute(plugin, () -> openOnViewerThread(viewer, bot), null, 1L);
            if (!accepted) {
                Log.warn("打开 " + botName + " 的背包失败：查看者 " + viewer.getName() + " 的任务未被接受");
            }
        } catch (Throwable t) {
            Log.stack("打开 " + botName + " 的背包失败", t);
        }
        // 先登记一条占位记录并立刻"暂停假人"：真正的打开动作要等下一 tick，这期间不能让假人自己去改背包。
        open.putIfAbsent(viewerId, new Open(botName, null));
        refreshFlags();
    }

    /** 就地开（本来就在查看者的区域线程上时走这条，零排队）。 */
    private boolean openImmediately(Player viewer, FakePlayer bot) {
        try {
            if (!Bukkit.isOwnedByCurrentRegion(viewer)) {
                return false;
            }
        } catch (Throwable t) {
            return false;
        }
        openOnViewerThread(viewer, bot);
        return true;
    }

    /** ⚠️ 只在查看者自己的区域线程上调用。 */
    private void openOnViewerThread(Player viewer, FakePlayer bot) {
        long started = System.nanoTime();
        try {
            ServerPlayer handle = ((CraftPlayer) viewer).getHandle();
            handle.openMenu(new SimpleMenuProvider(
                    (containerId, viewerInventory, player) ->
                            new FakePlayerInventoryMenu(containerId, viewerInventory, bot, this),
                    Component.literal(bot.fullName() + " 的背包")));

            if (handle.containerMenu instanceof FakePlayerInventoryMenu menu) {
                open.put(viewer.getUniqueId(), new Open(bot.fullName(), menu));
                refreshFlags();
                Log.debug("已为 " + viewer.getName() + " 打开 " + bot.fullName() + " 的背包（开界面耗时 "
                        + (System.nanoTime() - started) / 1_000_000.0 + " ms）");
            } else {
                open.remove(viewer.getUniqueId());
                refreshFlags();
                Log.warn("打开 " + bot.fullName() + " 的背包后 containerMenu 不是我们的菜单："
                        + (handle.containerMenu == null ? "null" : handle.containerMenu.getClass().getSimpleName()));
            }
        } catch (Throwable t) {
            open.remove(viewer.getUniqueId());
            refreshFlags();
            Log.stack("打开假人背包时异常（" + bot.fullName() + "）", t);
        }
    }

    // ================================================================ 销账

    /** 菜单关闭（正常关 / 掉线 / 传送门 / 被顶掉）—— 由 {@link FakePlayerInventoryMenu#removed} 调。 */
    void onMenuClosed(UUID viewerId, FakePlayerInventoryMenu menu) {
        Open current = open.get(viewerId);
        if (current == null) {
            return;
        }
        if (current.menu() == null || current.menu() == menu) {
            open.remove(viewerId);
        }
        refreshFlags();
    }

    /** 看门狗（每 40 tick）与传送/换维度事件都会调：把"已经不在看"的记录清掉。 */
    void reconcile() {
        for (Map.Entry<UUID, Open> entry : new ArrayList<>(open.entrySet())) {
            Open record = entry.getValue();
            Player viewer = Bukkit.getPlayer(entry.getKey());
            if (viewer == null || !viewer.isOnline()) {
                open.remove(entry.getKey());
                continue;
            }
            ServerPlayer handle;
            try {
                handle = ((CraftPlayer) viewer).getHandle();
            } catch (Throwable t) {
                continue;
            }
            FakePlayer bot = manager.resolveByFullName(record.botName());
            if (record.menu() == null || handle.containerMenu != record.menu()
                    || bot == null || bot.isRemoved()) {
                open.remove(entry.getKey());
            }
        }
        refreshFlags();
    }

    /** GUI 上的控制按钮被按下（停止/快捷栏/攻击/使用）—— 转发到假人自己的区域线程去执行。 */
    void onMenuButton(FakePlayer bot, FakePlayerInventoryMenu.Btn btn) {
        manager.onInventoryButton(bot, btn);
    }

    // ================================================================ 末影箱（GCA：潜行 + 右键）

    /** 把假人的末影箱推给查看者（GCA 的 {@code openFakePlayerEnderChest}）；同样优先就地开。 */
    void openEnderChest(Player viewer, FakePlayer bot) {
        try {
            if (Bukkit.isOwnedByCurrentRegion(viewer)) {
                openEnderChestOnViewerThread(viewer, bot);
                return;
            }
        } catch (Throwable ignored) {
            // 判断不了就老老实实排队
        }
        try {
            boolean accepted = viewer.getScheduler().execute(plugin,
                    () -> openEnderChestOnViewerThread(viewer, bot), null, 1L);
            if (!accepted) {
                Log.warn("打开 " + bot.fullName() + " 的末影箱失败：查看者 " + viewer.getName() + " 的任务未被接受");
            }
        } catch (Throwable t) {
            Log.stack("打开 " + bot.fullName() + " 的末影箱失败", t);
        }
    }

    /** ⚠️ 只在查看者自己的区域线程上调用。 */
    private void openEnderChestOnViewerThread(Player viewer, FakePlayer bot) {
        try {
            ServerPlayer handle = ((CraftPlayer) viewer).getHandle();
            handle.openMenu(new SimpleMenuProvider(
                    (containerId, viewerInventory, player) ->
                            new FakePlayerEnderChestMenu(containerId, viewerInventory, bot),
                    FakePlayerEnderChestMenu.title(bot.fullName())));
            Log.debug("已为 " + viewer.getName() + " 打开 " + bot.fullName() + " 的末影箱");
        } catch (Throwable t) {
            Log.stack("打开假人末影箱时异常（" + bot.fullName() + "）", t);
        }
    }

    /** 假人被移除 / 死亡 / 跨维度重建：把正在看它背包的人请出去（在各自区域线程上关）。 */
    void closeAllFor(FakePlayer bot) {
        closeAllForName(bot.fullName());
        bot.setInventoryOpen(false);
    }

    /** 同上，但只有名字（看门狗把假人实例换成普通 ServerPlayer 时用）。 */
    void closeAllForName(String botName) {
        for (Map.Entry<UUID, Open> entry : new ArrayList<>(open.entrySet())) {
            if (!botName.equals(entry.getValue().botName())) {
                continue;
            }
            open.remove(entry.getKey());
            Player viewer = Bukkit.getPlayer(entry.getKey());
            if (viewer == null || !viewer.isOnline()) {
                continue;
            }
            try {
                viewer.getScheduler().execute(plugin, () -> {
                    try {
                        ((CraftPlayer) viewer).getHandle().closeContainer();
                    } catch (Throwable ignored) {
                        // 玩家可能刚好掉了，无所谓
                    }
                }, null, 1L);
            } catch (Throwable t) {
                Log.debug("关闭 " + viewer.getName() + " 的假人背包界面失败：" + t);
            }
        }
        refreshFlags();
    }

    /** 重算每个假人的"背包正被人打开"标记（只认还活着的记录）。 */
    private void refreshFlags() {
        for (FakePlayer bot : manager.snapshot()) {
            String name = bot.fullName();
            boolean any = false;
            for (Open record : open.values()) {
                if (name.equals(record.botName())) {
                    any = true;
                    break;
                }
            }
            bot.setInventoryOpen(any);
        }
    }

    /** 诊断用（/bot status 会显示）。 */
    int openCount(FakePlayer bot) {
        int n = 0;
        for (Open record : open.values()) {
            if (bot.fullName().equals(record.botName())) {
                n++;
            }
        }
        return n;
    }

    // ================================================================ 事件

    /** 意外掉线：立刻销账（不依赖原版一定会回调 removed）。 */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        if (open.remove(event.getPlayer().getUniqueId()) != null) {
            refreshFlags();
        }
    }

    /** 走进传送门 / 跨维度 / 传送：原版会关容器，这里兜底比对一次。 */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onChangedWorld(PlayerChangedWorldEvent event) {
        reconcile();
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent event) {
        reconcile();
    }

    /**
     * 右键假人 = 打开它的背包；**潜行 + 右键 = 打开它的末影箱**（GCA 的手感，客户端不用装 mod）。
     * 具体哪只手势开哪个由 config {@code inventory.open-with} / {@code inventory.ender-chest} 决定。
     */
    @EventHandler(ignoreCancelled = true)
    public void onInteractEntity(PlayerInteractEntityEvent event) {
        Config cfg = Config.current();
        if (!cfg.inventoryEnabled) {
            return;
        }
        if (event.getHand() != EquipmentSlot.HAND) {
            return;
        }
        Player viewer = event.getPlayer();
        boolean sneaking = viewer.isSneaking();
        if (!(event.getRightClicked() instanceof Player clicked)) {
            return;
        }
        FakePlayer bot;
        try {
            bot = (((CraftPlayer) clicked).getHandle() instanceof FakePlayer fake) ? fake : null;
        } catch (Throwable t) {
            return;
        }
        if (bot == null || bot.isRemoved()) {
            return;
        }

        if (sneaking) {
            if (cfg.inventoryEnderChest && cfg.inventoryOpensOnPlain) {
                // GCA：潜行右键 = 末影箱
                event.setCancelled(true);
                openEnderChest(viewer, bot);
                return;
            }
            if (!cfg.inventoryOpensOnSneak) {
                return;
            }
        } else if (!cfg.inventoryOpensOnPlain) {
            return;
        }

        event.setCancelled(true);       // 别让右键触发别的交互（开门/骑乘/喂食…）
        open(viewer, bot);
        // 不打任何聊天提示（用户要求：开界面就是开界面，别刷屏）
    }
}
