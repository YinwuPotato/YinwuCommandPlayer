package io.yinwu.commandplayer;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.projectile.ProjectileUtil;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

/**
 * 假人的"动作"（P3）：use / attack / drop / dropStack / swapHands。
 *
 * <p>逐条对应 Carpet 的 {@code EntityPlayerActionPack}，语义对齐：
 * <ul>
 *   <li>三种模式：{@code once}（默认，limit=1/interval=1）、{@code continuous}（limit=-1/interval=1）、
 *       {@code interval <ticks>}（limit=-1/interval=n）</li>
 *   <li>USE 有 **3 tick 冷却**，并且主手失败会再试副手，最后才走"对着空气用"（吃东西/拉弓）</li>
 *   <li>ATTACK 打生物 = {@code player.attack()}；**对方块 = 手写的挖方块状态机**：
 *       首次 START_DESTROY_BLOCK、逐 tick 累积 {@code getDestroyProgress}、满 1 时 STOP_DESTROY_BLOCK，
 *       中途换目标或停下要 ABORT（否则服务器会一直以为它在挖）</li>
 *   <li>DROP → {@code ServerPlayer#drop(false)}；DROP_STACK → {@code drop(true)}；SWAP_HANDS 交换主副手</li>
 * </ul>
 *
 * <p>⚠️ 全部只在**假人自己的区域线程**上执行（{@link FakePlayer#tick()} 里调用）。
 */
final class BotActionPack {

    enum Type {
        USE("use"),
        ATTACK("attack"),
        DROP_ITEM("drop"),
        DROP_STACK("dropStack"),
        SWAP_HANDS("swapHands");

        final String command;

        Type(String command) {
            this.command = command;
        }
    }

    /** 一个动作实例（对应 Carpet 的 {@code EntityPlayerActionPack.Action}）。 */
    private static final class Action {
        final Type type;
        final int limit;        // 1 = once；-1 = 不限次
        final int interval;     // 每几 tick 执行一次
        final boolean continuous;
        /** drop/dropStack 专用的槽位：-2 = all、-1 = 当前选中（默认）、40 = 副手、其它 = 槽位号。 */
        final int slot;
        int count;
        int next;

        Action(Type type, int limit, int interval, boolean continuous, int slot) {
            this.type = type;
            this.limit = limit;
            this.interval = interval;
            this.continuous = continuous;
            this.slot = slot;
            this.next = interval;
        }

        static Action once(Type type, int slot) {
            return new Action(type, 1, 1, false, slot);
        }

        static Action continuous(Type type, int slot) {
            return new Action(type, -1, 1, true, slot);
        }

        static Action interval(Type type, int ticks, int slot) {
            return new Action(type, -1, ticks, false, slot);
        }
    }

    private volatile Action current;
    private int itemUseCooldown;
    private int blockHitDelay;
    private BlockPos currentBlock;
    private float blockDamage;

    // ---------------------------------------------------------------- 命令入口

    /** {@code /bot <动作> [once|continuous|interval <ticks>]}：不带模式 = once（与 Carpet 一致）。 */
    void start(Type type, String mode, int intervalTicks) {
        start(type, mode, intervalTicks, -1);
    }

    /** 同上，但可指定 drop/dropStack 的槽位（-2=all、-1=当前选中、40=副手、其它=槽位号）。 */
    void start(Type type, String mode, int intervalTicks, int slot) {
        Action next = switch (mode == null ? "once" : mode) {
            case "continuous" -> Action.continuous(type, slot);
            case "interval" -> Action.interval(type, Math.max(1, intervalTicks), slot);
            default -> Action.once(type, slot);
        };
        this.current = next;
        this.itemUseCooldown = 0;
    }

    boolean isActive() {
        return this.current != null;
    }

    /**
     * 当前正在跑的动作类型（没有 = null）。
     * 给「假人背包 GUI 里的控制按钮」判断开关状态用（查看者的区域线程会读它）。
     */
    Type activeType() {
        return this.current == null ? null : this.current.type;
    }

    /** 当前动作的模式描述（{@code once} / {@code continuous} / {@code interval N}；没有 = null）。 */
    String activeMode() {
        Action a = this.current;
        if (a == null) {
            return null;
        }
        return a.limit == 1 ? "once" : (a.continuous ? "continuous" : "interval " + a.interval);
    }

