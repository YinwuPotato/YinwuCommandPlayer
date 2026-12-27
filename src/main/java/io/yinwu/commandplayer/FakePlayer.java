package io.yinwu.commandplayer;

import com.mojang.authlib.GameProfile;
import net.minecraft.network.DisconnectionDetails;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ClientboundEntityPositionSyncPacket;
import net.minecraft.network.protocol.game.ClientboundRotateHeadPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerLoadedPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.food.FoodData;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.portal.TeleportTransition;
import net.minecraft.world.phys.Vec3;

/**
 * 假人本体 —— Carpet {@code EntityPlayerMPFake} 的插件侧等价物。
 *
 * <p>逐条替代 Carpet 的 mixin：
 * <ul>
 *   <li>{@code EntityMixin}（服务端权威）→ 覆写 {@link #isClientAuthoritative()} 返回 false</li>
 *   <li>{@code allowListingFakePlayers} → 覆写 {@link #allowsListing()}</li>
 *   <li>击退例外的 mixin → {@code Entity.syncVelocity} 置 true（见 {@link #prepareSpawn}）</li>
 *   <li>没有 mixin 就没人调 {@code doTick()} → 在 {@link #tick()} 里自己调</li>
 * </ul>
 *
 * <p><b>P1 新增</b>：区块票（加载 + tick）、强制生存 + 禁飞、跨维度接管（{@link #teleport(TeleportTransition)}）。
 */
public final class FakePlayer extends ServerPlayer {

    /** 前 N 次 tick 异常打全栈，之后限流（只限流，不隐藏）。 */
    private static final int FULL_STACK_TICKS = 3;

    /** 快捷栏 + 主背包的格数（自动补货只在这 36 格里找，护甲/副手不动）。 */
    private static final int HOTBAR_AND_MAIN_SLOTS = 36;

    private final FakePlayerManager manager;
    private final BotControl control = new BotControl();
    private final BotActionPack actions = new BotActionPack();
    private final String fullName;
    private int ticks;
    private int tickErrors;

    /**
     * 有人正开着它的背包（{@link BotInventoryService} 维护）。
     *
     * <p>⚠️ <b>区域线程</b>：背包菜单挂在**查看者**身上、点击也发生在查看者的区域线程上，
     * 而槽位指向的是**本假人**的背包对象。所以这个标记为 true 时，假人自己的动作包与自动补货
     * 都要停下（见 {@link #tick()}），避免两个区域线程同时改同一个背包。
     */
    private volatile boolean inventoryOpen;

    /** 自动补货用：记住"刚才手上是什么"（手上一叠用完时按它去背包里找）。 */
    private ItemStack lastHeldItem = ItemStack.EMPTY;

    // 区块票（只记住"当前加在哪"，移动/传送后重算）
    private boolean chunkTicketHeld;
    private int chunkTicketX;
    private int chunkTicketZ;
    private int chunkTicketRadius;

    public FakePlayer(FakePlayerManager manager, MinecraftServer server, ServerLevel level,
                      GameProfile profile, ClientInformation clientInformation) {
        super(server, level, profile, clientInformation);
        this.manager = manager;
        this.fullName = profile.name();
    }

    // ---------------------------------------------------------------- 覆写点

    /** 替代 Carpet 的 {@code EntityMixin}：让假人成为「服务端权威实体」。 */
    @Override
    public boolean isClientAuthoritative() {
        return false;
    }

    /** 只影响「服务器列表的玩家样本」；tab 列表不受它控制（决策：tab 里可见，与 Carpet 一致）。 */
    @Override
    public boolean allowsListing() {
        return !Config.current().hideFromServerList;
    }

    @Override
    public String getIpAddress() {
        return "127.0.0.1";
    }

    // ---------------------------------------------------------------- 生成

