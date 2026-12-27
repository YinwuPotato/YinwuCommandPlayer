package io.yinwu.commandplayer;

import com.google.common.collect.HashMultimap;
import com.mojang.authlib.GameProfile;
import com.mojang.authlib.properties.Property;
import com.mojang.authlib.properties.PropertyMap;
import net.minecraft.core.UUIDUtil;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.DisconnectionDetails;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.level.portal.TeleportTransition;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.ValueInput;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.bukkit.craftbukkit.CraftServer;
import org.bukkit.craftbukkit.CraftWorld;
import org.bukkit.craftbukkit.entity.CraftPlayer;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 假人的生成 / 移除 / 传送 / 跨维度 / 持久化 / 看门狗。
 *
 * <p>命令面（0.3.1 起）：{@code /bot spawn|kill|status|list|reload}，P1 增加 {@code /bot tp}。
 *
 * <p><b>Canvas 硬约束（实测）</b>：生成必须在目标区块的区域线程、失败要回滚、
 * 禁止 teleport、移除要回自己的区域线程、别碰全局 MinecraftServer API、补 hasClientLoaded、
 * 覆写 kill、皮肤要自己写档案 + 全开皮肤部件。
 */
final class FakePlayerManager {

    /** 控制台创建的假人归"服务器"所有（不受每人上限约束、名字是 bot_console[_N]）。 */
    static final UUID CONSOLE_OWNER = new UUID(0L, 0L);

    /** 给 {@code ProblemReporter.ScopedCollector} 用的 slf4j logger（原版那步也要一个）。 */
    private static final org.slf4j.Logger SLF4J = org.slf4j.LoggerFactory.getLogger("YinwuCommandPlayer");

    private final YinwuCommandPlayer plugin;
    private final BotStore botStore;

    /** 0.8.0：假人背包界面（跨区域线程的销账都交给它）。 */
    private BotInventoryService inventoryService;

    private final Map<String, FakePlayer> byKey = Collections.synchronizedMap(new LinkedHashMap<>());
    private final Map<String, UUID> ownerByKey = Collections.synchronizedMap(new LinkedHashMap<>());
    private final Map<String, String> ownerNameByKey = Collections.synchronizedMap(new LinkedHashMap<>());
    // 从延迟召回开始就预留名字和创建者，防止 /bot spawn 在召回完成前重复占用名额。
    private final Map<String, UUID> spawning = new ConcurrentHashMap<>();
    private final Set<String> removing = ConcurrentHashMap.newKeySet();

    FakePlayerManager(YinwuCommandPlayer plugin) {
        this.plugin = plugin;
        this.botStore = new BotStore(plugin.getDataFolder(),
                command -> Bukkit.getAsyncScheduler().runNow(plugin, task -> command.run()));
    }

    void setInventoryService(BotInventoryService service) {
        this.inventoryService = service;
    }

    // ================================================================ 生成

    /** 玩家/控制台通过命令生成（任意线程）：校验 → 取皮肤 → 落到目标区块的区域线程生成。 */
    void requestSpawn(CommandSender sender, Location target) {
        Config cfg = Config.current();
        UUID owner = ownerUuid(sender);
        String creatorName = senderName(sender);

        String botName = Names.botNameFor(creatorName, this::isNameTaken);
        if (botName == null) {
            reply(sender, cfg.messagePrefix + "§c名字已经用满了，生成失败");
            return;
        }
        String key = Names.key(botName);

        if (!checkTarget(target)) {
            reply(sender, cfg.messagePrefix + "§c坐标超出世界范围或世界不存在");
            return;
        }

        Location spawnTarget = target.clone();
        spawnTarget.setY(target.getY() + cfg.offsetY);

        String rejection = reserveSpawn(cfg, key, owner);
        if (rejection != null) {
            reply(sender, cfg.messagePrefix + rejection);
            return;
        }
        reply(sender, cfg.messagePrefix + "§7正在生成 " + botName + " …");

        // ⚠️ 皮肤**绝不能挡住生成**：离线服第一次要现去 Mojang 取（最长 skin.timeout-ms），
        //    以前是"取完才生成"→ 用户实测每次 /bot spawn 都要等好几秒。
        //    现在：档案里已有（正版服）或已缓存 → 带着真皮肤立刻生成；
        //    否则 → **先用默认皮肤立刻生成**，皮肤取到了再异步补（见 doSpawn 末尾）。
        Property directSkin = (sender instanceof Player player) ? Skins.fromPlayer(player) : null;
        String donor = Skins.donorFor(sender);
        if (directSkin != null) {
            Skins.remember(donor, directSkin);   // 在线档案拿到的皮肤落盘，重启召回也能用
            spawnOnRegionThread(sender, botName, key, spawnTarget, donor, directSkin, owner, creatorName, "spawn");
            return;
        }
        if (donor == null) {
            spawnOnRegionThread(sender, botName, key, spawnTarget, null, null, owner, creatorName, "spawn");
            return;
        }
        Property cached = Skins.cached(donor);
        if (cached != null) {
            spawnOnRegionThread(sender, botName, key, spawnTarget, donor, cached, owner, creatorName, "spawn");
            return;
        }
        Log.debug("皮肤没缓存 → 先用默认皮肤立刻生成 " + botName + "，稍后异步补皮肤：" + donor);
        spawnOnRegionThread(sender, botName, key, spawnTarget, donor, null, owner, creatorName, "spawn");
    }

    /** 名额检查与占用放在同一锁内。只有实际在生成或在线的假人才占用名额。 */
    private String reserveSpawn(Config cfg, String key, UUID owner) {
        synchronized (byKey) {
            if (byKey.containsKey(key) || spawning.containsKey(key) || removing.contains(key)
                    || (cfg.persistEnabled && botStore.contains(key))) {
                return "§7该假人已存在或正在处理，请稍候";
            }
            if (cfg.perPlayer > 0 && !CONSOLE_OWNER.equals(owner)
                    && Collections.frequency(ownerByKey.values(), owner)
                    + Collections.frequency(spawning.values(), owner) >= cfg.perPlayer) {
                return "§c你的假人数量已达上限 " + cfg.perPlayer + "（含待召回的假人）";
            }
            if (cfg.maxTotal > 0 && byKey.size() + spawning.size() >= cfg.maxTotal) {
                return "§c全服假人已达上限 " + cfg.maxTotal;
            }
            spawning.put(key, owner);
            return null;
        }
    }

    /** 重启召回 / 看门狗重建 / 跨维度重建：用已知的名字与归属，直接生成（没有回执）。 */
    void spawnExisting(String botName, UUID ownerUuid, String ownerName, Location target, String why) {
        String key = Names.key(botName);
        UUID owner = ownerUuid == null ? CONSOLE_OWNER : ownerUuid;
        synchronized (byKey) {
            if (byKey.containsKey(key) || spawning.putIfAbsent(key, owner) != null) {
                Log.debug("重建 " + botName + " 跳过：已存在或正在处理");
                return;
            }
        }
        spawnReserved(botName, owner, ownerName, target, why);
    }

