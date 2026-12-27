package io.yinwu.commandplayer;

import com.destroystokyo.paper.profile.PlayerProfile;
import com.destroystokyo.paper.profile.ProfileProperty;
import com.mojang.authlib.GameProfile;
import com.mojang.authlib.properties.Property;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.net.URI;
import java.util.Properties;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 皮肤：**假人直接用召唤者自己的皮肤**（0.3.0 最终形态）。
 *
 * <p>为什么不能从召唤者的 GameProfile 直接拿：本服是 {@code online-mode=false}，
 * 玩家的档案是离线 UUID、**没有 textures 属性**。所以按召唤者的名字去 Mojang 取一次：
 * <ol>
 *   <li>名字 → UUID：{@code api.mojang.com/users/profiles/minecraft/<名字>}</li>
 *   <li>UUID → 带签名的 textures：{@code sessionserver.mojang.com/session/minecraft/profile/<uuid>?unsigned=false}</li>
 * </ol>
 * 两个端点可在 config 里换成镜像（正式服走的是 fallenbreath 的 session mirror）。
 *
 * <p>实测教训（别再用现成 API 取皮肤）：
 * <ul>
 *   <li>NMS 的 {@code ResolvableProfile.resolveProfile()} 只做"名字 → UUID"，**不含 textures**</li>
 *   <li>Paper 的 {@code PlayerProfile.complete()} 同样**不请求带签名的 textures**（canvas jar 里搜不到 {@code unsigned}）</li>
 * </ul>
 *
 * <p>解析**异步 + 超时 + 失败回退默认皮肤**，绝不影响假人生成；结果按名字缓存。
 */
final class Skins {

    private static final Pattern JSON_ID = Pattern.compile("\"id\"\\s*:\\s*\"([0-9a-fA-F]{32})\"");
    private static final Pattern JSON_VALUE = Pattern.compile("\"value\"\\s*:\\s*\"([^\"]+)\"");
    private static final Pattern JSON_SIGNATURE = Pattern.compile("\"signature\"\\s*:\\s*\"([^\"]+)\"");

    private static YinwuCommandPlayer plugin;
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    private static final Map<String, Property> CACHE = new ConcurrentHashMap<>();
    /** 永久失败（名字不存在/没有皮肤）：不再重试。 */
    private static final Set<String> FAILED = ConcurrentHashMap.newKeySet();
    /** 瞬时失败（超时/限速）后的冷却：到点前不再去请求，免得每次 spawn 都白等一轮。 */
    private static final Map<String, Long> RETRY_AFTER = new ConcurrentHashMap<>();
    /** 瞬时失败后的重试冷却（毫秒）。 */
    private static final long RETRY_COOLDOWN_MS = 60_000L;

    private Skins() {
    }

    /** 皮肤落盘缓存：重启后即使用户不在线、也没有外网，召回假人也能带真皮肤。 */
    private static File cacheFile;

    static void init(YinwuCommandPlayer owner) {
        plugin = owner;
        cacheFile = new File(owner.getDataFolder(), "skins.properties");
        loadCache();
    }

    /** 记下某个名字的皮肤（来自在线玩家档案或异步解析），并写盘。 */
    static void remember(String donorName, Property textures) {
        if (donorName == null || textures == null || textures.value() == null || textures.value().isEmpty()) {
            return;
        }
        Property previous = CACHE.put(donorName, textures);
        if (previous != null && previous.value().equals(textures.value())
                && java.util.Objects.equals(previous.signature(), textures.signature())) {
            return;   // 没变化就不写盘
        }
        saveCache();
    }

    private static synchronized void loadCache() {
        if (cacheFile == null || !cacheFile.isFile()) {
            return;
        }
        try (FileInputStream in = new FileInputStream(cacheFile)) {
            Properties properties = new Properties();
            properties.load(in);
            for (String name : properties.stringPropertyNames()) {
                String raw = properties.getProperty(name);
                int separator = raw.indexOf('|');
                String value = separator >= 0 ? raw.substring(0, separator) : raw;
                String signature = separator >= 0 ? raw.substring(separator + 1) : "";
                CACHE.put(name, (signature == null || signature.isEmpty())
                        ? new Property("textures", value)
                        : new Property("textures", value, signature));
            }
            Log.info("已加载皮肤缓存：" + CACHE.size() + " 个");
        } catch (Throwable t) {
            Log.stack("读取皮肤缓存失败（忽略，照常运行）", t);
        }
    }

