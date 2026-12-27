package io.yinwu.commandplayer;

import net.minecraft.network.protocol.game.ClientboundEntityPositionSyncPacket;
import net.minecraft.network.protocol.game.ClientboundRotateHeadPacket;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Player;

import java.util.UUID;

/**
 * 假人的"操作状态"（P2）：走路 / 潜行 / 疾跑 / 跳 / 跟随。
 *
 * <p>对应 Carpet 的 {@code EntityPlayerActionPack} 里最基础的那一半（移动与视角），
 * 但**不挂在所有玩家身上**（Carpet 靠 mixin 挂到每个 ServerPlayer），只有假人持有。
 *
 * <p>每 tick 在 {@link FakePlayer#tick()} 开头被调用：把状态写进原版的移动输入字段
 * （{@code LivingEntity.zza/xxa} 是 public 字段、{@code setJumping/setShiftKeyDown/setSprinting} 都是公开方法），
 * 于是原版的移动/碰撞/重力/游泳逻辑照常生效 —— 和我们直接改坐标相比，这样才会正常爬台阶、被挡住、掉下去。
 *
 * <p>持续性语义与 Carpet 一致：{@code move forward} 一直走，直到 {@code /bot stop}；
 * {@code jump} 跳一次；{@code sneak}/{@code sprint} 是开关。
 *
 * <p><b>跟随（{@code /bot follow}）是启发式的，不是 A* 寻路</b>：
 * 朝目标走 + 撞墙跳 + 沿墙滑行 + 水里上浮 + 卡住脱困 + 跟丢/卡死直接传送（都要能在 config 里关）。
 */
final class BotControl {

    private float forward;      // -1..1（持续）
    private float strafe;       // -1..1（持续）
    private boolean jumping;    // 持续跳跃（jump 命令只跳一次）
    private boolean sneak;
    private boolean sprint;
    private UUID followTarget;  // 跟随的玩家（null = 不跟随）

    // ---------------- 跟随用的启发式状态 ----------------
    private int followTicks;
    private double sampleX;
    private double sampleY;
    private double sampleZ;
    private int stuckTicks;          // 累计"想走但没走动"的 tick
    private int escapeTicks;         // 正在脱困的剩余 tick
    private float escapeStrafe = 1.0F;
    private int failedEscapes;       // 连续脱困失败次数
    private int teleportCooldown;    // 传送后的冷却，避免连续传

    // ---------------------------------------------------------------- 命令入口

    /** {@code /bot move forward|backward|left|right|stop}（不带参数 = stop，与 Carpet 一致）。 */
    void move(String direction) {
        this.followTarget = null;   // 手动移动 = 取消跟随
        switch (direction == null ? "stop" : direction) {
            case "forward" -> {
                this.forward = 1.0F;
                this.strafe = 0.0F;
            }
            case "backward" -> {
                this.forward = -1.0F;
                this.strafe = 0.0F;
            }
            case "left" -> {
                this.forward = 0.0F;
                this.strafe = 1.0F;
            }
            case "right" -> {
                this.forward = 0.0F;
                this.strafe = -1.0F;
            }
            default -> stopMovement();
        }
    }

    void stopMovement() {
        this.forward = 0.0F;
        this.strafe = 0.0F;
        this.jumping = false;
        this.followTarget = null;
        this.escapeTicks = 0;
        this.stuckTicks = 0;
        this.failedEscapes = 0;
    }

    /**
     * {@code /bot stop}：**一次停掉所有动作**（移动、跟随、潜行、疾跑、跳跃）。
     * 这是用户要求的主入口 —— 分块的 {@code move stop} / {@code follow stop} 只是它的子集。
     */
    void stopAll() {
        stopMovement();
        this.sneak = false;
        this.sprint = false;
    }

    void setSneak(boolean value) {
        this.sneak = value;
    }

    void setSprint(boolean value) {
        this.sprint = value;
    }

    void jumpOnce() {
        this.jumping = true;
    }

    void follow(UUID target) {
        this.followTarget = target;
        this.followTicks = 0;
        this.stuckTicks = 0;
        this.failedEscapes = 0;
        this.escapeTicks = 0;
    }

    boolean isFollowing() {
        return this.followTarget != null;
    }