    private void spawnReserved(String botName, UUID ownerUuid, String ownerName, Location target, String why) {
        String key = Names.key(botName);
        if (Bukkit.getPlayerExact(botName) != null) {
            spawning.remove(key);
            Log.debug("重建 " + botName + " 跳过：已有同名玩家在线");
            return;
        }
        String donor = Config.current().skinEnabled ? ownerName : null;
        if (donor == null) {
            spawnOnRegionThread(null, botName, key, target, null, null, ownerUuid, ownerName, why);
            return;
        }
        // 同上：有缓存就用缓存，没有就先用默认皮肤重建，皮肤异步补 —— 重启召回/跨维度不被网络拖住
        spawnOnRegionThread(null, botName, key, target, donor, Skins.cached(donor), ownerUuid, ownerName, why);
    }

    private boolean checkTarget(Location target) {
        if (target == null || target.getWorld() == null) {
            return false;
        }
        return Math.abs(target.getX()) <= 3.0E7D && Math.abs(target.getZ()) <= 3.0E7D
                && target.getY() >= -2048.0D && target.getY() <= 4096.0D;
    }

    /** 跳到目标区块所属的区域线程（Canvas 硬约束 1）。 */
    private void spawnOnRegionThread(CommandSender sender, String botName, String key, Location target,
                                     String donor, Property skin, UUID ownerUuid, String ownerName, String why) {
        try {
            Bukkit.getRegionScheduler().runDelayed(plugin, target,
                    task -> doSpawn(sender, botName, key, target, donor, skin, ownerUuid, ownerName, why), 1L);
        } catch (RuntimeException ex) {
            spawning.remove(key);
            Log.stack("无法调度假人生成：" + botName, ex);
            if (sender != null) {
                reply(sender, Config.current().messagePrefix + "§c生成任务调度失败，请稍后重试");
            }
        }
    }

    private void doSpawn(CommandSender sender, String botName, String key, Location target,
                         String donor, Property skin, UUID ownerUuid, String ownerName, String why) {
        Config cfg = Config.current();
        FakePlayer fake = null;
        boolean registered = false;
        ProblemReporter.ScopedCollector reporter = null;
        ValueInput savedData = null;
        try {
            MinecraftServer server = server();
            ServerLevel level = ((CraftWorld) target.getWorld()).getHandle();

            UUID uuid = UUIDUtil.createOfflinePlayerUUID(botName);
            // ⚠️ 必须自己给一份**可变**的 PropertyMap：new GameProfile(uuid, name) 用的是
            //    PropertyMap.EMPTY（ImmutableMultimap），往里 put 皮肤会抛 UnsupportedOperationException
            PropertyMap properties = new PropertyMap(HashMultimap.create());
            GameProfile profile = new GameProfile(uuid, botName, properties);
            Skins.apply(profile, skin);
            ClientInformation clientInformation = withAllSkinParts(ClientInformation.createDefault());

            fake = new FakePlayer(this, server, level, profile, clientInformation);

            // ⚠️⚠️ 26.3 的「读玩家存档（背包/经验/末影箱/血量…）」**不在 placeNewPlayer 里**！
            //   原版是在网络登录的配置阶段做的：PrepareSpawnTask$Ready.spawn →
            //     PlayerList.loadPlayerData(nameAndId)
            //       → TagValueInput.create(ProblemReporter, server.registryAccess(), tag)
            //       → player.load(input) → placeNewPlayer(...)
            //       → player.loadAndSpawnEnderPearls(input) / loadAndSpawnParentVehicle(input)
            //   假人不走登录流程，所以这一整段要自己补 —— **不补的话每次 /bot kill 再 spawn、
            //   每次重启召回，假人都是空背包**（2026-10-09 用户实测报的 bug）。
            //   注意顺序：load() 会把坐标也恢复成存档里的旧坐标，所以必须在它**之后**再写目标坐标。
            try {
                Optional<CompoundTag> saved = server.getPlayerList().loadPlayerData(fake.nameAndId());
                if (saved.isPresent()) {
                    reporter = new ProblemReporter.ScopedCollector(fake.problemPath(), SLF4J);
                    savedData = TagValueInput.create(reporter, server.registryAccess(), saved.get());
                    fake.load(savedData);
                    fake.setLevel(level);     // 存档里可能记着别的维度 → 强制回目标维度
                    Log.debug("假人 " + botName + " 读到了存档数据（背包/经验/末影箱会延续）");
                }
            } catch (Throwable t) {
                // 未入列就退出，不让空背包在下一次玩家存档时覆盖原有物品。
                Log.stack("读取假人存档数据失败，已取消本次生成：" + botName, t);
                if (sender != null) {
                    reply(sender, cfg.messagePrefix + "§c读取假人存档失败，已取消生成，请检查服务端日志");
                }
                return;
            }

            // ⚠️ 入列**之前**必须先把坐标写好（见 FakePlayer#positionBeforePlacement）：
            //    placeNewPlayer 会用"实体当前的 chunk"校验区域线程归属，而实体默认在 (0,0,0)
            //    → chunk [0,0] ≠ 目标区块 → 远离出生点处必然
            //    "Cannot add entity off-main thread … chunk_pos=[0, 0]"（2026-10-09 生产事故根因）。
            //    放在 load 之后：既修区域校验，又把存档里的旧坐标覆盖成这次要生成的位置。
            fake.positionBeforePlacement(target.getX(), target.getY(), target.getZ(),
                    target.getYaw(), target.getPitch());

            boolean placed;
            try {
                server.getPlayerList().placeNewPlayer(new FakeConnection(PacketFlow.SERVERBOUND), fake,
                        CommonListenerCookie.createInitial(profile, false));
                placed = true;
            } catch (Throwable t) {
                placed = false;
                Log.stack("placeNewPlayer 失败：" + botName, t);
                // 实测：它会「先入列再抛异常」→ 不回滚就是幽灵玩家（硬约束 2）
                try {
                    server.getPlayerList().remove(fake);
                } catch (Throwable rollbackError) {
                    Log.stack("placeNewPlayer 失败后的回滚也失败了：" + botName, rollbackError);
                }
            }
            if (!placed) {
                if (sender != null) {
                    reply(sender, cfg.messagePrefix + "§c生成失败：服务端拒绝入列（详见服务端日志）");
                }
                return;
            }

            // 入列后补两条（照抄 Ready.spawn 的最后一步）：末影珍珠 / 骑着的载具
            if (savedData != null) {
                try {
                    fake.loadAndSpawnEnderPearls(savedData);
                    fake.loadAndSpawnParentVehicle(savedData);
                } catch (Throwable t) {
                    Log.debug("恢复末影珍珠/载具失败（不影响生成）：" + t);
                }
            }

            fake.prepareSpawn(target.getX(), target.getY(), target.getZ(), target.getYaw(), target.getPitch());

            if (skin != null) {
                Skins.applyViaBukkit(fake.getBukkitEntity(), uuid, botName, skin);
            } else if (donor != null) {
                // 皮肤没缓存（离线服第一次）→ 生成已经完成了，这里再异步去取，
                // 取到了在**假人自己的区域线程**上补一次档案（会顺带给客户端发玩家信息更新）。
                // ⚠️ 绝不能在这之前 resolve 并等待 —— 那会让 /bot spawn 卡到 skin.timeout-ms。
                scheduleLateSkin(fake, uuid, botName, donor);
            }

            register(key, fake, ownerUuid, ownerName);
            registered = true;
            markChunkLoadNotice(fake);

            Audit.log(why == null ? "spawn" : why, ownerName, botName, target);
            Log.info("已生成假人：" + fake.describe() + " 创建者=" + ownerName
                    + (donor == null ? " 皮肤=默认" : " 皮肤来自=" + donor));
            persistNow();

            if (sender != null) {
                reply(sender, cfg.messagePrefix + "§a已生成假人 §f" + botName + "§a（"
                        + target.getWorld().getName() + " "
                        + String.format("%.1f/%.1f/%.1f", target.getX(), target.getY(), target.getZ())
                        + "，生存"
                        + (donor == null ? "" : "，皮肤=" + donor)
                        + "，" + chunkLoadText(cfg) + "）");
            }
        } catch (Throwable t) {
            Log.stack("生成假人时发生未预期异常：" + botName, t);
            if (fake != null) {
                try {
                    fake.removeNow("spawn failed");
                } catch (Throwable ignored) {
                    // 已经回滚过就算了
                } finally {
                    forget(key, fake, !"spawn".equals(why));
                }
            }
            if (sender != null) {
                reply(sender, cfg.messagePrefix + "§c生成失败，详见服务端日志");
            }
        } finally {
            if (reporter != null) {
                try {
                    reporter.close();
                } catch (Throwable ignored) {
                    // 只是问题上报器，关不掉无所谓
                }
            }
            if (!registered) {
                spawning.remove(key);
            }
        }
    }