    /** 停掉当前动作：**必须先收尾**（中止挖方块 / 松开正在用的物品），否则服务器状态会留着。 */
    void stop(FakePlayer player) {
        if (this.current != null) {
            inactiveTick(player, this.current.type);
            this.current = null;
        }
        abortBlockBreak(player);
        this.itemUseCooldown = 0;
    }

    String describe() {
        if (this.current == null) {
            return "动作=无";
        }
        Action a = this.current;
        String mode = a.limit == 1 ? "once" : (a.continuous ? "continuous" : "interval " + a.interval);
        String slot = switch (a.slot) {
            case -2 -> " all";
            case -1 -> "";
            case 40 -> " offhand";
            default -> " slot " + a.slot;
        };
        return "动作=" + a.type.command + slot + "(" + mode + " 已执行 " + a.count + " 次)";
    }

    // ---------------------------------------------------------------- 每 tick

    void tick(FakePlayer player) {
        try {
            if (this.itemUseCooldown > 0) {
                this.itemUseCooldown--;
            }
            if (this.blockHitDelay > 0) {
                this.blockHitDelay--;
            }
            Action action = this.current;
            if (action == null) {
                return;
            }
            if (player.isSpectator()) {
                return;
            }
            action.next--;
            if (action.next > 0) {
                inactiveTick(player, action.type);
                return;
            }
            if (action.interval == 1 && !action.continuous) {
                // 间隔 1 的"一次性动作"要先清状态，让实体有机会处理（拉弓/吃食物那类）
                inactiveTick(player, action.type);
            }
            execute(player, action);
            action.count++;
            if (action.count == action.limit) {
                stop(player);
                return;
            }
            action.next = action.interval;
        } catch (Throwable t) {
            Log.stack("假人 " + player.fullName() + " 的动作执行失败（已停掉该动作避免刷屏）", t);
            stop(player);
        }
    }

    /** 两次执行之间/停下时要做的事（Carpet 的 {@code inactiveTick}）。 */
    private void inactiveTick(FakePlayer player, Type type) {
        switch (type) {
            case USE -> {
                this.itemUseCooldown = 0;
                try {
                    player.releaseUsingItem();
                } catch (Throwable ignored) {
                    // 没在用物品就会这样，无所谓
                }
            }
            case ATTACK -> abortBlockBreak(player);
            default -> {
                // drop / swapHands 不需要收尾
            }
        }
    }

    /** 中止正在挖的方块（必须发 ABORT，并把裂纹动画清掉）。 */
    private void abortBlockBreak(FakePlayer player) {
        if (this.currentBlock == null) {
            return;
        }
        try {
            player.level().destroyBlockProgress(-1, this.currentBlock, -1);
            player.gameMode.handleBlockBreakAction(this.currentBlock,
                    ServerboundPlayerActionPacket.Action.ABORT_DESTROY_BLOCK,
                    Direction.DOWN, player.level().getMaxY(), -1);
        } catch (Throwable t) {
            Log.debug("中止挖方块失败（" + this.currentBlock + "）：" + t);
        } finally {
            this.currentBlock = null;
            this.blockDamage = 0.0F;
        }
    }

    // ---------------------------------------------------------------- 各动作

    private void execute(FakePlayer player, Action action) {
        switch (action.type) {
            case USE -> executeUse(player);
            case ATTACK -> executeAttack(player, action);
            case DROP_ITEM -> dropItems(player, action.slot, false);
            case DROP_STACK -> dropItems(player, action.slot, true);
            case SWAP_HANDS -> {
                ItemStack offHand = player.getItemInHand(InteractionHand.OFF_HAND);
                player.setItemInHand(InteractionHand.OFF_HAND, player.getItemInHand(InteractionHand.MAIN_HAND));
                player.setItemInHand(InteractionHand.MAIN_HAND, offHand);
            }
        }
    }