    /**
     * 把假人摆到目标坐标 —— **必须在 {@code PlayerList.placeNewPlayer} 之前调用**。
     *
     * <p>⚠️ Canvas/Moonrise 在 {@code ServerLevel.addPlayer → EntityLookup.addNewEntity} 里会用
     * **实体当前的 chunk** 去校验"当前线程是不是那个区块的区域线程"
     * （{@code TickThread.ensureTickThread(Entity, …)}，Canvas 965 / 971 实测同一条），
     * 而 {@code Entity} 的默认坐标是 (0,0,0) → chunk [0,0]：
     * <pre>
     * Thread failed main thread check: Cannot add entity off-main thread,
     * context=[thread=Folia Region Scheduler Thread #1, region={center=[381, 83], …}],
     * world=minecraft:overworld, chunk_pos=[0, 0]
     * </pre>
     * 我们的生成任务跑在**目标区块**的区域线程上 → 实体 chunk 必须 = 目标 chunk。
     * 出生点附近（目标 chunk 与 [0,0] 属于同一个区域）会**碰巧通过**，所以在平地上一直没暴露；
     * 一搬到远离出生点的正式服就 100% 失败（2026-10-09 生产事故）。
     *
     * <p>此刻实体还没入列，直接写坐标是安全的（**不能**用 teleport，硬约束 3）。
     * 26.3 的 {@code snapTo} 不保证把头/身体朝向一起设 → 显式写全四个字段，
     * 否则其它客户端会看到"身体朝向和召唤者不一样"（实测反馈）。
     */
    public void positionBeforePlacement(double x, double y, double z, float yaw, float pitch) {
        this.snapTo(x, y, z, yaw, pitch);
        this.setYRot(yaw);
        this.setXRot(pitch);
        this.setYHeadRot(yaw);
        this.setYBodyRot(yaw);
        this.setOldPosAndRot();   // 入列前把"上一帧坐标"也对齐，免得首帧被当成瞬移
    }

    /**
     * 入列后的定位与初始化。
     *
     * <p>⚠️ 这里**不能**用 {@code teleportTo} —— Canvas 实测：区域线程里调它必抛
     * {@code UnsupportedOperationException: Must use teleportAsync while in region threading}。
     * 所以首次定位用 {@code snapTo}（只写字段，不发包）。
     * 真正决定"能不能入列"的是**入列之前**那次定位（见 {@link #positionBeforePlacement}）。
     *
     * <p>本方法放在 FakePlayer 内部，是因为 {@code Entity#unsetRemoved()} 是 protected。
     */
    public void prepareSpawn(double x, double y, double z, float yaw, float pitch) {
        this.syncVelocity = true;   // 替代「打假人有击退」那条 mixin
        this.stopRiding();
        this.positionBeforePlacement(x, y, z, yaw, pitch);   // 再对齐一次（幂等）

        this.setHealth(20.0F);
        this.unsetRemoved();

        AttributeInstance stepHeight = this.getAttribute(Attributes.STEP_HEIGHT);
        if (stepHeight != null) {
            stepHeight.setBaseValue(0.6F);
        }
        applyBotScale();

        this.applySurvival();     // 决策：假人一律生存 + 禁飞
        this.connection.resetPosition();
        this.maintainChunkTicket(true);

        this.level().getServer().getPlayerList()
                .broadcastAll(new ClientboundRotateHeadPacket(this, (byte) (this.yHeadRot * 256 / 360)), this.level().dimension());
        this.level().getServer().getPlayerList()
                .broadcastAll(ClientboundEntityPositionSyncPacket.of(this), this.level().dimension());
    }