    /** 先把待生成的名额移交给在线实例，再允许其他区域处理新请求。 */
    private void register(String key, FakePlayer fake, UUID ownerUuid, String ownerName) {
        synchronized (byKey) {
            byKey.put(key, fake);
            ownerByKey.put(key, ownerUuid == null ? CONSOLE_OWNER : ownerUuid);
            ownerNameByKey.put(key, ownerName == null ? "console" : ownerName);
            rememberPosition(key, fake);
            spawning.remove(key);
        }
    }

    /**
     * 生成之后才把皮肤补上（离线服第一次）：异步取 → 取到了回**假人自己的区域线程**写档案。
     * 这样 {@code /bot spawn} 一点网络延迟都不吃。
     */
    private void scheduleLateSkin(FakePlayer fake, UUID uuid, String botName, String donor) {
        Skins.resolve(donor, textures -> {
            if (textures == null) {
                return;
            }
            onBotThread(fake, () -> {
                if (fake.isRemoved()) {
                    return;
                }
                Skins.applyViaBukkit(fake.getBukkitEntity(), uuid, botName, textures);
                Log.info("假人 " + botName + " 的皮肤已补上（异步，不影响生成速度）");
            }, "补皮肤");
        });
    }

    /** 全开"皮肤部件"（0x7f）：否则假人只剩基础层，看起来是"平的"。 */    private static ClientInformation withAllSkinParts(ClientInformation base) {
        try {
            return new ClientInformation(base.language(), base.viewDistance(), base.chatVisibility(),
                    base.chatColors(), 0x7F, base.mainHand(), base.textFilteringEnabled(),
                    base.allowsListing(), base.particleStatus());
        } catch (Throwable t) {
            Log.debug("构造带皮肤部件的 ClientInformation 失败，沿用默认（假人会是平的）：" + t);
            return base;
        }
    }

    // ================================================================ 移除

    void requestKillOwn(CommandSender sender) {
        Config cfg = Config.current();
        FakePlayer fake = findByOwner(ownerUuid(sender));
        if (fake == null) {
            reply(sender, cfg.messagePrefix + "§c你还没有假人（§f/bot spawn§c）");
            return;
        }
        kill(sender, fake);
    }

    void requestKillOf(CommandSender sender, String who) {
        Config cfg = Config.current();
        if (!sender.hasPermission(YinwuCommandPlayer.PERM_ADMIN)) {
            reply(sender, cfg.messagePrefix + "§c只能操作自己的假人");
            return;
        }
        FakePlayer fake = resolveCreator(who);
        if (fake == null) {
            reply(sender, cfg.messagePrefix + "§c找不到 " + who + " 的假人");
            return;
        }
        kill(sender, fake);
    }

    private void kill(CommandSender sender, FakePlayer fake) {
        Config cfg = Config.current();
        String key = Names.key(fake.fullName());
        if (!removing.add(key)) {
            reply(sender, cfg.messagePrefix + "§7" + fake.fullName() + " 正在移除中");
            return;
        }
        Audit.log("kill", senderName(sender), fake.fullName(), fake.bukkitLocation());
        scheduleRemove(fake, "被 " + senderName(sender) + " 移除");
        reply(sender, cfg.messagePrefix + "§a已移除假人 §f" + fake.fullName());
    }

    void onFakeDeath(FakePlayer fake) {
        Audit.log("die", ownerNameByKey.get(Names.key(fake.fullName())), fake.fullName(), fake.bukkitLocation());
        scheduleAutoRemove(fake, "死亡");
    }

    void onFakeKilled(FakePlayer fake) {
        Audit.log("kill", "system", fake.fullName(), fake.bukkitLocation());
        scheduleAutoRemove(fake, "被 kill");
    }

    private void scheduleAutoRemove(FakePlayer fake, String reason) {
        String key = Names.key(fake.fullName());
        if (removing.add(key)) {
            scheduleRemove(fake, reason);
        }
    }

    private void scheduleRemove(FakePlayer fake, String reason) {
        scheduleRemove(fake, reason, false);
    }

    private void scheduleRemove(FakePlayer fake, String reason, boolean rebuilding) {
        String key = Names.key(fake.fullName());
        // 0.8.0：假人要被拿掉了 → 先把正在看它背包的人请出去（在他们各自的区域线程上关界面），
        //        否则那边的菜单会指向一个已经没了的实体，而且 paused 标记也回收不掉。
        if (inventoryService != null) {
            inventoryService.closeAllFor(fake);
        }
        try {
            boolean accepted = fake.getBukkitEntity().getScheduler().execute(plugin, () -> {
                try {
                    fake.removeNow(reason);
                } finally {
                    forget(key, fake, rebuilding);
                }
            }, () -> forget(key, fake, rebuilding), 1L);
            if (!accepted) {
                forget(key, fake, rebuilding);
                Log.warn("假人 " + fake.fullName() + " 的移除任务未被接受（实体可能已回收），已清理记录");
            }
        } catch (Throwable t) {
            Log.stack("调度移除失败，直接尝试移除：" + fake.fullName(), t);
            try {
                fake.removeNow(reason);
            } finally {
                forget(key, fake, rebuilding);
            }
        }
    }