    /** 右键使用：主手 → 副手 → 对着空气用（吃东西/拉弓/放物品）。 */
    private void executeUse(FakePlayer player) {
        if (this.itemUseCooldown > 0) {
            return;
        }
        HitResult hit = getTarget(player);
        for (InteractionHand hand : InteractionHand.values()) {
            if (hit.getType() == HitResult.Type.BLOCK) {
                BlockHitResult blockHit = (BlockHitResult) hit;
                BlockPos pos = blockHit.getBlockPos();
                Direction side = blockHit.getDirection();
                Level level = player.level();
                boolean belowBuildLimit = pos.getY() < level.getMaxY() - (side == Direction.UP ? 1 : 0);
                if (belowBuildLimit && level.mayInteract(player, pos)) {
                    InteractionResult result = player.gameMode.useItemOn(player, level,
                            player.getItemInHand(hand), hand, blockHit);
                    if (result instanceof InteractionResult.Success success) {
                        if (success.swingSource() == InteractionResult.SwingSource.SERVER_ONLY) {
                            player.swing(hand, SwingAnimation.DEFAULT, true);
                        }
                        this.itemUseCooldown = 3;
                        return;
                    }
                }
            } else if (hit.getType() == HitResult.Type.ENTITY) {
                EntityHitResult entityHit = (EntityHitResult) hit;
                Entity entity = entityHit.getEntity();
                ItemStack handItem = player.getItemInHand(hand);
                boolean handWasEmpty = handItem.isEmpty();
                boolean itemFrameEmpty = (entity instanceof net.minecraft.world.entity.decoration.ItemFrame frame)
                        && frame.getItem().isEmpty();
                boolean isFeedingHorse = entity instanceof net.minecraft.world.entity.animal.equine.AbstractHorse horse
                        && horse.isAlive()
                        && horse.isFood(handItem)
                        && !(horse instanceof net.minecraft.world.entity.animal.equine.SkeletonHorse);
                Vec3 relativeHitPos = entityHit.getLocation().subtract(entity.getX(), entity.getY(), entity.getZ());
                if (entity.interact(player, hand, relativeHitPos).consumesAction()) {
                    this.itemUseCooldown = 3;
                    return;
                }
                InteractionResult interactionResult = player.interactOn(entity, hand, relativeHitPos);
                if ((interactionResult.consumesAction() && !(handWasEmpty && itemFrameEmpty)) || isFeedingHorse) {
                    this.itemUseCooldown = 3;
                    return;
                }
            }
            // 对着空气用（吃/喝/拉弓/放船…）
            ItemStack handItem = player.getItemInHand(hand);
            if (player.gameMode.useItem(player, player.level(), handItem, hand).consumesAction()) {
                this.itemUseCooldown = 3;
                return;
            }
        }
    }