    /**
     * 体型：用原版 {@code scale} 属性**等比缩放**（模型和碰撞箱一起变，客户端渲染也跟着变小）。
     *
     * <p>决策：假人 = **正常玩家的一半** → {@code scale = 0.5}（高 0.9 格、宽 0.3 格，能钻 1 格空间）。
     * config 里 {@code spawn.scale: 1.0} 即恢复原版大小。
     */
    private void applyBotScale() {
        AttributeInstance scale = this.getAttribute(Attributes.SCALE);
        if (scale == null) {
            return;
        }
        double wanted = Math.max(0.05D, Config.current().botScale);
        if (Math.abs(scale.getBaseValue() - wanted) < 1.0E-4D) {
            return;
        }
        scale.setBaseValue(wanted);
        this.refreshDimensions();
        Log.debug("假人 " + this.fullName + " 体型：scale=" + String.format("%.3f", wanted)
                + " → 高 " + String.format("%.2f", this.getBbHeight())
                + " 格、宽 " + String.format("%.2f", this.getBbWidth()) + " 格");
    }

    /** 决策：假人**一律生存模式、禁飞**（不再跟随创建者）。 */
    private void applySurvival() {        if (!Config.current().forceSurvival) {
            return;
        }
        if (this.gameMode.getGameModeForPlayer() != GameType.SURVIVAL) {
            this.setGameMode(GameType.SURVIVAL);
        }
        if (this.getAbilities().flying || this.getAbilities().mayfly) {
            this.getAbilities().flying = false;
            this.getAbilities().mayfly = false;
            this.onUpdateAbilities();
        }
    }

    /**
     * 用真实客户端会发的那个包（{@code ServerboundPlayerLoadedPacket}）把假人标成"已加载"，
     * 走的是原版公开入口，不反射私有字段（顺便会触发 Paper 的 {@code PlayerClientLoadedWorldEvent}）。
     * 必须在假人自己的区域线程上调用（包处理里有线程检查）。
     */
    private void markClientLoadedLikeRealClient() {
        try {
            if (this.connection.hasClientLoaded()) {
                return;
            }
            this.connection.handleAcceptPlayerLoad(new ServerboundPlayerLoadedPacket());
            Log.debug("假人 " + this.fullName + " 已标记客户端加载完成（hasClientLoaded="
                    + this.connection.hasClientLoaded() + "）");
        } catch (Throwable t) {
            Log.stack("模拟 PlayerLoaded 包失败（假人会保持免伤：打不掉血、/kill 也无效）", t);
        }
    }

    // ---------------------------------------------------------------- tick

    /**
     * 区域线程会**自动**调用本方法（实测 1:1 跟服务器 tick），我们不需要自己驱动。
     * 这里只补原版由握手处理器负责的两件事：{@code doTick()} 与位置同步。
     *
     * <p>⚠️ 不要在区域线程里调 {@code MinecraftServer.getTickCount()} 这类全局 API。
     */
    @Override
    public void tick() {
        this.ticks++;
        try {
            this.control.tick(this);   // P2：先把移动/跟随状态写进原版输入字段，再让原版逻辑跑
            if (this.inventoryOpen) {
                // ⚠️ 有人正开着它的背包：改背包的是**查看者的区域线程**，本 tick 里不要再碰背包
                //    （动作包会拿/放物品，自动补货会搬物品），否则两个区域线程同时改同一个背包会丢/复制东西。
            } else {
                this.actions.tick(this);   // P3：use/attack/drop/swapHands 的动作调度与挖方块状态机
                if (this.ticks % 4 == 0) {
                    this.autoReplenish();  // GCA 的 fakePlayerAutoReplenishment（手上一叠用完自动补）
                }
            }
            int syncEvery = Config.current().syncIntervalTicks;
            if (this.ticks % syncEvery == 0) {
                this.connection.resetPosition();
                ((ServerLevel) this.level()).getChunkSource().move(this);
            }
            if (this.ticks % 20 == 0) {
                this.applySurvival();          // "强制"：被别的插件改成创造/开了飞行就纠回来
                this.applyBotScale();          // 体型（正常玩家的一半）也保持住
                this.maintainChunkTicket(false); // 位置变了就换票
                this.manager.trackPosition(this); // 在自己的区域线程更新召回位置
            }
            super.tick();
            this.doTick();  // 原版由 ServerGamePacketListenerImpl.tick() 驱动；假连接不在 netty 表里
        } catch (Throwable t) {
            this.tickErrors++;
            if (this.tickErrors <= FULL_STACK_TICKS) {
                Log.stack("假人 " + this.fullName + " 的 tick() 抛异常（第 " + this.tickErrors + " 次，打全栈）", t);
            } else if (this.tickErrors % 100 == 0) {
                Log.warn("假人 " + this.fullName + " 的 tick() 持续抛异常：累计 " + this.tickErrors
                        + " 次，最近一次 " + t);
            }
        }
    }