    /** 关服及换维度、换实例的临时移除都保留召回记录。迟到的旧回调不能删掉新实例。 */
    private void forget(String key, FakePlayer expected, boolean keepRecord) {
        synchronized (byKey) {
            if (byKey.get(key) != expected) {
                return;
            }
            byKey.remove(key);
            ownerByKey.remove(key);
            ownerNameByKey.remove(key);
            removing.remove(key);
            if (!keepRecord) {
                botStore.forget(key);
            }
        }
        if (!keepRecord) {
            persistNow();
        }
    }

    void killAll(String reason) {
        killAll(reason, false);
    }

    /**
     * 移除全部假人。
     *
     * @param immediate true = 关服路径。关闭时 Folia 的区域调度器已经停了，
     *                  {@link #scheduleRemove} 排的任务永远不会执行，假人就会留在玩家列表里，
     *                  Folia 的 "Removing players" 会一直等到 20 秒超时才继续 —— 所以这里直接在
     *                  调用线程上移除（假断线失败时 removeNow 内部会回退到 playerList.remove）。
     */
    void killAll(String reason, boolean immediate) {
        for (FakePlayer fake : snapshot()) {
            String key = Names.key(fake.fullName());
            if (!removing.add(key)) {
                continue;
            }
            if (immediate) {
                try {
                    fake.removeNow(reason);
                } catch (Throwable t) {
                    Log.stack("关服移除假人失败：" + fake.fullName(), t);
                } finally {
                    forget(key, fake, true);   // 保留召回记录，重启后假人还能回来
                }
            } else {
                scheduleRemove(fake, reason);
            }
        }
    }

    // ================================================================ 传送（P1）

    /** {@code /bot tp <x> <y> <z> [in <世界>]}：仅管理员；作用于**自己的**假人。 */
    void requestTeleport(CommandSender sender, Location target) {
        Config cfg = Config.current();
        if (!sender.hasPermission(YinwuCommandPlayer.PERM_ADMIN)) {
            reply(sender, cfg.messagePrefix + "§c你没有权限使用 /bot tp");
            return;
        }
        if (!checkTarget(target)) {
            reply(sender, cfg.messagePrefix + "§c坐标超出世界范围或世界不存在");
            return;
        }
        FakePlayer fake = findByOwner(ownerUuid(sender));
        if (fake == null) {
            reply(sender, cfg.messagePrefix + "§c你还没有假人（§f/bot spawn§c）");
            return;
        }
        moveBot(fake, target, "tp", senderName(sender));
        reply(sender, cfg.messagePrefix + "§a正在把 §f" + fake.fullName() + "§a 传到 "
                + target.getWorld().getName() + " " + String.format("%.1f/%.1f/%.1f", target.getX(), target.getY(), target.getZ()));
    }

    /** 跨维度统一入口：同世界用 teleportAsync；换世界就"移除 + 目标维度重建"。 */
    private void moveBot(FakePlayer fake, Location target, String why, String who) {
        String key = Names.key(fake.fullName());
        String botName = fake.fullName();
        UUID ownerUuid = ownerByKey.get(key);
        String ownerName = ownerNameByKey.get(key);

        Audit.log(why, who, botName, target);
        if (fake.level().getWorld() == target.getWorld()) {
            // 同世界：teleportAsync —— ⚠️ 必须回到**假人自己的区域线程**上调用，
            // 从全局区域线程调会 NPE（ServerLevel.getCurrentWorldData() is null），与 placeNewPlayer 同一个坑。
            try {
                boolean accepted = fake.getBukkitEntity().getScheduler().execute(plugin, () ->
                        fake.getBukkitEntity().teleportAsync(target).thenAccept(ok -> {
                            if (!ok) {
                                Log.warn("假人 " + botName + " 的传送被拒绝（可能被插件取消）");
                            }
                        }), null, 1L);
                if (!accepted) {
                    Log.warn("假人 " + botName + " 的传送任务未被接受（实体可能已回收）");
                }
            } catch (Throwable t) {
                Log.stack("调度假人传送失败：" + botName, t);
            }
            return;
        }

        Log.info("假人 " + botName + " 跨维度：" + fake.level().dimension().identifier()
                + " → " + target.getWorld().getName());
        synchronized (byKey) {
            if (byKey.get(key) != fake || !removing.add(key)) {
                return;
            }
            // 目标世界的生成任务可能跨越存盘或停服。先记录落点，阻止旧实例的采样覆盖它。
            botStore.remember(new BotStore.Entry(botName, ownerName,
                    ownerUuid == null ? "" : ownerUuid.toString(), target.getWorld().getKey().toString(),
                    target.getX(), target.getY(), target.getZ(), target.getYaw(), target.getPitch()));
        }
        persistNow();
        scheduleRemove(fake, "跨维度前往 " + target.getWorld().getName(), true);
        Bukkit.getGlobalRegionScheduler().runDelayed(plugin, task ->
                spawnExisting(botName, ownerUuid, ownerName, target, "dimension"), 20L);
    }

    /** 传送门/末地门等原版路径算好了落点后回调到这里（在假人自己的区域线程上）。 */
    void scheduleDimensionMove(FakePlayer fake, TeleportTransition transition) {
        Location target = new Location(transition.newLevel().getWorld(),
                transition.position().x, transition.position().y, transition.position().z,
                transition.yRot(), transition.xRot());
        moveBot(fake, target, "dimension", ownerNameByKey.get(Names.key(fake.fullName())));
    }

    /** 跟随跟丢/卡死时把它传过去：延迟 1 tick，避免在它自己的 tick() 里把自己移除掉。 */
    void scheduleFollowTeleport(FakePlayer fake, Location target) {
        Location dest = target.clone();
        Bukkit.getGlobalRegionScheduler().runDelayed(plugin, task -> {
            String key = Names.key(fake.fullName());
            if (!byKey.containsKey(key)) {
                return;   // 已经被移除了，别再折腾
            }
            moveBot(fake, dest, "follow-tp", ownerNameByKey.getOrDefault(key, "system"));
        }, 1L);
    }

    // ================================================================ 看门狗（P1）

    /**
     * 防止假人被 vanilla / 别的插件"换成普通 ServerPlayer"（跨维度、respawan 等路径）。
     * 每 40 tick 扫一遍：实例不是 {@link FakePlayer} 就换回来（同名同 UUID → 背包/经验延续）。
     */
    void watchdogTick() {
        if (byKey.isEmpty()) {
            return;
        }
        for (FakePlayer fake : snapshot()) {
            String key = Names.key(fake.fullName());
            String name = fake.fullName();
            Player online = Bukkit.getPlayerExact(name);
            if (online == null) {
                Log.debug("看门狗：假人 " + name + " 已不在玩家列表，清理记录");
                if (!removing.contains(key)) {
                    forget(key, fake, false);
                }
                continue;
            }
            ServerPlayer nms;
            try {
                nms = ((CraftPlayer) online).getHandle();
            } catch (Throwable t) {
                continue;
            }
            if (nms instanceof FakePlayer) {
                continue;
            }
            Log.warn("看门狗：假人 " + name + " 的实例被换成了 " + nms.getClass().getSimpleName() + "，正在换回我们的假人");
            refake(key, fake, nms);
        }
    }