    String describe() {
        StringBuilder sb = new StringBuilder();
        sb.append("移动=");
        if (this.followTarget != null) {
            Player target = Bukkit.getPlayer(this.followTarget);
            sb.append("跟随").append(target == null ? "(目标离线)" : target.getName());
        } else if (this.forward != 0.0F || this.strafe != 0.0F) {
            sb.append("forward=").append(this.forward).append(" strafe=").append(this.strafe);
        } else {
            sb.append("停");
        }
        sb.append(" 潜行=").append(this.sneak).append(" 疾跑=").append(this.sprint);
        return sb.toString();
    }

    // ---------------------------------------------------------------- 每 tick

    /** 只在假人自己的区域线程上执行（由 FakePlayer.tick 调）。 */
    void tick(FakePlayer player) {
        try {
            if (this.teleportCooldown > 0) {
                this.teleportCooldown--;
            }
            if (this.followTarget != null) {
                updateFollow(player);
            }
            apply(player);
        } catch (Throwable t) {
            Log.debug("假人 " + player.fullName() + " 的操作状态 tick 失败：" + t);
        }
    }

    /**
     * 跟随（启发式）：
     * <ol>
     *   <li>跟丢（超过 {@code follow.teleport-distance}）→ 直接传过去</li>
     *   <li>朝目标转；距离大于 {@code follow.distance} 就前进</li>
     *   <li>撞墙 → 跳 + 沿墙侧移；水/岩浆里 → 跳（原版语义 = 向上游/上浮）</li>
     *   <li>卡住（想走却没位移）→ 边跳边侧移脱困；连着几次都失败 → 直接传送过去</li>
     * </ol>
     */
    private void updateFollow(FakePlayer player) {
        Config cfg = Config.current();
        Player target = Bukkit.getPlayer(this.followTarget);
        if (target == null || !target.isOnline()) {
            Log.debug("跟随目标离线，停止跟随：" + this.followTarget);
            stopMovement();
            return;
        }
        Location t = target.getLocation();
        double dx = t.getX() - player.getX();
        double dz = t.getZ() - player.getZ();
        double dy = t.getY() - player.getY();
        double distance = Math.sqrt(dx * dx + dz * dz);

        // 1) 跟丢 → 传送（跨维度也行：走管理器那套"移除 + 重建"）
        if (cfg.followTeleportDistance > 0 && distance > cfg.followTeleportDistance
                && this.teleportCooldown == 0) {
            Log.debug("假人 " + player.fullName() + " 跟丢（距离 " + String.format("%.1f", distance)
                    + " > " + cfg.followTeleportDistance + "），直接传送过去");
            this.teleportCooldown = 60;
            this.followTicks = 0;
            this.stuckTicks = 0;
            this.failedEscapes = 0;
            this.escapeTicks = 0;
            player.manager().scheduleFollowTeleport(player, t);
            return;
        }

        // 2) 朝向目标（身体+头一起转，客户端才看得到它在看你）
        float yaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0D);
        player.setYRot(yaw);
        player.setYBodyRot(yaw);
        player.setYHeadRot(yaw);

        boolean inWater = player.isInWater();
        boolean inLava = player.isInLava();
        boolean blocked = player.horizontalCollision;
        double keep = Math.max(1.0D, cfg.followDistance);

        // 3) 卡住检测：每 20 tick 采样一次位移
        this.followTicks++;
        if (this.followTicks % 20 == 0) {
            double moved = Math.sqrt(sq(player.getX() - this.sampleX) + sq(player.getZ() - this.sampleZ));
            this.sampleX = player.getX();
            this.sampleY = player.getY();
            this.sampleZ = player.getZ();
            boolean wantsToMove = distance > keep + 0.5D;
            if (wantsToMove && moved < 0.4D) {
                this.stuckTicks += 20;
            } else if (moved >= 0.4D) {
                this.stuckTicks = 0;
                this.failedEscapes = 0;
            }
            if (this.stuckTicks >= cfg.followStuckTicks && this.escapeTicks == 0) {
                this.failedEscapes++;
                this.stuckTicks = 0;
                this.escapeTicks = 60;                                  // 尝试 3 秒脱困
                this.escapeStrafe = -this.escapeStrafe;                 // 左右交替
                Log.debug("假人 " + player.fullName() + " 跟随卡住 → 脱困尝试 #" + this.failedEscapes
                        + "（目标距离 " + String.format("%.1f", distance) + "）");
                if (this.failedEscapes >= 3 && cfg.followStuckTeleport
                        && cfg.followTeleportDistance > 0 && this.teleportCooldown == 0) {
                    Log.debug("假人 " + player.fullName() + " 连续脱困失败，直接传送过去");
                    this.teleportCooldown = 60;
                    this.failedEscapes = 0;
                    this.escapeTicks = 0;
                    player.manager().scheduleFollowTeleport(player, t);
                    return;
                }
            }
        }