    // ---------------------------------------------------------------- 背包 / 自动补货（0.8.0）

    /** 背包被人打开时让位（动作包 / 自动补货停手）。 */
    public boolean inventoryOpen() {
        return this.inventoryOpen;
    }

    /** 只由 {@link BotInventoryService} 维护（掉线 / 传送门 / 假人被移除都会销账）。 */
    public void setInventoryOpen(boolean value) {
        this.inventoryOpen = value;
    }

    /**
     * GCA 的 {@code fakePlayerAutoReplenishment}：**手上一叠用完了（空了）就从背包里把同一种物品
     * 搬一叠到手上** —— 这样 {@code /bot use continuous}（放方块）或 {@code /bot attack continuous}
     * （挖方块）不会因为手空了就停住。
     *
     * <p>只在**假人自己的区域线程**上跑（{@link #tick()} 每 4 tick 调一次），并且：
     * <ul>
     *   <li>背包正被人打开时不跑（{@link #inventoryOpen}，避免跨区域线程同时改背包）；</li>
     *   <li>只在**有动作在跑**的时候补（`/bot use|attack|drop…`），这样用户手动 `/bot drop all`
     *       把手清空不会被"立刻补回来"。</li>
     * </ul>
     */
    private void autoReplenish() {
        if (!Config.current().autoReplenish || !this.actions.isActive()) {
            return;
        }
        Inventory inventory = this.getInventory();
        ItemStack selected = inventory.getSelectedItem();
        if (!selected.isEmpty()) {
            this.lastHeldItem = selected.copyWithCount(1);   // 记住"刚才手上是什么"
            return;
        }
        ItemStack wanted = this.lastHeldItem;
        if (wanted.isEmpty()) {
            return;
        }
        int selectedSlot = inventory.getSelectedSlot();
        for (int i = 0; i < HOTBAR_AND_MAIN_SLOTS; i++) {     // 0-8 快捷栏 + 9-35 主背包
            if (i == selectedSlot) {
                continue;
            }
            ItemStack candidate = inventory.getItem(i);
            if (candidate.isEmpty() || !ItemStack.isSameItemSameComponents(candidate, wanted)) {
                continue;
            }
            ItemStack moved = candidate.copy();
            this.lastHeldItem = moved.copyWithCount(1);
            inventory.setItem(i, ItemStack.EMPTY);
            inventory.setItem(selectedSlot, moved);
            Log.debug("假人 " + this.fullName + " 自动补货：" + moved.getItem() + "×" + moved.getCount()
                    + " 槽 " + i + " → 手上槽 " + selectedSlot);
            return;
        }
    }

    // ---------------------------------------------------------------- 区块票（P1）