    private void refake(String key, FakePlayer previous, ServerPlayer plain) {
        String name = plain.getGameProfile().name();
        UUID ownerUuid = ownerByKey.get(key);
        String ownerName = ownerNameByKey.get(key);
        Location loc = new Location(plain.level().getWorld(), plain.getX(), plain.getY(), plain.getZ(),
                plain.getYRot(), plain.getXRot());
        Audit.log("refake", ownerName, name, loc);
        if (inventoryService != null) {
            inventoryService.closeAllForName(name);   // 换实例前先把背包界面收掉
        }
        try {
            plain.getBukkitEntity().getScheduler().execute(plugin, () -> {
                try {
                    plain.connection.onDisconnect(new DisconnectionDetails(Component.literal("refake")));
                } catch (Throwable t) {
                    Log.stack("看门狗移除被替换的假人失败：" + name, t);
                } finally {
                    forget(key, previous, true);
                }
            }, () -> forget(key, previous, true), 1L);
        } catch (Throwable t) {
            Log.stack("看门狗调度移除失败：" + name, t);
            forget(key, previous, true);
        }
        Bukkit.getRegionScheduler().runDelayed(plugin, loc, task ->
                spawnExisting(name, ownerUuid, ownerName, loc, "refake"), 20L);
    }

    // ================================================================ 持久化（P1）

    /** 在假人自己的区域线程采样。全局定时器与磁盘线程只接触不可变数据。 */
    private void rememberPosition(String key, FakePlayer fake) {
        UUID owner = ownerByKey.get(key);
        botStore.remember(new BotStore.Entry(fake.fullName(), ownerNameByKey.getOrDefault(key, "console"),
                owner == null ? "" : owner.toString(), fake.level().dimension().identifier().toString(),
                fake.getX(), fake.getY(), fake.getZ(), fake.getYRot(), fake.getXRot()));
    }

    void trackPosition(FakePlayer fake) {
        String key = Names.key(fake.fullName());
        synchronized (byKey) {
            if (byKey.get(key) == fake && !removing.contains(key)) {
                rememberPosition(key, fake);
            }
        }
    }

    void persistNow() {
        if (Config.current().persistEnabled) {
            botStore.saveAsync();
        }
    }

    void finishPersistence() {
        botStore.close(Config.current().persistEnabled);
    }

    /** 启动后延迟召回（世界都已加载；放在下一 tick 起跳，避免与其它插件抢启动阶段）。 */
    void recallPersisted() {
        Config cfg = Config.current();
        if (!cfg.persistEnabled) {
            Log.info("重启召回已关闭（persist.enabled=false）");
            return;
        }
        List<BotStore.Entry> entries = new ArrayList<>();
        synchronized (byKey) {
            for (BotStore.Entry entry : botStore.entries()) {
                UUID owner = parseUuid(entry.creatorUuid());
                String key = Names.key(entry.name());
                if (!byKey.containsKey(key) && spawning.putIfAbsent(key, owner == null ? CONSOLE_OWNER : owner) == null) {
                    entries.add(entry);
                }
            }
        }
        if (entries.isEmpty()) {
            return;
        }
        Log.info("重启召回：读取到 " + entries.size() + " 个假人，将在 " + cfg.persistDelaySeconds + " 秒后召回");
        Bukkit.getGlobalRegionScheduler().runDelayed(plugin, task -> {
            for (BotStore.Entry entry : entries) {
                String key = Names.key(entry.name());
                if (!Config.current().persistEnabled) {
                    spawning.remove(key);
                    continue;
                }
                try {
                    World world = worldByKey(entry.dimension());
                    if (world == null) {
                        spawning.remove(key);
                        Log.warn("重启召回暂时跳过 " + entry.name() + "：找不到世界 " + entry.dimension() + "，保留召回记录");
                        continue;
                    }
                    spawnReserved(entry.name(), spawning.get(key), entry.creator(),
                            new Location(world, entry.x(), entry.y(), entry.z(), entry.yaw(), entry.pitch()), "recall");
                } catch (RuntimeException ex) {
                    spawning.remove(key);
                    Log.stack("召回失败，保留召回记录：" + entry.name(), ex);
                }
            }
        }, Math.max(1L, cfg.persistDelaySeconds * 20L));
    }

    private static World worldByKey(String dimension) {
        for (World world : Bukkit.getWorlds()) {
            if (world.getKey().toString().equalsIgnoreCase(dimension)) {
                return world;
            }
        }
        return null;
    }

    private static UUID parseUuid(String raw) {
        try {
            return (raw == null || raw.isEmpty()) ? null : UUID.fromString(raw);
        } catch (Throwable t) {
            return null;
        }
    }

    // ================================================================ 操作（P2，仅管理员）

    /** 移动/视角类命令：只有管理员能用，且作用于**自己的**假人（与 /bot tp 一致）。 */
    private FakePlayer requireOwnBot(CommandSender sender) {
        if (!sender.hasPermission(YinwuCommandPlayer.PERM_ADMIN)) {
            reply(sender, Config.current().messagePrefix + "§c你没有权限操作假人的移动/视角（仅管理员）");
            return null;
        }
        FakePlayer fake = findByOwner(ownerUuid(sender));
        if (fake == null) {
            reply(sender, Config.current().messagePrefix + "§c你还没有假人（§f/bot spawn§c）");
        }
        return fake;
    }

    /** 在假人自己的区域线程上改实体（视角/骑乘这类 `setXxx` 必须落在拥有它的区域线程）。 */
    private void onBotThread(FakePlayer fake, Runnable action, String what) {
        try {
            boolean accepted = fake.getBukkitEntity().getScheduler().execute(plugin, () -> {
                try {
                    action.run();
                } catch (Throwable t) {
                    Log.stack("假人 " + fake.fullName() + " 的" + what + "执行失败", t);
                }
            }, null, 1L);
            if (!accepted) {
                Log.warn("假人 " + fake.fullName() + " 的" + what + "任务未被接受（实体可能已回收）");
            }
        } catch (Throwable t) {
            Log.stack("调度假人" + what + "失败", t);
        }
    }

    void move(CommandSender sender, String direction) {
        FakePlayer fake = requireOwnBot(sender);
        if (fake == null) {
            return;
        }
        fake.control().move(direction);
        reply(sender, Config.current().messagePrefix + "§a" + fake.fullName() + " §f" + fake.control().describe());
    }

    /** {@code /bot stop}：停掉该假人的**所有**动作（移动/跟随/潜行/疾跑/跳跃 + P3 的 use/attack/…）。 */
    void stop(CommandSender sender) {
        FakePlayer fake = requireOwnBot(sender);
        if (fake == null) {
            return;
        }
        onBotThread(fake, () -> stopAllOnBotThread(fake), "停止所有动作");
        reply(sender, Config.current().messagePrefix + "§a" + fake.fullName()
                + " §f已停止所有动作（移动/跟随/潜行/疾跑/跳跃/使用/攻击）");
    }