    private static synchronized void saveCache() {
        if (cacheFile == null) {
            return;
        }
        try {
            File parent = cacheFile.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                return;
            }
            Properties properties = new Properties();
            CACHE.forEach((name, property) -> properties.setProperty(name,
                    property.value() + "|" + (property.signature() == null ? "" : property.signature())));
            try (FileOutputStream out = new FileOutputStream(cacheFile)) {
                properties.store(out, "YinwuCommandPlayer skin cache");
            }
        } catch (Throwable t) {
            Log.stack("保存皮肤缓存失败（忽略）", t);
        }
    }

    /**
     * 已经解析好的皮肤（**同步、零网络**）。
     *
     * <p>生成流程用它来决定"能不能立刻带着真皮肤生成"：
     * 命中就走老路（生成即正确皮肤），没命中就**先用默认皮肤立刻生成、皮肤到了再异步补**
     * —— 这是 {@code /bot spawn} 不再卡 4 秒的关键（用户实测报的延迟）。
     */
    static Property cached(String donorName) {
        return donorName == null ? null : CACHE.get(donorName);
    }

    /**
     * 该给这个召唤者用什么皮肤名（仅离线服需要：拿名字去 Mojang 现取）。
     *
     * @return 要解析皮肤的名字；{@code null} = 不解析（用默认皮肤）
     */
    static String donorFor(org.bukkit.command.CommandSender sender) {
        Config cfg = Config.current();
        if (!cfg.skinEnabled) {
            return null;
        }
        if (sender instanceof Player player) {
            return player.getName();
        }
        String consoleName = cfg.skinConsoleName;
        return (consoleName == null || consoleName.isEmpty()) ? null : consoleName;
    }

    /**
     * **正版验证（online-mode=true）的服务器专用捷径**：召唤者的 NMS 档案里已经带了
     * 登录时从 sessionserver 拿到并**验签过**的 textures 属性 —— 直接复制即可，
     * 不需要联网、不会失败、也不受镜像影响。
     *
     * <p>离线服上玩家档案是离线 UUID、没有 textures，这里会返回 null → 走 HTTP 现取。
     */
    static Property fromPlayer(Player player) {
        try {
            GameProfile profile = ((org.bukkit.craftbukkit.entity.CraftPlayer) player).getHandle().getGameProfile();
            for (Property property : profile.properties().get("textures")) {
                if (property != null && property.value() != null && !property.value().isEmpty()) {
                    return property;
                }
            }
        } catch (Throwable t) {
            Log.debug("读召唤者档案里的皮肤失败（将按名字现取）：" + t);
        }
        return null;
    }

    /**
     * 异步解析某个名字的皮肤。回调可能在任意线程执行；{@code null} = 失败/超时 → 用默认皮肤，
     * 调用方照常生成假人。
     */
    static void resolve(String donorName, Consumer<Property> callback) {
        if (donorName == null) {
            callback.accept(null);
            return;
        }
        Property cached = CACHE.get(donorName);
        if (cached != null) {
            callback.accept(cached);
            return;
        }
        if (FAILED.contains(donorName) || plugin == null) {
            callback.accept(null);
            return;
        }
        Long retryAfter = RETRY_AFTER.get(donorName);
        if (retryAfter != null && System.currentTimeMillis() < retryAfter) {
            Log.debug("皮肤解析冷却中（" + donorName + "），这次直接用默认皮肤");
            callback.accept(null);
            return;
        }

        long timeout = Math.max(500L, Config.current().skinTimeoutMs);
        CompletableFuture<Property> future = new CompletableFuture<>();
        try {
            plugin.getServer().getAsyncScheduler().runNow(plugin, task -> {
                try {
                    future.complete(fetchSignedTextures(donorName));
                } catch (PermanentFailure e) {
                    if (FAILED.add(donorName)) {
                        Log.info("皮肤不可用（将用默认皮肤）：" + donorName + " —— " + e.getMessage());
                    }
                    future.complete(null);
                } catch (Throwable t) {
                    // 瞬时失败（限速/网络）：不拉黑，但先冷静一会儿
                    RETRY_AFTER.put(donorName, System.currentTimeMillis() + RETRY_COOLDOWN_MS);
                    Log.debug("皮肤解析暂时失败（" + donorName + "）：" + t);
                    future.complete(null);
                }
            });
        } catch (Throwable t) {
            Log.stack("提交皮肤解析任务失败（将用默认皮肤）：" + donorName, t);
            callback.accept(null);
            return;
        }

        future.orTimeout(timeout, TimeUnit.MILLISECONDS).whenComplete((textures, error) -> {
            if (error != null) {
                RETRY_AFTER.put(donorName, System.currentTimeMillis() + RETRY_COOLDOWN_MS);
                Log.debug("皮肤解析超时（" + donorName + "）：" + error + "（" + (RETRY_COOLDOWN_MS / 1000) + " 秒内不重试）");
                callback.accept(null);
                return;
            }
            if (textures == null) {
                callback.accept(null);
                return;
            }
            remember(donorName, textures);
            RETRY_AFTER.remove(donorName);
            Log.debug("皮肤已解析：" + donorName + "（带签名=" + textures.hasSignature() + "）");
            callback.accept(textures);
        });
    }

    /** 永久失败：名字查不到 / 没有皮肤，不必重试。 */
    private static final class PermanentFailure extends Exception {
        PermanentFailure(String message) {
            super(message);
        }
    }

    /** 真正取皮肤（阻塞，只在异步线程调用）：名字 → UUID → sessionserver（unsigned=false）。 */
    private static Property fetchSignedTextures(String donorName) throws Exception {
        Config cfg = Config.current();
        long httpTimeout = Math.max(1000L, cfg.skinTimeoutMs);

        String nameJson = get(String.format(cfg.skinEndpointName, urlEncode(donorName)), httpTimeout);
        if (nameJson == null) {
            throw new PermanentFailure("按名字查不到这个正版账号（离线名/未拥有正版）");
        }
        Matcher idMatcher = JSON_ID.matcher(nameJson);
        if (!idMatcher.find()) {
            throw new PermanentFailure("名字查询返回里没有 id");
        }
        String uuid = idMatcher.group(1);

        String profileJson = get(String.format(cfg.skinEndpointProfile, uuid), httpTimeout);
        if (profileJson == null) {
            throw new PermanentFailure("profile 接口没返回内容");
        }
        Matcher valueMatcher = JSON_VALUE.matcher(profileJson);
        if (!valueMatcher.find()) {
            throw new PermanentFailure("这个账号没有 textures（未设置皮肤）");
        }
        String value = valueMatcher.group(1);
        Matcher signatureMatcher = JSON_SIGNATURE.matcher(profileJson);
        String signature = signatureMatcher.find() ? signatureMatcher.group(1) : null;
        if (signature == null || signature.isEmpty()) {
            return new Property("textures", value);
        }
        return new Property("textures", value, signature);
    }

    private static String get(String url, long timeoutMs) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofMillis(timeoutMs))
                .header("User-Agent", "YinwuCommandPlayer")
                .GET()
                .build();
        HttpResponse<String> response = HTTP.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        int status = response.statusCode();
        if (status == 200) {
            return response.body();
        }
        if (status == 204 || status == 404) {
            return null;   // 名字不存在
        }
        throw new IllegalStateException("HTTP " + status);
    }

    private static String urlEncode(String value) {
        return java.net.URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    /** 把解析到的皮肤写进假人的 GameProfile（⚠️ 必须传**可变** PropertyMap 构造出来的档案）。 */
    static void apply(GameProfile profile, Property textures) {
        if (textures == null) {
            return;
        }
        try {
            profile.properties().put("textures", textures);
        } catch (Throwable t) {
            // 常见于拿到的是不可变副本（PropertyMap.EMPTY）—— 交给 Player#setPlayerProfile 兜底
            Log.debug("直接写档案失败（改用 PlayerProfile 刷新）：" + t);
        }
    }

    /**
     * 再用 Paper 的 {@code Player#setPlayerProfile} 刷一次：直接作用在**实体真正持有的**档案上，
     * 并会给已看到它的客户端补发玩家信息更新（构造 ServerPlayer 时档案有可能被复制，
     * 只写我们手上那份可能不生效）。
     */
    static void applyViaBukkit(org.bukkit.entity.Player player, java.util.UUID uuid, String name, Property textures) {
        if (textures == null) {
            return;
        }
        try {
            PlayerProfile profile = Bukkit.createProfileExact(uuid, name);
            profile.setProperty(new ProfileProperty("textures", textures.value(), textures.signature()));
            player.setPlayerProfile(profile);
        } catch (Throwable t) {
            Log.stack("通过 PlayerProfile 刷新皮肤失败（可能只显示默认皮肤）", t);
        }
    }

    /** 诊断用。 */
    static String stats() {
        return "已缓存皮肤=" + CACHE.size() + " 拉黑=" + FAILED.size();
    }
}