    /**
     * 维持"假人所在区块加载 + tick"的票。
     *
     * <p>用 {@code TicketType.PLUGIN}（flags = LOADING|SIMULATION = 6）：
     * 既加载也 tick，所以刷怪/作物/熔炉/红石都正常。半径来自 {@code chunk-loading.radius}。
     * 位置变化（走路、传送、跨维度）时重算：撤销旧票、加新票。
     *
     * <p>必须在假人所属区域线程上调用。
     */
    private void maintainChunkTicket(boolean force) {
        Config cfg = Config.current();
        int cx = this.getBlockX() >> 4;
        int cz = this.getBlockZ() >> 4;
        boolean shouldHold = cfg.chunkLoading && cfg.chunkRadius >= 0;

        if (!force && shouldHold == this.chunkTicketHeld
                && cx == this.chunkTicketX && cz == this.chunkTicketZ
                && cfg.chunkRadius == this.chunkTicketRadius) {
            return;
        }
        releaseChunkTicket();
        if (!shouldHold) {
            return;
        }
        try {
            ServerChunkCache cache = ((ServerLevel) this.level()).getChunkSource();
            cache.addTicketWithRadius(TicketType.PLUGIN, new ChunkPos(cx, cz), cfg.chunkRadius);
            this.chunkTicketHeld = true;
            this.chunkTicketX = cx;
            this.chunkTicketZ = cz;
            this.chunkTicketRadius = cfg.chunkRadius;
            Log.debug("假人 " + this.fullName + " 已加区块票：chunk(" + cx + "," + cz + ") 半径=" + cfg.chunkRadius);
        } catch (Throwable t) {
            Log.stack("给假人加区块票失败（区块可能不会保持加载）：" + this.fullName, t);
        }
    }

    /** 移除时**必须**撤票，否则区块会被永久加载。 */
    private void releaseChunkTicket() {
        if (!this.chunkTicketHeld) {
            return;
        }
        try {
            ServerChunkCache cache = ((ServerLevel) this.level()).getChunkSource();
            cache.removeTicketWithRadius(TicketType.PLUGIN, new ChunkPos(this.chunkTicketX, this.chunkTicketZ),
                    this.chunkTicketRadius);
            Log.debug("假人 " + this.fullName + " 已撤区块票：chunk(" + this.chunkTicketX + "," + this.chunkTicketZ + ")");
        } catch (Throwable t) {
            Log.stack("撤区块票失败（可能有区块残留加载）：" + this.fullName, t);
        } finally {
            this.chunkTicketHeld = false;
        }
    }

    /** 给 /bot status 用。 */
    public boolean chunkTicketHeld() {
        return this.chunkTicketHeld;
    }

    public int chunkTicketRadius() {
        return this.chunkTicketRadius;
    }

    public int chunkTicketX() {
        return this.chunkTicketX;
    }

    public int chunkTicketZ() {
        return this.chunkTicketZ;
    }

    /** 所在区块是否已经加载（/bot status 会显示）。 */
    public boolean ownChunkLoaded() {
        try {
            return ((ServerLevel) this.level()).getChunkSource().isChunkLoaded(this.getBlockX() >> 4, this.getBlockZ() >> 4);
        } catch (Throwable t) {
            return false;
        }
    }

    // ---------------------------------------------------------------- 传送（P1）

    /**
     * 接管传送：**同维度**直接写坐标（绝不让 vanilla 走到那句会抛异常的 teleport）；
     * **跨维度**交给 {@link FakePlayerManager#scheduleDimensionMove} 自己做"移除 + 目标维度重建"
     * —— 原版传送门逻辑已经把落点算好了（{@link TeleportTransition}），我们照单执行即可。
     */
    @Override
    public ServerPlayer teleport(TeleportTransition transition) {
        try {
            if (transition.newLevel() != this.level()) {
                Log.debug("假人 " + this.fullName + " 跨维度传送请求 → " + transition.newLevel().dimension().identifier()
                        + " @" + transition.position());
                this.manager.scheduleDimensionMove(this, transition);
                return this;
            }
            Vec3 pos = transition.position();
            this.snapTo(pos.x, pos.y, pos.z, transition.yRot(), transition.xRot());
            this.connection.resetPosition();
            ((ServerLevel) this.level()).getChunkSource().move(this);
            this.maintainChunkTicket(true);
            return this;
        } catch (Throwable t) {
            Log.stack("假人 " + this.fullName + " 的 teleport(TeleportTransition) 处理失败", t);
            return this;
        }
    }

    // ---------------------------------------------------------------- 死亡 / 移除