    /**
     * P3：{@code /bot use|attack|drop|dropStack|swapHands [once|continuous|interval <ticks>]}。
     *
     * <p>权限：默认**所有人可用**（`yinwu.commandplayer.use`）；`actions.require-admin: true` 时仅管理员。
     */
    void action(CommandSender sender, BotActionPack.Type type, String mode, int interval) {
        action(sender, type, mode, interval, -1);
    }

    /** 同上，可指定 drop/dropStack 的槽位（-2=all、-1=当前选中、40=副手、其它=槽位号）。 */
    void action(CommandSender sender, BotActionPack.Type type, String mode, int interval, int slot) {
        Config cfg = Config.current();
        if (cfg.actionsRequireAdmin && !sender.hasPermission(YinwuCommandPlayer.PERM_ADMIN)) {
            reply(sender, cfg.messagePrefix + "§c动作命令当前仅管理员可用（config: actions.require-admin）");
            return;
        }
        FakePlayer fake = findByOwner(ownerUuid(sender));
        if (fake == null) {
            reply(sender, cfg.messagePrefix + "§c你还没有假人（§f/bot spawn§c）");
            return;
        }
        onBotThread(fake, () -> fake.actions().start(type, mode, interval, slot), "动作 " + type.command);
        String shown = (mode == null || mode.equals("once")) ? "once"
                : (mode.equals("interval") ? "interval " + interval : mode);
        Audit.log("action:" + type.command + "/" + shown, senderName(sender), fake.fullName(), fake.bukkitLocation());
        reply(sender, cfg.messagePrefix + "§a" + fake.fullName() + " §f开始 §e" + type.command + " §f（" + shown + "）");
    }

    void toggleSneak(CommandSender sender, boolean value) {
        FakePlayer fake = requireOwnBot(sender);
        if (fake == null) {
            return;
        }
        fake.control().setSneak(value);
        reply(sender, Config.current().messagePrefix + "§a" + fake.fullName()
                + (value ? " §f开始潜行" : " §f不再潜行"));
    }

    void toggleSprint(CommandSender sender, boolean value) {
        FakePlayer fake = requireOwnBot(sender);
        if (fake == null) {
            return;
        }
        fake.control().setSprint(value);
        reply(sender, Config.current().messagePrefix + "§a" + fake.fullName()
                + (value ? " §f开始疾跑" : " §f不再疾跑"));
    }

    void jump(CommandSender sender) {
        FakePlayer fake = requireOwnBot(sender);
        if (fake == null) {
            return;
        }
        fake.control().jumpOnce();
        reply(sender, Config.current().messagePrefix + "§a让 " + fake.fullName() + " §f跳了一下");
    }

    void look(CommandSender sender, float yaw, float pitch) {
        FakePlayer fake = requireOwnBot(sender);
        if (fake == null) {
            return;
        }
        onBotThread(fake, () -> fake.control().look(fake, yaw, pitch), "转向");
        reply(sender, Config.current().messagePrefix + "§a" + fake.fullName()
                + String.format(" §f朝向 yaw=%.1f pitch=%.1f", yaw, pitch));
    }

    void lookAt(CommandSender sender, double x, double y, double z) {
        FakePlayer fake = requireOwnBot(sender);
        if (fake == null) {
            return;
        }
        onBotThread(fake, () -> fake.control().lookAt(fake, x, y, z), "看向坐标");
        reply(sender, Config.current().messagePrefix + "§a让 " + fake.fullName()
                + String.format(" §f看向 %.1f/%.1f/%.1f", x, y, z));
    }

    void turn(CommandSender sender, float deltaYaw) {
        FakePlayer fake = requireOwnBot(sender);
        if (fake == null) {
            return;
        }
        onBotThread(fake, () -> fake.control().turn(fake, deltaYaw), "转身");
        reply(sender, Config.current().messagePrefix + "§a" + fake.fullName()
                + String.format(" §f转身 %.0f°", deltaYaw));
    }

    void hotbar(CommandSender sender, int slot) {
        FakePlayer fake = requireOwnBot(sender);
        if (fake == null) {
            return;
        }
        onBotThread(fake, () -> {
            fake.getInventory().setSelectedSlot(slot - 1);   // 26.3：selected 字段已私有，用 setSelectedSlot
            var packet = new net.minecraft.network.protocol.game.ClientboundSetHeldSlotPacket(slot - 1);
            fake.level().getServer().getPlayerList().broadcastAll(packet, fake.level().dimension());
        }, "切换快捷栏");
        reply(sender, Config.current().messagePrefix + "§a" + fake.fullName() + " §f切到快捷栏 " + slot);
    }

    /** 骑上 4 格内最近的载具类实体（船/矿车/可骑生物）。 */
    void mount(CommandSender sender) {
        FakePlayer fake = requireOwnBot(sender);
        if (fake == null) {
            return;
        }
        final net.minecraft.world.entity.Entity[] found = new net.minecraft.world.entity.Entity[1];
        onBotThread(fake, () -> {
            double best = 16.0D;   // 4 格
            for (org.bukkit.entity.Entity entity : fake.getBukkitEntity().getNearbyEntities(4.0D, 4.0D, 4.0D)) {
                if (!isRideable(entity)) {
                    continue;
                }
                net.minecraft.world.entity.Entity handle = ((org.bukkit.craftbukkit.entity.CraftEntity) entity).getHandle();
                if (handle.isRemoved()) {
                    continue;
                }
                double distance = fake.getBukkitEntity().getLocation().distanceSquared(entity.getLocation());
                if (distance < best) {
                    best = distance;
                    found[0] = handle;
                }
            }
            if (found[0] != null) {
                fake.startRiding(found[0]);
            }
        }, "上载具");
        Bukkit.getGlobalRegionScheduler().runDelayed(plugin, task -> {
            if (found[0] == null) {
                reply(sender, Config.current().messagePrefix + "§c附近 4 格内没有可骑的东西（船/矿车/马…）");
            } else {
                reply(sender, Config.current().messagePrefix + "§a" + fake.fullName() + " §f骑上了 "
                        + found[0].getBukkitEntity().getType());
            }
        }, 3L);
    }

    private static boolean isRideable(org.bukkit.entity.Entity entity) {
        return entity instanceof org.bukkit.entity.Boat
                || entity instanceof org.bukkit.entity.Minecart
                || entity instanceof org.bukkit.entity.AbstractHorse
                || entity instanceof org.bukkit.entity.Pig
                || entity instanceof org.bukkit.entity.Strider
                || entity instanceof org.bukkit.entity.Camel;
    }

    void dismount(CommandSender sender) {
        FakePlayer fake = requireOwnBot(sender);
        if (fake == null) {
            return;
        }
        onBotThread(fake, () -> {
            if (fake.getVehicle() != null) {
                fake.stopRiding();
            }
        }, "下载具");
        reply(sender, Config.current().messagePrefix + "§a" + fake.fullName() + " §f下来了");
    }

