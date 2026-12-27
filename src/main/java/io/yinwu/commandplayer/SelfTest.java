package io.yinwu.commandplayer;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.command.CommandSender;

import java.util.ArrayList;
import java.util.List;

/**
 * 开发/回归用自检（0.3.0）。**仅**通过启动参数 {@code -Dyinwu.selftest=true} 触发，没有对外命令与配置项。
 *
 * <p>走真实命令派发（{@code Bukkit.dispatchCommand}），并用"假人自己当发送者"验证普通玩家
 * （有 use 权限、没有 admin 权限）的路径。断言基于**状态**（谁在/谁不在/模式/tick 数），不依赖聊天回执。
 *
 * <p>命名约定：假人名字 = {@code bot_<创建者>}，被占用时自动加 {@code _2}。
 * 控制台第一次生成 {@code bot_console}，那个假人再生成会给 {@code bot_bot_console}。
 *
 * <p>⚠️ 时序注意：生成现在要等**皮肤解析**（联网，最长 skin.timeout-ms），所以"生成 → 断言"之间留 100 tick。
 */
final class SelfTest {

    private final YinwuCommandPlayer plugin;
    private final FakePlayerManager manager;
    private final List<String> failures = new ArrayList<>();
    private int checks;
    /** P2 断言之间传递"起点位置"。 */
    private Location p2Start;
    /** P3：测试挖方块用的方块位置与"破坏事件里的玩家名"记录。 */
    private Location p3Block;
    private String p3BlockType = "?";
    private final List<String> breakEventPlayers = new ArrayList<>();

    SelfTest(YinwuCommandPlayer plugin, FakePlayerManager manager) {
        this.plugin = plugin;
        this.manager = manager;
    }