    /**
     * 左键攻击：打生物直接 {@code attack()}；对方块跑**手写的挖方块状态机**
     * （照抄 Carpet 的 {@code ATTACK} 分支，见 {@code EntityPlayerActionPack} 第 396-459 行）。
     */
    private void executeAttack(FakePlayer player, Action action) {
        HitResult hit = getTarget(player);
        if (hit.getType() == HitResult.Type.ENTITY) {
            EntityHitResult entityHit = (EntityHitResult) hit;
            if (!action.continuous) {
                player.attack(entityHit.getEntity());
                player.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);
            }
            player.resetAttackStrengthTicker();
            return;
        }
        if (hit.getType() != HitResult.Type.BLOCK) {
            player.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);
            return;
        }
        if (this.blockHitDelay > 0) {
            return;
        }
        BlockHitResult blockHit = (BlockHitResult) hit;
        BlockPos pos = blockHit.getBlockPos();
        Direction side = blockHit.getDirection();
        Level level = player.level();

        if (player.blockActionRestricted(level, pos, player.gameMode.getGameModeForPlayer())) {
            return;
        }
        if (this.currentBlock != null && level.getBlockState(this.currentBlock).isAir()) {
            this.currentBlock = null;
            return;
        }
        BlockState state = level.getBlockState(pos);
        if (player.gameMode.getGameModeForPlayer().isCreative()) {
            player.gameMode.handleBlockBreakAction(pos, ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK,
                    side, level.getMaxY(), -1);
            this.blockHitDelay = 5;
            player.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);
            return;
        }
        if (this.currentBlock == null || !this.currentBlock.equals(pos)) {
            // 换目标：先中止旧的
            if (this.currentBlock != null) {
                level.destroyBlockProgress(-1, this.currentBlock, -1);
                player.gameMode.handleBlockBreakAction(this.currentBlock,
                        ServerboundPlayerActionPacket.Action.ABORT_DESTROY_BLOCK, side, level.getMaxY(), -1);
            }
            player.gameMode.handleBlockBreakAction(pos, ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK,
                    side, level.getMaxY(), -1);
            boolean notAir = !state.isAir();
            if (notAir && this.blockDamage == 0.0F) {
                state.attack(level, pos, player);       // 触发方块被敲的声音/粒子
            }
            float progress = state.getDestroyProgress(player, level, pos);
            if (notAir && progress >= 1.0F) {
                this.currentBlock = null;               // 秒破（比如拿对工具）
            } else {
                this.currentBlock = pos;
                this.blockDamage = 0.0F;
            }
            player.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);
            return;
        }
        // 继续挖同一格：累积进度，满了就 STOP（服务器会真正破坏它）
        this.blockDamage += state.getDestroyProgress(player, level, pos);
        if (this.blockDamage >= 1.0F) {
            player.gameMode.handleBlockBreakAction(pos, ServerboundPlayerActionPacket.Action.STOP_DESTROY_BLOCK,
                    side, level.getMaxY(), -1);
            this.currentBlock = null;
            this.blockDamage = 0.0F;
            this.blockHitDelay = 5;
        } else {
            level.destroyBlockProgress(-1, pos, (int) (this.blockDamage * 10.0F));   // 裂纹动画
        }
        player.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);
    }

    /**
     * 丢东西：**照抄 Carpet 的 {@code drop(int selectedSlot, boolean dropAll)}**。
     * <ul>
     *   <li>{@code -2} = all（从背包末尾往前把所有非空格都丢一遍，含盔甲槽与副手）</li>
     *   <li>{@code -1} = 当前选中槽</li>
     *   <li>{@code 40} = 副手；其它数字 = 槽位号</li>
     * </ul>
     */
    private void dropItems(FakePlayer player, int slot, boolean dropAll) {
        net.minecraft.world.entity.player.Inventory inventory = player.getInventory();
        if (slot == -2) {
            // ⚠️ Carpet 写的是 i = getContainerSize()，玩家背包那是越界索引；这里从有效范围往下走
            for (int i = Math.min(inventory.getContainerSize() - 1, 40); i >= 0; i--) {
                dropFromSlot(player, inventory, i, dropAll);
            }
        } else {
            int target = (slot == -1) ? inventory.getSelectedSlot() : slot;
            dropFromSlot(player, inventory, target, dropAll);
        }
        player.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);
    }

    private void dropFromSlot(FakePlayer player, net.minecraft.world.entity.player.Inventory inventory,
                              int slot, boolean dropAll) {
        if (slot < 0 || slot >= inventory.getContainerSize()) {
            return;
        }
        ItemStack stack = inventory.getItem(slot);
        if (stack.isEmpty()) {
            return;
        }
        ItemStack removed = inventory.removeItem(slot, dropAll ? stack.getCount() : 1);
        // scatter=false、Prediction.SERVER_ONLY（服务端权威，别让客户端预测插手）——与 Carpet 一致
        player.drop(removed, false, net.minecraft.util.Prediction.SERVER_ONLY);
    }

    // ---------------------------------------------------------------- 选目标
    /** 视线射线：方块 + 实体，取更近的那个（对应 Carpet 的 {@code Tracer.rayTrace}）。 */
    static HitResult getTarget(FakePlayer player) {
        double reach = player.gameMode.isCreative() ? 5.0D : 4.5D;
        Vec3 from = player.getEyePosition(1.0F);
        Vec3 look = player.getViewVector(1.0F);
        Vec3 to = from.add(look.x * reach, look.y * reach, look.z * reach);

        AABB searchBox = player.getBoundingBox().expandTowards(look.scale(reach)).inflate(1.0D);
        EntityHitResult entityHit = ProjectileUtil.getEntityHitResult(player, from, to, searchBox,
                entity -> !entity.isSpectator() && entity.isPickable(), reach * reach);
        BlockHitResult blockHit = player.level().clip(
                new ClipContext(from, to, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player));

        if (entityHit != null) {
            double entityDistance = from.distanceToSqr(entityHit.getLocation());
            if (blockHit == null || entityDistance < from.distanceToSqr(blockHit.getLocation())) {
                return entityHit;
            }
        }
        if (blockHit != null) {
            return blockHit;
        }
        return BlockHitResult.miss(to, Direction.UP, BlockPos.containing(to));
    }
}