    /** {@code /bot follow [stop]}：跟着创建者走（3 格内停，撞墙自动跳）。 */
    void follow(CommandSender sender, boolean stop) {
        FakePlayer fake = requireOwnBot(sender);
        if (fake == null) {
            return;
        }
        if (stop) {
            fake.control().stopMovement();
            reply(sender, Config.current().messagePrefix + "§a" + fake.fullName() + " §f停止跟随");
            return;
        }
        UUID target = ownerUuid(sender);
        if (CONSOLE_OWNER.equals(target)) {
            reply(sender, Config.current().messagePrefix + "§c控制台没有自己的身体可以跟随");
            return;
        }
        fake.control().follow(target);
        reply(sender, Config.current().messagePrefix + "§a" + fake.fullName() + " §f开始跟着你走（"
                + String.format("%.0f", Config.current().followDistance) + " 格，撞墙会跳）");
    }

    // ================================================================ 假人背包界面（0.8.0，GCA parity）

    /**
     * {@code /bot inv [创建者名]}：打开假人的背包（纯服务端，客户端不用装 mod）。
     * 不带参数 = 看自己的；带创建者名 = 管理员看别人的（与 {@code kill}/{@code status} 同一套口径）。
     */
    void requestOpenInventory(CommandSender sender, String who) {
        Config cfg = Config.current();
        if (!cfg.inventoryEnabled) {
            reply(sender, cfg.messagePrefix + "§c背包界面已被服务端关闭（config: inventory.enabled）");
            return;
        }
        if (!(sender instanceof Player viewer)) {
            reply(sender, cfg.messagePrefix + "§c控制台没有背包界面，请在游戏里用 /bot inv");
            return;
        }
        FakePlayer fake = resolveTarget(sender, who, "背包");
        if (fake == null) {
            return;
        }
        openInventoryFor(viewer, fake);
        // 成功打开不打聊天提示（用户要求）；失败/没权限那几条回执保留
    }

    /** 真正的打开入口（`/bot inv` 与"潜行右键假人"共用）。 */
    void openInventoryFor(Player viewer, FakePlayer fake) {
        if (inventoryService == null) {
            reply(viewer, Config.current().messagePrefix + "§c背包界面服务不可用（插件没加载完？）");
            return;
        }
        inventoryService.open(viewer, fake);
    }

    /** 有几个查看者正开着这个假人的背包（自检/诊断用）。 */
    int openInventoryCount(FakePlayer fake) {
        return inventoryService == null ? 0 : inventoryService.openCount(fake);
    }

    /**
     * 假人背包 GUI 上的控制按钮（按钮集与 GCA 对齐：停止 / 快捷栏 1-9 / 间隔12gt攻击 / 一直左键 / 一直右键）。
     *
     * <p>⚠️ 按钮改的是**假人的动作状态**，而动作包只在**假人自己的区域线程**上跑、
     * 点击却发生在**查看者的区域线程**上 → 一律 {@link #onBotThread} 转发过去执行。
     */
    void onInventoryButton(FakePlayer bot, FakePlayerInventoryMenu.Btn btn) {
        switch (btn) {
            case STOP -> onBotThread(bot, () -> stopAllOnBotThread(bot), "GUI 停止所有动作");
            case ATTACK_12 -> onBotThread(bot,
                    () -> toggleActionOnBotThread(bot, BotActionPack.Type.ATTACK, "interval", 12), "GUI 间隔12攻击");
            case ATTACK_ON -> onBotThread(bot,
                    () -> toggleActionOnBotThread(bot, BotActionPack.Type.ATTACK, "continuous", 1), "GUI 一直左键");
            case USE_ON -> onBotThread(bot,
                    () -> toggleActionOnBotThread(bot, BotActionPack.Type.USE, "continuous", 1), "GUI 一直右键");
            default -> {
                if (btn.isHotbar()) {
                    onBotThread(bot, () -> selectHotbarOnBotThread(bot, btn.hotbar), "GUI 快捷栏 " + (btn.hotbar + 1));
                }
            }
        }
    }

    /** 按钮的开关语义：同类型同模式再点一下 = 关；否则 = 切到该模式（GCA 的按钮也是这样）。 */
    private void toggleActionOnBotThread(FakePlayer bot, BotActionPack.Type type, String mode, int interval) {
        String descriptor = switch (mode) {
            case "continuous" -> "continuous";
            case "interval" -> "interval " + interval;
            default -> "once";
        };
        BotActionPack actions = bot.actions();
        if (actions.activeType() == type && descriptor.equals(actions.activeMode())) {
            actions.stop(bot);
            Log.debug("GUI 关掉 " + bot.fullName() + " 的 " + type.command);
        } else {
            actions.start(type, mode, interval, -1);
            Log.debug("GUI 打开 " + bot.fullName() + " 的 " + type.command + "（" + descriptor + "）");
        }
    }

    /** 让假人手持第 slot0 格（0-8），并广播手持槽切换（与 /bot hotbar 同一条路）。 */
    private void selectHotbarOnBotThread(FakePlayer bot, int slot0) {
        bot.getInventory().setSelectedSlot(slot0);
        var packet = new net.minecraft.network.protocol.game.ClientboundSetHeldSlotPacket(slot0);
        bot.level().getServer().getPlayerList().broadcastAll(packet, bot.level().dimension());
    }

    /** 停掉假人的一切动作（GUI 的「停止所有动作」按钮，与 /bot stop 同一套动作）。 */
    private void stopAllOnBotThread(FakePlayer bot) {
        bot.control().stopAll();
        bot.actions().stop(bot);
        bot.setJumping(false);
        bot.setShiftKeyDown(false);
        bot.setSprinting(false);
        bot.releaseUsingItem();
    }

    // ================================================================ 末影箱（0.8.1，GCA：潜行 + 右键）

    /** {@code /bot echest [创建者名]}：打开假人的末影箱（口径与 /bot inv 一致）。 */
    void requestOpenEnderChest(CommandSender sender, String who) {
        Config cfg = Config.current();
        if (!cfg.inventoryEnabled || !cfg.inventoryEnderChest) {
            reply(sender, cfg.messagePrefix + "§c末影箱界面已被服务端关闭（config: inventory）");
            return;
        }
        if (!(sender instanceof Player viewer)) {
            reply(sender, cfg.messagePrefix + "§c控制台没有背包界面，请在游戏里用 /bot echest");
            return;
        }
        FakePlayer fake = resolveTarget(sender, who, "末影箱");
        if (fake == null) {
            return;
        }
        openEnderChestFor(viewer, fake);
        // 成功打开不打聊天提示（用户要求）
    }

    /** 真正的打开入口（`/bot echest` 与"潜行右键假人"共用）。 */
    void openEnderChestFor(Player viewer, FakePlayer fake) {
        if (inventoryService == null) {
            reply(viewer, Config.current().messagePrefix + "§c背包界面服务不可用（插件没加载完？）");
            return;
        }
        inventoryService.openEnderChest(viewer, fake);
    }