    void schedule() {
        if (Boolean.getBoolean("yinwu.quickspawn")) {
            quickSpawnProbe();
            return;
        }
        if (Boolean.getBoolean("yinwu.invtest")) {
            inventoryProbe();
            return;
        }
        // P0 前置：假人是强制生存，会被怪打死 → 自检环境先弄成"安全屋"，
        // 否则一批断言会因为"假人中途死了"而假失败（实测被蜘蛛打死过两次）。
        step(1, "⓪ 自检前置：和平难度 + 清掉现有怪（仅自检时执行）", () -> {
            // ⚠️ 别在这里用原版 gamerule：Canvas 上"碰世界数据"的原版命令从全局区域线程发会 NPE
            //    （实测 `gamerule …` 报 Incorrect argument、`kill <玩家>` 报 getCurrentWorldData() is null）
            dispatchConsole("difficulty peaceful");
            dispatchConsole("kill @e[type=!player,type=!armor_stand]");
        });
        Log.info("[selftest] ========== 开始 0.3.0 自检（/player bot ... 真实命令派发）==========");

        step(20, "① 控制台 /bot spawn", () -> dispatchConsole("bot spawn"));
        step(120, "② 断言：名字 = bot_console，可按创建者找到", () -> {
            check("bot_console 存在", Bukkit.getPlayerExact("bot_console") != null);
            FakePlayer fake = this.manager.resolveByFullName("bot_console");
            check("manager 里有 bot_console", fake != null);
            check("按创建者 console 能找到", this.manager.resolveCreator("console") != null);
            check("名字等于 bot_ + 创建者名", fake != null && "bot_console".equals(fake.fullName()));
        });
        step(140, "③ 皮肤解析情况 + list / status", () -> {
            FakePlayer fake = this.manager.resolveByFullName("bot_console");
            boolean hasSkin = fake != null && fake.getGameProfile().properties().containsKey("textures");
            Log.info("[selftest]   bot_console 皮肤=" + (hasSkin ? "有（召唤者皮肤生效）" : "无（回退默认皮肤，控制台未配 console-name 时属正常）")
                    + " / " + Skins.stats());
            dispatchConsole("bot list");
            dispatchConsole("bot status");
        });

        // ↓↓↓ 以 bot_console 的身份（有 use 权限、无 admin 权限）
        step(160, "④ 普通玩家用 at 参数应被拒", () -> dispatchAs("bot_console", "bot spawn at 0 100 0"));
        step(180, "⑤ 断言：at 被拒、没多出假人", () -> check("假人总数仍为 1（实际 " + this.manager.size() + "）", this.manager.size() == 1));
        step(200, "⑥ 普通玩家 /bot spawn（名字 = bot_bot_console）", () -> dispatchAs("bot_console", "bot spawn"));
        step(300, "⑦ 断言：bot_bot_console 已生成", () -> check("bot_bot_console 存在", Bukkit.getPlayerExact("bot_bot_console") != null));
        step(320, "⑧ 同一个假人再生成第二个应被拒（每人 1 个）", () -> dispatchAs("bot_console", "bot spawn"));
        step(420, "⑨ 断言：总数仍为 2、没有 bot_bot_bot_console", () -> {
            check("假人总数仍为 2（实际 " + this.manager.size() + "）", this.manager.size() == 2);
            check("没有生成第三个（bot_bot_bot_console 不存在）",
                    this.manager.resolveByFullName("bot_bot_bot_console") == null);
        });
        step(440, "⑩ 普通玩家试图移除别人的假人应被拒", () -> dispatchAs("bot_console", "bot kill console"));
        step(460, "⑪ 断言：别人的假人还在", () -> check("bot_console 仍在", Bukkit.getPlayerExact("bot_console") != null));
        step(480, "⑫ 普通玩家移除自己的假人应成功", () -> dispatchAs("bot_console", "bot kill"));
        step(520, "⑬ 断言：自己的假人已消失", () -> check("bot_bot_console 已移除", Bukkit.getPlayerExact("bot_bot_console") == null));

        step(540, "⑭ 控制台再生成（重名应自动变 bot_console_2）", () -> dispatchConsole("bot spawn"));
        step(640, "⑮ 断言：bot_console_2 存在且 bot_console 还在", () -> {
            check("bot_console_2 存在", Bukkit.getPlayerExact("bot_console_2") != null);
            check("bot_console 仍在", Bukkit.getPlayerExact("bot_console") != null);
        });
        step(660, "⑯ 直接调 kill(ServerLevel)（= 原版 /kill 落到假人身上的那条路）", () -> {
            // 不走命令派发：Canvas 上从区域线程 dispatchCommand 会变成"异步派发"（回全局线程 → 又撞世界数据 NPE），
            // 测不出真实行为。这里直接调我们覆写的那条路（区域线程上）。
            FakePlayer fake = this.manager.resolveByFullName("bot_console_2");
            if (fake == null) {
                fail("找不到 bot_console_2，无法测 kill 路径");
                return;
            }
            fake.getBukkitEntity().getScheduler().execute(this.plugin, () -> fake.kill(fake.level()), null, 1L);
        });
        step(780, "⑰ 断言：kill 后干净移除", () -> check("bot_console_2 已移除", Bukkit.getPlayerExact("bot_console_2") == null));

        step(800, "⑱ 清掉所有假人（直接调管理器，避免异步派发的时序干扰）", () -> this.manager.killAll("selftest 清场"));
        step(900, "⑲ 断言：已清空", () -> check("假人记录为空（实际 " + this.manager.size() + "）", this.manager.size() == 0));

        // ⚠️ 原来 ⑳ 也排在 tick 800 → 清场还没落地就生成，名字被占（实测踩过）
        step(1000, "⑳ 生成 survival 假人（测伤害/死亡路径）", () -> dispatchConsole("bot spawn"));
        step(1120, "㉑ 断言 + 体检", () -> {
            FakePlayer fake = this.manager.resolveByFullName("bot_console");
            check("bot_console 已重新生成", fake != null);
            if (fake == null) {
                return;
            }
            boolean invulnerable = fake.isInvulnerableTo(fake.level(), fake.damageSources().genericKill());
            Log.info("[selftest]   " + fake.fullName() + " 体检：模式=" + fake.gameType().getName()
                    + " hasClientLoaded=" + fake.connection.hasClientLoaded()
                    + " isInvulnerableTo=" + invulnerable + " tick=" + fake.tickCount());
            check("不是免伤状态", !invulnerable);
            check("模式是 survival", fake.gameType().getName().equalsIgnoreCase("survival"));
        });
        step(1140, "㉒ 直接造成致命伤害（走 die → 自动移除）", () -> {
            FakePlayer fake = this.manager.resolveByFullName("bot_console");
            if (fake == null) {
                fail("伤害测试找不到假人");
                return;
            }
            fake.getBukkitEntity().getScheduler().execute(this.plugin, () -> {
                boolean hurt = fake.hurtServer(fake.level(), fake.damageSources().generic(), 1000.0F);
                Log.info("[selftest]   hurtServer(generic, 1000) 返回 " + hurt);
            }, null, 1L);
        });
        step(1220, "㉓ 断言：被打死后已自动移除", () ->
                check("bot_console 已移除", this.manager.resolveByFullName("bot_console") == null));
        step(1300, "㉔ 断言：记录清空", () -> check("假人记录为空（实际 " + this.manager.size() + "）", this.manager.size() == 0));
        // ---------------- P1 追加：区块票 / tp / 跨维度 ----------------
        step(1400, "㉕ P1：生成一个假人做区块票测试", () -> dispatchConsole("bot spawn"));
        step(1520, "㉖ 断言：区块票已加、半径对、所在区块已加载", () -> {
            FakePlayer fake = this.manager.resolveByFullName("bot_console");
            check("bot_console 存在", fake != null);
            if (fake == null) {
                return;
            }
            int radius = Config.current().chunkRadius;
            check("持有区块票", fake.chunkTicketHeld());
            check("票半径 = 配置值 " + radius, fake.chunkTicketRadius() == radius);
            check("所在区块已加载", fake.ownChunkLoaded());
            check("模式是 survival（强制生存）", fake.gameType().getName().equalsIgnoreCase("survival"));
        });
        step(1600, "㉗ 管理员 /bot tp 到 +100 格（同世界）", () -> {
            FakePlayer fake = this.manager.resolveByFullName("bot_console");
            if (fake != null) {
                Location here = fake.bukkitLocation();
                dispatchConsole("bot tp " + (here.getBlockX() + 100) + " " + here.getBlockY() + " " + here.getBlockZ());
            }
        });
        step(1720, "㉘ 断言：位置变了、区块票跟着移动、新区块已加载", () -> {
            FakePlayer fake = this.manager.resolveByFullName("bot_console");
            if (fake == null) {
                fail("tp 后找不到 bot_console");
                return;
            }
            Location now = fake.bukkitLocation();
            FakePlayer f = fake;
            int expectedChunkX = now.getBlockX() >> 4;
            check("区块票跟到新位置（票 chunkX=" + f.chunkTicketX() + " 期望≈" + expectedChunkX + "）",
                    Math.abs(f.chunkTicketX() - expectedChunkX) <= 1);
            check("新位置所在区块已加载", fake.ownChunkLoaded());
            check("tick 仍在增长（tick=" + fake.tickCount() + "）", fake.tickCount() > 0);
        });
        step(1760, "㉙ 跨维度：传送到地狱（本测试服没开地狱就跳过）", () -> {
            org.bukkit.World nether = null;
            for (org.bukkit.World w : Bukkit.getWorlds()) {
                if (w.getEnvironment() == org.bukkit.World.Environment.NETHER) {
                    nether = w;
                    break;
                }
            }
            if (nether == null) {
                Log.info("[selftest]   跳过：本测试服没有地狱世界（allow-nether=false）");
                return;
            }
            dispatchConsole("bot tp 0 70 0 in " + nether.getName());
        });
        step(1900, "㉚ 断言：跨维度后仍在我们的假人实例里", () -> {
            FakePlayer fake = this.manager.resolveByFullName("bot_console");
            check("bot_console 仍存在（跨维度重建成功）", fake != null);
            if (fake != null) {
                Log.info("[selftest]   现在维度=" + fake.level().dimension().identifier()
                        + " 皮肤/覆写实例=" + fake.getClass().getSimpleName()
                        + " tick=" + fake.tickCount() + " 区块票=" + fake.chunkTicketHeld());
                check("实例仍是我们的 FakePlayer", fake.getClass() == FakePlayer.class);
            }
        });
        step(1960, "㉛ 清理 P1 测试假人", () -> dispatchConsole("bot kill"));
        // ---------------- P2 追加：移动 / 视角 / 快捷栏 ----------------
        step(2300, "㉝ P2 前置：先清掉所有假人（保证 findByOwner 只匹配到一个）", () -> this.manager.killAll("selftest P2 前置"));
        step(2420, "㉞ P2：生成假人并记住起点 + /bot move forward", () -> {
            dispatchConsole("bot spawn");
        });
        step(2560, "㉟ 记住起点 + 发移动命令", () -> {
            FakePlayer fake = this.manager.resolveByFullName("bot_console");
            if (fake == null) {
                fail("P2 起点：找不到 bot_console");
                return;
            }
            this.p2Start = fake.bukkitLocation();
            dispatchConsole("bot move forward");
        });
        step(2700, "㊱ 断言：真的往前走了", () -> {
            FakePlayer fake = this.manager.resolveByFullName("bot_console");
            if (fake == null || this.p2Start == null) {
                fail("P2 移动：找不到 bot_console 或起点");
                return;
            }
            double moved = fake.bukkitLocation().distance(this.p2Start);
            Log.info("[selftest]   3 秒走了 " + String.format("%.2f", moved) + " 格");
            check("移动命令让它动了（位移=" + String.format("%.2f", moved) + " 格 > 0.5）", moved > 0.5);
            dispatchConsole("bot move stop");
        });
        step(2840, "㊲ 记住停止位置", () -> {
            FakePlayer fake = this.manager.resolveByFullName("bot_console");
            if (fake != null) {
                this.p2Start = fake.bukkitLocation();
            }
        });
        step(2920, "㊳ 断言：停下后 1 秒内基本没动 + look north", () -> {
            FakePlayer fake = this.manager.resolveByFullName("bot_console");
            if (fake == null || this.p2Start == null) {
                return;
            }
            double moved = fake.bukkitLocation().distance(this.p2Start);
            check("停止生效（1 秒位移=" + String.format("%.2f", moved) + " < 0.6）", moved < 0.6);
            dispatchConsole("bot look north");
        });
        step(3000, "㊴ 断言：look north = yaw≈180、hotbar 3 = 选中槽 2", () -> {
            FakePlayer fake = this.manager.resolveByFullName("bot_console");
            if (fake == null) {
                return;
            }
            float yaw = ((fake.getYRot() % 360.0F) + 360.0F) % 360.0F;
            check("朝向已设为北（yaw=" + String.format("%.1f", yaw) + " ≈180）", Math.abs(yaw - 180.0F) < 2.0F);
            dispatchConsole("bot hotbar 3");
            dispatchConsole("bot sneak");
            dispatchConsole("bot unsneak");
        });
        step(3080, "㊵ 断言：快捷栏切到 3", () -> {
            FakePlayer fake = this.manager.resolveByFullName("bot_console");
            if (fake == null) {
                return;
            }
            check("选中槽 = 2（第 3 格）", fake.getInventory().getSelectedSlot() == 2);
            dispatchConsole("bot kill");
        });
        // ---------------- P3 追加：动作 + 体型 ----------------
        step(3300, "㊷ P3 前置：清场 + 登记事件监听（证明破坏/放置事件里的玩家就是假人）", () -> {
            this.manager.killAll("selftest P3 前置");
            org.bukkit.Bukkit.getPluginManager().registerEvents(new org.bukkit.event.Listener() {
                @org.bukkit.event.EventHandler
                public void onBreak(org.bukkit.event.block.BlockBreakEvent event) {
                    breakEventPlayers.add(event.getPlayer().getName());
                }
            }, this.plugin);
        });
        step(3420, "㊸ P3：生成假人", () -> dispatchConsole("bot spawn"));
        step(3560, "㊹ 断言：体型 = 正常玩家的一半（高 ≈0.9、宽 ≈0.3）", () -> {
            FakePlayer fake = this.manager.resolveByFullName("bot_console");
            check("bot_console 已生成", fake != null);
            if (fake == null) {
                return;
            }
            Log.info("[selftest]   身高=" + String.format("%.2f", fake.getBbHeight())
                    + " 宽=" + String.format("%.2f", fake.getBbWidth()));
            check("身高 ≈ 0.9 格（实际 " + String.format("%.2f", fake.getBbHeight()) + "）",
                    Math.abs(fake.getBbHeight() - 0.9F) < 0.2F);
            check("宽 ≈ 0.3 格（实际 " + String.format("%.2f", fake.getBbWidth()) + "）",
                    Math.abs(fake.getBbWidth() - 0.3F) < 0.15F);
        });
        step(3640, "㊺ 造一块石头在假人正前方，并让它看过去 + attack continuous", () -> {
            FakePlayer fake = this.manager.resolveByFullName("bot_console");
            if (fake == null) {
                fail("P3：找不到 bot_console");
                return;
            }
            org.bukkit.Location base = fake.bukkitLocation();
            int bx = base.getBlockX() + 2;
            int by = base.getBlockY();
            int bz = base.getBlockZ();
            this.p3Block = new org.bukkit.Location(base.getWorld(), bx, by, bz);
            Bukkit.getRegionScheduler().run(this.plugin, this.p3Block, task ->
                    this.p3Block.getBlock().setType(org.bukkit.Material.STONE));
            dispatchConsole("bot look at " + (bx + 0.5) + " " + (by + 0.5) + " " + (bz + 0.5));
        });
        step(3760, "㊻ attack continuous（生存挖石头，裸手约 7 秒）", () -> dispatchConsole("bot attack continuous"));
        step(4000, "㊼ 断言：方块被挖掉了，且事件里的玩家名 = bot_console", () -> {
            // ⚠️ 读方块必须在**该区块所属的区域线程**上（全局区域线程读世界会 IllegalStateException）
            FakePlayer fake = this.manager.resolveByFullName("bot_console");
            Location block = this.p3Block;
            if (fake == null || block == null) {
                fail("P3：找不到 bot_console 或测试方块");
                return;
            }
            fake.getBukkitEntity().getScheduler().execute(this.plugin, () -> {
                var type = block.getBlock().getType();
                this.p3BlockType = type.name();
                check("石头被挖掉了（当前=" + type + "）", type.isAir());
                Log.info("[selftest]   BlockBreakEvent 玩家名单=" + this.breakEventPlayers);
                check("BlockBreakEvent 里是假人本人（CoreProtect 会记成这个名字）",
                        this.breakEventPlayers.contains("bot_console"));
                dispatchConsole("bot stop");
            }, null, 1L);
        });
        step(4100, "㊽ 断言：drop / swapHands（主副手互换 + 掉落物出现）", () -> {
            FakePlayer fake = this.manager.resolveByFullName("bot_console");
            if (fake == null) {
                return;
            }
            // 主手放 3 个泥土，副手放 1 个石头，然后交换
            fake.getInventory().setItem(0, new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.DIRT, 3));
            fake.getInventory().setItem(40, new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.STONE, 1));
            fake.getInventory().setSelectedSlot(0);
            dispatchConsole("bot swapHands");
        });
        step(4200, "㊾ 断言：主副手已互换", () -> {
            FakePlayer fake = this.manager.resolveByFullName("bot_console");
            if (fake == null) {
                return;
            }
            var main = fake.getInventory().getItem(0);
            var off = fake.getInventory().getItem(40);
            check("主手变成石头（实际 " + main.getItem() + "）",
                    main.is(net.minecraft.world.item.Items.STONE));
            check("副手变成泥土（实际 " + off.getItem() + "）",
                    off.is(net.minecraft.world.item.Items.DIRT));
            dispatchConsole("bot drop");
        });
        step(4300, "㊿ 断言：drop 掉了东西（附近出现掉落物）", () -> {
            FakePlayer fake = this.manager.resolveByFullName("bot_console");
            if (fake == null) {
                return;
            }
            // 同理：读实体也要在假人自己的区域线程上
            fake.getBukkitEntity().getScheduler().execute(this.plugin, () -> {
                long items = fake.getBukkitEntity().getNearbyEntities(3.0D, 3.0D, 3.0D).stream()
                        .filter(e -> e instanceof org.bukkit.entity.Item).count();
                check("附近有掉落物（" + items + " 个）", items >= 1);
                dispatchConsole("bot kill");
            }, null, 1L);
        });
        step(4340, "52 指定槽位丢：把 3 个泥土放槽 9（选中槽是 0），然后 /bot drop 9", () -> {
            FakePlayer fake = this.manager.resolveByFullName("bot_console");
            if (fake == null) {
                return;
            }
            fake.getInventory().setItem(9, new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.DIRT, 3));
            fake.getInventory().setSelectedSlot(0);
            dispatchConsole("bot drop 9");
        });
        step(4440, "53 断言：槽 9 被丢掉、选中槽的东西没动", () -> {
            FakePlayer fake = this.manager.resolveByFullName("bot_console");
            if (fake == null) {
                return;
            }
            fake.getBukkitEntity().getScheduler().execute(this.plugin, () -> {
                var slot9 = fake.getInventory().getItem(9);
                // ⚠️ drop（不是 dropStack）每次只丢 **1 个**：3 个泥土应该剩 2 个（Carpet 语义）
                check("槽 9 少了 1 个（剩 " + slot9.getCount() + " 个，期望 2）", slot9.getCount() == 2);
                long items = fake.getBukkitEntity().getNearbyEntities(3.0D, 3.0D, 3.0D).stream()
                        .filter(e -> e instanceof org.bukkit.entity.Item).count();
                check("附近掉落物 ≥2（实际 " + items + "）", items >= 2);
                dispatchConsole("bot kill");
            }, null, 1L);
        });
        // ---------------- 回归：远离出生点生成（Canvas/Moonrise 区域线程校验） ----------------
        // 2026-10-09 生产事故固化：假人**必须在 placeNewPlayer 之前就把坐标写好**，
        // 否则实体的 chunk 还是默认的 [0,0]，而生成任务跑在目标区块的区域线程上 →
        // Moonrise `Thread failed main thread check: Cannot add entity off-main thread … chunk_pos=[0, 0]`。
        // 出生点附近（chunk 0,0 与目标同区域）会**碰巧通过**，所以这条断言必须放在离出生点很远的地方。
        step(4560, "54 回归：在远离出生点处生成（chunk 375,81，和出生点不同区域）", () -> {
            int y = (int) Bukkit.getWorlds().get(0).getSpawnLocation().getY();
            dispatchConsole("bot spawn at 6000 " + y + " 1300");
        });
        step(4700, "55 断言：远坐标假人真的生成出来了（实体 chunk = 目标 chunk）", () -> {
            FakePlayer fake = this.manager.resolveByFullName("bot_console");
            check("远坐标 bot_console 已生成（实际 " + (fake == null ? "null" : "有") + "）", fake != null);
            if (fake != null) {
                Location at = fake.bukkitLocation();
                Log.info("[selftest]   远坐标位置=" + at.getBlockX() + "/" + at.getBlockY() + "/" + at.getBlockZ()
                        + " 区块票 chunkX=" + fake.chunkTicketX() + " 区块已加载=" + fake.ownChunkLoaded());
                check("位置落在远坐标（x≈6000，实际 " + at.getBlockX() + "）", Math.abs(at.getBlockX() - 6000) < 16);
                check("区块票跟着到远区块 375（实际 " + fake.chunkTicketX() + "）",
                        Math.abs(fake.chunkTicketX() - 375) <= 1);
            }
            dispatchConsole("bot kill");
        });
        step(4900, "51 汇总", () -> Log.info("[selftest] ========== 结束：共 " + this.checks + " 项断言，"
                + (this.failures.isEmpty() ? "全部通过 ✓" : this.failures.size() + " 项失败 ✗ " + this.failures)
                + " =========="));
    }

    // ---------------------------------------------------------------- 步骤

    /**
     * 快速回归（启动参数 {@code -Dyinwu.quickspawn=true}）：只做一件事 —— 让控制台在**远离出生点**
     * 的地方（chunk 375,81）生成一个假人，然后打一行 **ASCII** 结果（`QUICKSPAWN RESULT: PASS|FAIL`）。
     *
     * <p>为什么要它：完整自检要跑 ~4.5 分钟，而"生成必须在 {@code placeNewPlayer} **之前**定位"这条
     * 只需看一眼远处的生成能不能过 —— 30 秒出结论。
     * 服务器由外部脚本读到结果行后关掉，这里**不**自己 shutdown。
     */
    private void quickSpawnProbe() {
        final int farX = 6000;
        final int farZ = 1300;
        Log.info("[selftest] ===== QUICKSPAWN 模式：只测「远离出生点生成」=====");
        step(20, "Q1 和平难度（免得假人被怪打死干扰）", () -> dispatchConsole("difficulty peaceful"));
        step(40, "Q2 控制台在 x=" + farX + " z=" + farZ + " 生成假人", () -> {
            int y = (int) Bukkit.getWorlds().get(0).getSpawnLocation().getY();
            dispatchConsole("bot spawn at " + farX + " " + y + " " + farZ);
        });
        step(200, "Q3 断言 + 打结果行", () -> {
            FakePlayer fake = this.manager.resolveByFullName("bot_console");
            boolean online = Bukkit.getPlayerExact("bot_console") != null;
            boolean ok = fake != null && online;
            if (!ok) {
                fail("远坐标生成失败：bot_console 不在玩家列表（见上面的 placeNewPlayer 异常）");
            }
            String where = fake == null ? "-" : (fake.getBlockX() + "/" + fake.getBlockY() + "/" + fake.getBlockZ());
            String ticket = fake == null ? "-" : String.valueOf(fake.chunkTicketX());
            Log.info("[selftest] QUICKSPAWN RESULT: " + (ok ? "PASS" : "FAIL")
                    + " online=" + online + " pos=" + where + " ticketChunkX=" + ticket
                    + " expectedChunkX=" + (farX >> 4) + " failures=" + this.failures.size());
            if (fake != null) {
                dispatchConsole("bot kill");
            }
        });
        step(320, "Q4 结束", () -> Log.info("[selftest] QUICKSPAWN DONE"));
    }

    /**
     * 快速回归（启动参数 {@code -Dyinwu.invtest=true}）：只测 0.8.0 的两件事 ——
     * <b>假人背包界面</b>（能不能开 / 槽位映射对不对 / shift 搬东西 / 关掉后假人恢复）
     * 与 <b>自动补货</b>（手上一叠用完会不会自己从背包补）。
     *
     * <p>用两个假人互测：{@code bot_console} 是被看的那个，{@code bot_bot_console} 当"查看者"
     * （它是真 ServerPlayer，`openMenu` 走的是同一条路；只是它的连接是假的，所以这里断言的是
     * **服务端状态**——界面长什么样还得人肉看一眼）。
     */
    private void inventoryProbe() {
        Log.info("[selftest] ===== INVTEST 模式：假人背包界面 + 自动补货 =====");
        step(20, "I1 和平难度", () -> dispatchConsole("difficulty peaceful"));
        step(40, "I2 生成被看的假人 bot_console", () -> dispatchConsole("bot spawn"));
        step(200, "I3 布置背包 + 再造一个当\"查看者\"的 bot_bot_console", () -> {
            FakePlayer target = this.manager.resolveByFullName("bot_console");
            if (target == null) {
                fail("I3：bot_console 没生成出来");
                return;
            }
            target.getInventory().setItem(0, new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.DIRT, 3));
            target.getInventory().setItem(20, new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.STONE, 5));
            target.getInventory().setSelectedSlot(0);
            dispatchAs("bot_console", "bot spawn");
        });
        step(260, "I3b 断言：带名字的那个假人 3 秒内就出来了（皮肤解析不许挡住生成）", () -> {
            // 这一条专门盯"spawn 被皮肤解析拖住"的回归：
            // bot_bot_console 的皮肤要去 Mojang 现取（离线服、而且这台机常年连不上 → 会走到 skin.timeout-ms），
            // 旧实现是"取完才生成"→ 这里 3 秒（60 tick）根本等不到；新实现是"先用默认皮肤生成，皮肤异步补"。
            check("『bot_bot_console』在 skin 解析完成前就已经生成（没被网络挡住）",
                    Bukkit.getPlayerExact("bot_bot_console") != null);
        });
        step(340, "I4 以 bot_bot_console 的身份打开 bot_console 的背包", () -> {
            FakePlayer target = this.manager.resolveByFullName("bot_console");
            org.bukkit.entity.Player viewer = Bukkit.getPlayerExact("bot_bot_console");
            if (target == null || viewer == null) {
                fail("I4：假人/查看者不全（第 3 步的第二个假人没出来？）");
                return;
            }
            this.manager.openInventoryFor(viewer, target);
        });
        step(420, "I5 断言：菜单开出来了、槽位映射对、假人被暂停", () -> {
            FakePlayer target = this.manager.resolveByFullName("bot_console");
            org.bukkit.entity.Player viewer = Bukkit.getPlayerExact("bot_bot_console");
            if (target == null || viewer == null) {
                fail("I5：对象没了");
                return;
            }
            net.minecraft.world.inventory.AbstractContainerMenu menu =
                    ((org.bukkit.craftbukkit.entity.CraftPlayer) viewer).getHandle().containerMenu;
            boolean ours = menu instanceof FakePlayerInventoryMenu;
            check("查看者的 containerMenu 是我们的假人背包菜单", ours);
            if (!ours) {
                return;
            }
            Log.info("[selftest]   菜单槽位数=" + menu.slots.size()
                    + " 槽0(按钮)=" + FakePlayerInventoryMenu.describeSlot(menu, 0)
                    + " 槽45(快捷栏1)=" + FakePlayerInventoryMenu.describeSlot(menu, 45)
                    + " 槽29(主背包)=" + FakePlayerInventoryMenu.describeSlot(menu, 29)
                    + " 假人暂停=" + target.inventoryOpen());
            check("槽位数 = 54(容器区 9x6) + 36(查看者背包) = 90", menu.slots.size() == 90);
            check("槽 0 = 停止按钮（GCA 排版：第一格就是 stop_all，图标 = GCA 的 barrier/structure_void）",
                    isGcaButtonIcon(menu.slots.get(0).getItem())
                            && menu.slots.get(0).getItem().get(net.minecraft.core.component.DataComponents.CUSTOM_NAME) != null);
            check("槽 45 = 假人快捷栏第 1 格的泥土×3（GCA 把快捷栏放最后一行）",
                    menu.slots.get(FakePlayerInventoryMenu.slotOfBotSlot(0)).getItem()
                            .is(net.minecraft.world.item.Items.DIRT)
                            && menu.slots.get(FakePlayerInventoryMenu.slotOfBotSlot(0)).getItem().getCount() == 3);
            check("槽 29 = 假人主背包（下标 20）的石头×5（GCA：主背包在下标 9 起）",
                    menu.slots.get(FakePlayerInventoryMenu.slotOfBotSlot(20)).getItem()
                            .is(net.minecraft.world.item.Items.STONE));
            check("快捷栏 1 按钮在槽 9、间隔12 在槽 5、一直左键在槽 6、一直右键在槽 8（对齐 GCA addButton）",
                    FakePlayerInventoryMenu.Btn.HOTBAR_1.slot == 9
                            && FakePlayerInventoryMenu.Btn.ATTACK_12.slot == 5
                            && FakePlayerInventoryMenu.Btn.ATTACK_ON.slot == 6
                            && FakePlayerInventoryMenu.Btn.USE_ON.slot == 8);
            check("图标/数量同步 GCA：快捷栏 3 按钮是 structure_void×3（数量=格号）",
                    menu.slots.get(FakePlayerInventoryMenu.Btn.HOTBAR_3.slot).getItem()
                            .is(net.minecraft.world.item.Items.STRUCTURE_VOID)
                            && menu.slots.get(FakePlayerInventoryMenu.Btn.HOTBAR_3.slot).getItem().getCount() == 3);
            check("打开期间假人被标记为暂停（动作/补货让位）", target.inventoryOpen());
            check("服务里记着 1 个查看者", this.manager.openInventoryCount(target) == 1);
        });
        step(460, "I6 shift 点击：把假人快捷栏第 1 格的泥土搬进查看者背包", () -> {
            org.bukkit.entity.Player viewer = Bukkit.getPlayerExact("bot_bot_console");
            if (viewer == null) {
                fail("I6：查看者没了");
                return;
            }
            net.minecraft.world.inventory.AbstractContainerMenu menu =
                    ((org.bukkit.craftbukkit.entity.CraftPlayer) viewer).getHandle().containerMenu;
            if (!(menu instanceof FakePlayerInventoryMenu)) {
                fail("I6：菜单不是我们的");
                return;
            }
            menu.quickMoveStack(((org.bukkit.craftbukkit.entity.CraftPlayer) viewer).getHandle(),
                    FakePlayerInventoryMenu.slotOfBotSlot(0));
        });
        step(520, "I7 断言：搬走了；然后关掉界面", () -> {
            FakePlayer target = this.manager.resolveByFullName("bot_console");
            org.bukkit.entity.Player viewer = Bukkit.getPlayerExact("bot_bot_console");
            if (target == null || viewer == null) {
                fail("I7：对象没了");
                return;
            }
            check("假人槽 0 已经空了", target.getInventory().getItem(0).isEmpty());
            check("查看者背包里拿到了泥土", viewer.getInventory().contains(org.bukkit.Material.DIRT));
            ((org.bukkit.craftbukkit.entity.CraftPlayer) viewer).getHandle().closeContainer();
        });
        step(580, "I8 断言：关掉后假人恢复（不再暂停、没有残留记录）", () -> {
            FakePlayer target = this.manager.resolveByFullName("bot_console");
            if (target == null) {
                fail("I8：目标假人没了");
                return;
            }
            check("假人的暂停标记已清除", !target.inventoryOpen());
            check("服务里没有残留的查看者记录", this.manager.openInventoryCount(target) == 0);
        });
        step(620, "I9 自动补货：手泥土×2 + 背包槽20 泥土×6，抬头后 use continuous", () -> {
            FakePlayer target = this.manager.resolveByFullName("bot_console");
            if (target == null) {
                fail("I9：目标假人没了");
                return;
            }
            target.getInventory().setItem(0, new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.DIRT, 2));
            target.getInventory().setItem(20, new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.DIRT, 6));
            target.getInventory().setSelectedSlot(0);
            dispatchConsole("bot look up");      // 免得 use 真的往地上放方块
            dispatchConsole("bot use continuous");
        });
        step(720, "I10 对手：把手上的那一叠清空（模拟\"用完了\"）", () -> {
            FakePlayer target = this.manager.resolveByFullName("bot_console");
            if (target == null) {
                fail("I10：目标假人没了");
                return;
            }
            check("use 动作确实在跑（自动补货的前置条件）", target.actions().isActive());
            target.getInventory().setItem(0, net.minecraft.world.item.ItemStack.EMPTY);
        });
        step(820, "I11 断言：手被自动补回来了", () -> {
            FakePlayer target = this.manager.resolveByFullName("bot_console");
            if (target == null) {
                fail("I11：目标假人没了");
                return;
            }
            net.minecraft.world.item.ItemStack hand = target.getInventory().getItem(0);
            net.minecraft.world.item.ItemStack source = target.getInventory().getItem(20);
            Log.info("[selftest]   补货后 手上=" + describe(hand) + " 槽20=" + describe(source));
            check("手上重新有泥土了（自动补货生效）",
                    !hand.isEmpty() && hand.is(net.minecraft.world.item.Items.DIRT));
            check("补的正是背包里那一叠（槽 20 变少/空了）", source.getCount() < 6);
        });
        step(880, "I12 GUI 控制按钮：重新打开界面（9x6 + 13 个按钮，对齐 GCA）", () -> {
            FakePlayer target = this.manager.resolveByFullName("bot_console");
            org.bukkit.entity.Player viewer = Bukkit.getPlayerExact("bot_bot_console");
            if (target == null || viewer == null) {
                fail("I12：对象没了");
                return;
            }
            dispatchConsole("bot look up");     // 打空气，别真去挖地
            this.manager.openInventoryFor(viewer, target);
        });
        step(960, "I13 断言：13 个按钮都在、拿不走；点『快捷栏 3』", () -> {
            FakePlayer target = this.manager.resolveByFullName("bot_console");
            org.bukkit.entity.Player viewer = Bukkit.getPlayerExact("bot_bot_console");
            if (target == null || viewer == null) {
                fail("I13：对象没了");
                return;
            }
            net.minecraft.server.level.ServerPlayer handle =
                    ((org.bukkit.craftbukkit.entity.CraftPlayer) viewer).getHandle();
            net.minecraft.world.inventory.AbstractContainerMenu menu = handle.containerMenu;
            if (!(menu instanceof FakePlayerInventoryMenu)) {
                fail("I13：菜单不是我们的");
                return;
            }
            int empty = 0;
            for (FakePlayerInventoryMenu.Btn b : FakePlayerInventoryMenu.Btn.values()) {
                if (menu.slots.get(b.slot).getItem().isEmpty()) {
                    empty++;
                }
            }
            int total = FakePlayerInventoryMenu.Btn.values().length;
            check("13 个控制按钮都有图标（共 " + total + " 个，空的 " + empty + " 个）", empty == 0 && total == 13);
            check("按钮拿不走（mayPickup=false）",
                    !menu.slots.get(FakePlayerInventoryMenu.Btn.STOP.slot).mayPickup(handle));
            click(menu, handle, FakePlayerInventoryMenu.Btn.HOTBAR_3);
        });
        step(1040, "I14 断言：假人手持切到第 3 格；点『一直左键』", () -> {
            FakePlayer target = this.manager.resolveByFullName("bot_console");
            org.bukkit.entity.Player viewer = Bukkit.getPlayerExact("bot_bot_console");
            if (target == null || viewer == null) {
                fail("I14：对象没了");
                return;
            }
            net.minecraft.server.level.ServerPlayer handle =
                    ((org.bukkit.craftbukkit.entity.CraftPlayer) viewer).getHandle();
            check("点『快捷栏 3』后假人手持 = 槽 2（实际 " + target.getInventory().getSelectedSlot() + "）",
                    target.getInventory().getSelectedSlot() == 2);
            if (handle.containerMenu instanceof FakePlayerInventoryMenu menu) {
                click(menu, handle, FakePlayerInventoryMenu.Btn.ATTACK_ON);
            }
        });
        step(1120, "I15 断言：一直左键 = ATTACK continuous；再点一下关掉；点『间隔12』", () -> {
            FakePlayer target = this.manager.resolveByFullName("bot_console");
            org.bukkit.entity.Player viewer = Bukkit.getPlayerExact("bot_bot_console");
            if (target == null || viewer == null) {
                fail("I15：对象没了");
                return;
            }
            net.minecraft.server.level.ServerPlayer handle =
                    ((org.bukkit.craftbukkit.entity.CraftPlayer) viewer).getHandle();
            check("『一直左键』→ ATTACK/continuous（实际 " + target.actions().activeType()
                            + "/" + target.actions().activeMode() + "）",
                    target.actions().activeType() == BotActionPack.Type.ATTACK
                            && "continuous".equals(target.actions().activeMode()));
            if (handle.containerMenu instanceof FakePlayerInventoryMenu menu) {
                check("图标同步 GCA：开启 = barrier（屏障）",
                        menu.slots.get(FakePlayerInventoryMenu.Btn.ATTACK_ON.slot).getItem()
                                .is(net.minecraft.world.item.Items.BARRIER));
                click(menu, handle, FakePlayerInventoryMenu.Btn.ATTACK_ON);      // 再点一下 = 关
            }
        });
        step(1200, "I16 断言：开关语义生效；点『间隔12』（GCA 的 interval 12）", () -> {
            FakePlayer target = this.manager.resolveByFullName("bot_console");
            org.bukkit.entity.Player viewer = Bukkit.getPlayerExact("bot_bot_console");
            if (target == null || viewer == null) {
                fail("I16：对象没了");
                return;
            }
            net.minecraft.server.level.ServerPlayer handle =
                    ((org.bukkit.craftbukkit.entity.CraftPlayer) viewer).getHandle();
            check("再点一下动作停了", target.actions().activeType() == null);
            if (handle.containerMenu instanceof FakePlayerInventoryMenu menu) {
                check("图标同步 GCA：关闭 = structure_void（结构空位）",
                        menu.slots.get(FakePlayerInventoryMenu.Btn.ATTACK_ON.slot).getItem()
                                .is(net.minecraft.world.item.Items.STRUCTURE_VOID));
                click(menu, handle, FakePlayerInventoryMenu.Btn.ATTACK_12);
            }
        });
        step(1280, "I17 断言：间隔12 = ATTACK interval 12；点『停止』→ 清空", () -> {
            FakePlayer target = this.manager.resolveByFullName("bot_console");
            org.bukkit.entity.Player viewer = Bukkit.getPlayerExact("bot_bot_console");
            if (target == null || viewer == null) {
                fail("I17：对象没了");
                return;
            }
            net.minecraft.server.level.ServerPlayer handle =
                    ((org.bukkit.craftbukkit.entity.CraftPlayer) viewer).getHandle();
            check("『间隔12』按钮 = ATTACK/interval 12（实际 " + target.actions().activeMode() + "）",
                    target.actions().activeType() == BotActionPack.Type.ATTACK
                            && "interval 12".equals(target.actions().activeMode()));
            if (handle.containerMenu instanceof FakePlayerInventoryMenu menu) {
                click(menu, handle, FakePlayerInventoryMenu.Btn.STOP);
            }
        });
        step(1360, "I18 断言：『停止』清空；关掉背包界面", () -> {
            FakePlayer target = this.manager.resolveByFullName("bot_console");
            org.bukkit.entity.Player viewer = Bukkit.getPlayerExact("bot_bot_console");
            if (target == null || viewer == null) {
                fail("I18：对象没了");
                return;
            }
            check("『停止』按钮把动作清空了", target.actions().activeType() == null);
            ((org.bukkit.craftbukkit.entity.CraftPlayer) viewer).getHandle().closeContainer();
        });
        step(1440, "I19 末影箱：给假人末影箱塞 5 个金锭，然后打开它的末影箱", () -> {
            FakePlayer target = this.manager.resolveByFullName("bot_console");
            org.bukkit.entity.Player viewer = Bukkit.getPlayerExact("bot_bot_console");
            if (target == null || viewer == null) {
                fail("I19：对象没了");
                return;
            }
            target.getEnderChestInventory().setItem(0,
                    new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.GOLD_INGOT, 5));
            this.manager.openEnderChestFor(viewer, target);
        });
        step(1560, "I20 断言：末影箱菜单 27+36 格、能看到那 5 个金锭；关掉", () -> {
            org.bukkit.entity.Player viewer = Bukkit.getPlayerExact("bot_bot_console");
            if (viewer == null) {
                fail("I20：查看者没了");
                return;
            }
            net.minecraft.server.level.ServerPlayer handle =
                    ((org.bukkit.craftbukkit.entity.CraftPlayer) viewer).getHandle();
            net.minecraft.world.inventory.AbstractContainerMenu menu = handle.containerMenu;
            boolean ours = menu instanceof FakePlayerEnderChestMenu;
            check("查看者的 containerMenu 是假人末影箱菜单", ours);
            if (!ours) {
                return;
            }
            check("末影箱菜单槽位数 = 27 + 36 = 63", menu.slots.size() == 63);
            check("槽 0 = 假人末影箱里的金锭×5",
                    menu.slots.get(0).getItem().is(net.minecraft.world.item.Items.GOLD_INGOT)
                            && menu.slots.get(0).getItem().getCount() == 5);
            handle.closeContainer();
        });
        step(1640, "I21 存读档：手上放 7 个钻石，然后 /bot kill", () -> {
            FakePlayer target = this.manager.resolveByFullName("bot_console");
            if (target == null) {
                fail("I21：目标假人没了");
                return;
            }
            target.getInventory().setItem(0, new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.DIAMOND, 7));
            dispatchConsole("bot stop");
            dispatchConsole("bot kill");
        });
        step(1880, "I22 重新 /bot spawn（26.3 必须自己 load playerdata 才回得来）", () -> dispatchConsole("bot spawn"));
        step(2040, "I23 断言：钻石还在（kill→spawn 背包延续）", () -> {
            FakePlayer target = this.manager.resolveByFullName("bot_console");
            check("bot_console 重新生成出来了", target != null);
            if (target == null) {
                return;
            }
            net.minecraft.world.item.ItemStack hand = target.getInventory().getItem(0);
            Log.info("[selftest]   重新生成后 手上=" + describe(hand));
            check("手上还是 7 个钻石（playerdata 被正确加载）",
                    hand.is(net.minecraft.world.item.Items.DIAMOND) && hand.getCount() == 7);
        });
        step(2160, "I24 收尾 + 结果行", () -> {
            boolean ok = this.failures.isEmpty();
            Log.info("[selftest] INVTEST RESULT: " + (ok ? "PASS" : "FAIL")
                    + " checks=" + this.checks + " failures=" + this.failures);
            dispatchConsole("bot stop");
            dispatchConsole("bot kill");
            dispatchConsole("bot kill bot_console");
        });
    }

    /** GCA 的按钮图标只有这两种：关 = 结构空位、开 = 屏障（见 ButtonBuilder 默认值）。 */
    private static boolean isGcaButtonIcon(net.minecraft.world.item.ItemStack stack) {
        return stack.is(net.minecraft.world.item.Items.BARRIER)
                || stack.is(net.minecraft.world.item.Items.STRUCTURE_VOID);
    }

    /** 模拟"点了某个 GUI 按钮"：走的就是原版点击入口 {@code AbstractContainerMenu#clicked}。 */
    private static void click(net.minecraft.world.inventory.AbstractContainerMenu menu,
                              net.minecraft.server.level.ServerPlayer viewer,
                              FakePlayerInventoryMenu.Btn btn) {
        menu.clicked(btn.slot, 0, net.minecraft.world.inventory.ContainerInput.PICKUP, viewer);
    }

    private static String describe(net.minecraft.world.item.ItemStack stack) {
        return stack.isEmpty() ? "空" : (stack.getItem() + "×" + stack.getCount());
    }

    private interface StepAction {
        void run();
    }

    private void step(long delayTicks, String title, StepAction action) {
        Bukkit.getGlobalRegionScheduler().runDelayed(this.plugin, task -> {
            Log.info("[selftest] " + title);
            try {
                action.run();
            } catch (Throwable t) {
                fail(title + " 抛异常：" + t);
                Log.stack("[selftest] " + title + " 抛异常", t);
            }
        }, Math.max(1L, delayTicks));
    }

    private void dispatchConsole(String command) {
        Bukkit.dispatchCommand(Bukkit.getConsoleSender(), command);
    }

    /** 让**指定假人**当发送者（按假人全名找，不按创建者名）——必须回到它自己的区域线程。 */
    private void dispatchAs(String botFullName, String command) {
        FakePlayer fake = this.manager.resolveByFullName(botFullName);
        if (fake == null) {
            fail("dispatchAs 找不到假人：" + botFullName);
            return;
        }
        CommandSender sender = fake.getBukkitEntity();
        boolean accepted = fake.getBukkitEntity().getScheduler().execute(this.plugin,
                () -> Bukkit.dispatchCommand(sender, command), null, 1L);
        if (!accepted) {
            fail("dispatchAs 调度失败（实体已回收）：" + botFullName);
            return;
        }
        Log.info("[selftest]   以 " + fake.fullName() + " 的身份（op=" + sender.isOp()
                + ", admin权限=" + sender.hasPermission(YinwuCommandPlayer.PERM_ADMIN) + "）派发：/" + command);
    }

    private void check(String what, boolean ok) {
        this.checks++;
        if (ok) {
            Log.info("[selftest]   ✓ " + what);
        } else {
            fail(what);
        }
    }

    private void fail(String what) {
        this.failures.add(what);
        Log.warn("[selftest]   ✗ " + what);
    }
}