    /** 决策：假人死亡后**自动移除**（Carpet 行为），不做原地重生。 */
    @Override
    public void die(DamageSource cause) {
        this.shakeOffPassengers();
        super.die(cause);
        this.setHealth(20.0F);
        try {
            this.foodData = new FoodData();
        } catch (Throwable ignored) {
            // 只是让"尸体"状态干净，失败无所谓
        }
        Log.info("假人 " + this.fullName + " 死亡，准备自动移除（原因：" + cause + "）");
        this.manager.onFakeDeath(this);
    }

    private void shakeOffPassengers() {
        if (this.getVehicle() instanceof Player) {
            this.stopRiding();
        }
        for (Entity passenger : this.getIndirectPassengers()) {
            if (passenger instanceof Player) {
                passenger.stopRiding();
            }
        }
    }

    /**
     * 真正执行移除：先撤区块票，再假断线（与 Carpet 一致，而不是直接 {@code playerList.remove}）。
     *
     * <p>⚠️ **必须在假人自己的区域线程上调用** —— 否则 Canvas 抛
     * {@code ThreadViolationException: Cannot remove entity off-main}。
     */
    public void removeNow(String reason) {
        this.control.stopAll();     // 停掉移动/跟随
        this.actions.stop(this);    // P3：中止正在挖的方块 / 松开正在用的物品（必须收尾）
        this.releaseChunkTicket();
        try {
            this.connection.onDisconnect(new DisconnectionDetails(Component.literal(reason)));
            Log.debug("假人 " + this.fullName + " 已通过假断线移除：" + reason);
        } catch (Throwable t) {
            Log.stack("假人 " + this.fullName + " 假断线失败，回退 playerList.remove", t);
            this.level().getServer().getPlayerList().remove(this);
        } finally {
            // 关掉假 channel：否则 Folia 关服会一直等它的 closeFuture（20 秒超时警告）
            try {
                if (this.connection != null && this.connection.connection instanceof FakeConnection fakeConnection) {
                    // 先补回 packetListener（否则 Folia cleanup 时 getPlayer() 为 null → NPE 崩服），再关 channel
                    fakeConnection.restoreListener(this.connection);
                    fakeConnection.closeChannel();
                }
            } catch (Throwable t) {
                Log.debug("关闭假连接失败（忽略）：" + t);
            }
        }
    }

    // ---------------------------------------------------------------- 查询

    public String fullName() {
        return this.fullName;
    }

    /** P2：走路/潜行/疾跑/跳/跟随/视角的状态机（每 tick 由本类的 tick() 驱动）。 */
    public BotControl control() {
        return this.control;
    }

    /** P3：动作状态机（use/attack/drop/dropStack/swapHands + 手写挖方块）。 */
    public BotActionPack actions() {
        return this.actions;
    }

    /** 给 {@link BotControl} 用（跟随跟丢/卡死时走管理器那套传送逻辑）。 */
    FakePlayerManager manager() {
        return this.manager;
    }

    public String shortName() {
        return Names.toShortName(Config.current().prefix, this.fullName);
    }

    public int tickCount() {
        return this.ticks;
    }

    public GameType gameType() {
        return this.gameMode.getGameModeForPlayer();
    }

    /** 供持久化/审计用。 */
    public org.bukkit.Location bukkitLocation() {
        return new org.bukkit.Location(this.level().getWorld(), this.getX(), this.getY(), this.getZ(),
                this.getYRot(), this.getXRot());
    }

    public String describe() {
        return this.fullName
                + " uuid=" + this.getUUID()
                + " 位置=" + this.level().dimension().identifier() + " "
                + String.format("%.1f/%.1f/%.1f", this.getX(), this.getY(), this.getZ())
                + " 模式=" + this.gameMode.getGameModeForPlayer().getName()
                + " tick=" + this.ticks
                + " 区块票=" + (this.chunkTicketHeld ? "有(半径" + this.chunkTicketRadius + ")" : "无")
                + " 区块已加载=" + this.ownChunkLoaded()
                + " alive=" + this.isAlive()
                + " removed=" + this.isRemoved();
    }
}