    /** `inv` / `echest` 共用：算出"要看哪个假人"（不带参数 = 自己的；带参数 = 管理员看别人的）。 */
    private FakePlayer resolveTarget(CommandSender sender, String who, String what) {
        Config cfg = Config.current();
        FakePlayer fake;
        if (who == null) {
            fake = findByOwner(ownerUuid(sender));
            if (fake == null) {
                reply(sender, cfg.messagePrefix + "§c你还没有假人（§f/bot spawn§c）");
                return null;
            }
        } else {
            if (!sender.hasPermission(YinwuCommandPlayer.PERM_ADMIN)) {
                reply(sender, cfg.messagePrefix + "§c只能看自己的假人" + what + "（管理别人的需要管理员权限）");
                return null;
            }
            fake = resolveCreator(who);
            if (fake == null) {
                reply(sender, cfg.messagePrefix + "§c找不到 " + who + " 的假人");
                return null;
            }
        }
        if (fake.isRemoved()) {
            reply(sender, cfg.messagePrefix + "§c" + fake.fullName() + " 已经不在了");
            return null;
        }
        return fake;
    }

    // ================================================================ 查询

    void sendList(CommandSender sender) {
        Config cfg = Config.current();
        boolean admin = sender.hasPermission(YinwuCommandPlayer.PERM_ADMIN);
        List<String> lines = new ArrayList<>();
        synchronized (byKey) {
            for (Map.Entry<String, FakePlayer> entry : byKey.entrySet()) {
                boolean mine = ownerUuid(sender).equals(ownerByKey.get(entry.getKey()));
                if (!admin && !mine) {
                    continue;
                }
                FakePlayer fake = entry.getValue();
                lines.add("§f" + fake.fullName() + " §7- " + fake.level().dimension().identifier()
                        + " " + String.format("%.0f/%.0f/%.0f", fake.getX(), fake.getY(), fake.getZ())
                        + " " + fake.gameType().getName()
                        + " §8区块票=" + (fake.chunkTicketHeld() ? "有" : "无")
                        + (admin ? " §8(" + ownerNameByKey.getOrDefault(entry.getKey(), "?") + ")" : ""));
            }
        }
        if (lines.isEmpty()) {
            reply(sender, cfg.messagePrefix + "§7当前没有" + (admin ? "" : "你的") + "假人");
            return;
        }
        reply(sender, cfg.messagePrefix + "§7假人 " + lines.size() + " 个：");
        for (String line : lines) {
            reply(sender, "  " + line);
        }
    }

    void sendStatus(CommandSender sender, String who) {
        Config cfg = Config.current();
        FakePlayer fake;
        if (who == null) {
            fake = findByOwner(ownerUuid(sender));
            if (fake == null) {
                reply(sender, cfg.messagePrefix + "§c你还没有假人（§f/bot spawn§c）");
                return;
            }
        } else {
            if (!sender.hasPermission(YinwuCommandPlayer.PERM_ADMIN)) {
                reply(sender, cfg.messagePrefix + "§c只能查看自己的假人");
                return;
            }
            fake = resolveCreator(who);
            if (fake == null) {
                reply(sender, cfg.messagePrefix + "§c找不到 " + who + " 的假人");
                return;
            }
        }
        String key = Names.key(fake.fullName());
        reply(sender, cfg.messagePrefix + "§f" + fake.describe());
        reply(sender, cfg.messagePrefix + "§7" + fake.control().describe() + "，" + fake.actions().describe());
        reply(sender, cfg.messagePrefix + "§7创建者=" + ownerNameByKey.getOrDefault(key, "?")
                + " 在Bukkit玩家列表=" + (Bukkit.getPlayerExact(fake.fullName()) != null)
                + " 在线玩家=" + Bukkit.getOnlinePlayers().size()
                + " 背包界面=" + (inventoryService == null ? 0 : inventoryService.openCount(fake)) + " 人"
                + " 持久化=" + Config.current().persistEnabled
                + " " + Skins.stats());
    }

    /** 先按"创建者名"找，再按"假人全名"或"去掉前缀的名字"找。 */
    FakePlayer resolveCreator(String who) {
        if (who == null || who.isEmpty()) {
            return null;
        }
        String wanted = who.toLowerCase(Locale.ROOT);
        synchronized (byKey) {
            for (Map.Entry<String, String> entry : ownerNameByKey.entrySet()) {
                if (entry.getValue() != null && entry.getValue().toLowerCase(Locale.ROOT).equals(wanted)) {
                    FakePlayer fake = byKey.get(entry.getKey());
                    if (fake != null) {
                        return fake;
                    }
                }
            }
        }
        FakePlayer byFull = byKey.get(Names.key(who));
        if (byFull != null) {
            return byFull;
        }
        return byKey.get(Names.key(Config.current().prefix + who));
    }

    /** 按**假人全名**找（自检/诊断用；不按创建者名解析）。 */
    FakePlayer resolveByFullName(String botName) {
        return botName == null ? null : byKey.get(Names.key(botName));
    }

    FakePlayer findByOwner(UUID owner) {
        synchronized (byKey) {
            for (Map.Entry<String, UUID> entry : ownerByKey.entrySet()) {
                if (owner.equals(entry.getValue())) {
                    return byKey.get(entry.getKey());
                }
            }
        }
        return null;
    }

    private boolean isNameTaken(String name) {
        String key = Names.key(name);
        return Bukkit.getPlayerExact(name) != null || byKey.containsKey(key)
                || (Config.current().persistEnabled && botStore.contains(key));
    }

    List<FakePlayer> snapshot() {
        synchronized (byKey) {
            return new ArrayList<>(byKey.values());
        }
    }

    List<String> names() {
        List<String> out = new ArrayList<>();
        for (FakePlayer fake : snapshot()) {
            out.add(fake.fullName());
        }
        return out;
    }

    List<String> ownerNames() {
        synchronized (ownerNameByKey) {
            return new ArrayList<>(ownerNameByKey.values());
        }
    }

    int size() {
        return byKey.size();
    }

    private void markChunkLoadNotice(FakePlayer fake) {
        if (Config.current().chunkLoading) {
            Log.debug("假人 " + fake.fullName() + " 区块票半径=" + Config.current().chunkRadius);
        }
    }

    /**
     * 生成回执里的区块加载说明 —— 只报半径（`chunk-loading.enabled: false` 时直说关了）。
     * 见配置 `chunk-loading.radius`（单位 = 区块：3 → 7×7，0 → 只保自己那一格）。
     */
    private static String chunkLoadText(Config cfg) {
        return cfg.chunkLoading ? "区块加载半径=" + cfg.chunkRadius : "区块加载=关";
    }

    // ================================================================ 工具

    static MinecraftServer server() {
        return ((CraftServer) Bukkit.getServer()).getServer();
    }

    void reply(CommandSender sender, String message) {
        Log.debug("回执 → " + senderName(sender) + "：" + message);
        if (sender instanceof Player player) {
            try {
                boolean accepted = player.getScheduler().execute(plugin, () -> player.sendMessage(message), null, 1L);
                if (accepted) {
                    return;
                }
            } catch (Throwable t) {
                Log.debug("回执调度失败，改为直接发送：" + t);
            }
        }
        sender.sendMessage(message);
    }

    private static UUID ownerUuid(CommandSender sender) {
        return (sender instanceof Player player) ? player.getUniqueId() : CONSOLE_OWNER;
    }

    private static String senderName(CommandSender sender) {
        return (sender instanceof Player player) ? player.getName() : "console";
    }
}