        // 4) 运动决策
        if (this.escapeTicks > 0) {
            this.escapeTicks--;
            this.forward = 1.0F;
            this.strafe = this.escapeStrafe;
            this.jumping = true;                       // 边跳边侧移，蹭过台阶/栅栏
        } else if (distance > keep) {
            this.forward = 1.0F;
            this.strafe = blocked ? (this.followTicks / 20 % 2 == 0 ? 0.6F : -0.6F) : 0.0F;   // 沿墙滑行
            // 撞墙跳；水里/岩浆里跳（原版语义 = 向上游/上浮，水里不会上浮就是没这条）
            this.jumping = cfg.followAutoJump && (blocked || inWater || inLava || player.isUnderWater());
        } else {
            this.forward = 0.0F;
            this.strafe = 0.0F;
            this.jumping = false;
        }

        // 5) 落差太大就不硬追（免得跳进虚空/熔岩）；距离阈值内的传送由第 1 步负责
        if (Math.abs(dy) > 8.0D) {
            this.forward = 0.0F;
            this.strafe = 0.0F;
        }
        // 6) 水里朝上游（保证浮起来再横向游，不会一直沉底走）
        if (inWater && (player.isUnderWater() || dy > 0.5D)) {
            this.jumping = true;
        }
        // 7) 水里/岩浆里游快一点
        if ((inWater || inLava) && !this.sprint) {
            player.setSprinting(true);
        }

        player.connection.resetPosition();
        broadcastRotation(player);
    }

    private static double sq(double value) {
        return value * value;
    }

    /** 把状态写进原版输入字段（下一步原版 AI/物理会照常处理）。 */
    private void apply(FakePlayer player) {
        float vel = this.sneak ? 0.3F : 1.0F;
        player.zza = this.forward * vel;
        player.xxa = this.strafe * vel;
        player.setShiftKeyDown(this.sneak);   // 26.3 里 setSneaking 已改名为 setShiftKeyDown
        player.setSprinting(this.sprint);
        player.setJumping(this.jumping);
        if (this.jumping) {
            this.jumping = false;   // 一次跳完就复位（持续跳由跟随逻辑每 tick 重新设置）
        }
    }

    // ---------------------------------------------------------------- 视角

    /** 绝对朝向（{@code /bot look <yaw> <pitch>}）。 */
    void look(FakePlayer player, float yaw, float pitch) {
        this.followTarget = null;
        player.setYRot(yaw);
        player.setYBodyRot(yaw);
        player.setYHeadRot(yaw);
        player.setXRot(pitch);
        broadcastRotation(player);
    }

    /** 看向某个坐标（{@code /bot look at <x y z>}）。 */
    void lookAt(FakePlayer player, double x, double y, double z) {
        double dx = x - player.getX();
        double dy = y - (player.getY() + player.getEyeHeight());
        double dz = z - player.getZ();
        double horizontal = Math.sqrt(dx * dx + dz * dz);
        float yaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0D);
        float pitch = (float) (-Math.toDegrees(Math.atan2(dy, horizontal)));
        look(player, yaw, pitch);
    }

    /** 相对转身（{@code /bot turn left|right|back}）。 */
    void turn(FakePlayer player, float deltaYaw) {
        this.followTarget = null;
        look(player, player.getYRot() + deltaYaw, player.getXRot());
    }

    /** 把朝向广播给能看到它的玩家（否则客户端只有位置更新、身体不转）。 */
    private static void broadcastRotation(FakePlayer player) {
        try {
            player.level().getServer().getPlayerList().broadcastAll(
                    new ClientboundRotateHeadPacket(player, (byte) (player.yHeadRot * 256.0F / 360.0F)),
                    player.level().dimension());
            player.level().getServer().getPlayerList().broadcastAll(
                    ClientboundEntityPositionSyncPacket.of(player), player.level().dimension());
        } catch (Throwable t) {
            Log.debug("广播假人朝向失败：" + t);
        }
    }
}
