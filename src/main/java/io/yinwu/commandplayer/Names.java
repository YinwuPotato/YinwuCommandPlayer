package io.yinwu.commandplayer;

import java.util.Locale;

/**
 * 假人名字规则。
 *
 * <p><b>决策</b>：所有召唤出来的假人**名字前面自动加前缀**（默认 `bot_`），
 * 并且必须守住原版 **16 字符**上限 —— 也就是说玩家输入的短名最多 16 - 4 = 12 个字符。
 * 超长或不合法直接拒绝，不做截断（截断会导致名字冲突且难以排查）。
 */
final class Names {

    /** 原版玩家名上限（{@code SharedConstants.MAX_PLAYER_NAME_LENGTH} = 16）。 */
    static final int VANILLA_MAX_LENGTH = 16;

    private Names() {
    }

    /** 允许的字符：字母 / 数字 / 下划线（与 Carpet、原版玩家名习惯一致）。 */
    static boolean isLegal(String name) {
        if (name == null || name.isEmpty()) {
            return false;
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '_';
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    /** 短名 → 完整名：自动加前缀；已经带了前缀就不重复加。 */
    static String toFullName(String prefix, String input) {
        if (input == null || input.isEmpty()) {
            return input;
        }
        return input.startsWith(prefix) ? input : prefix + input;
    }

    /** 完整名 → 给玩家看的短名（去掉前缀）。 */
    static String toShortName(String prefix, String fullName) {
        if (fullName == null) {
            return null;
        }
        return fullName.startsWith(prefix) ? fullName.substring(prefix.length()) : fullName;
    }

    /** 查表用的规范化 key（大小写不敏感）。 */
    static String key(String name) {
        return name == null ? "" : name.toLowerCase(Locale.ROOT);
    }

    /**
     * 由**创建者名字**推出假人的名字：{@code bot_<创建者>}（0.3.0 起不再由玩家自己输名字）。
     *
     * <p>规则：
     * <ol>
     *   <li>总长超过上限（原版 16）时截断创建者那一段，保证名字合法</li>
     *   <li>名字已被占用时依次尝试 {@code _2}、{@code _3}…（截断 + 后缀也要守住长度）</li>
     * </ol>
     *
     * @param taken 判断某个名字是否已被占用（在线玩家 / 已有假人）
     * @return 可用的完整名；实在找不到返回 null
     */
    static String botNameFor(String creatorName, java.util.function.Predicate<String> taken) {
        String prefix = Config.current().prefix;
        int max = Math.min(Config.current().maxLength, VANILLA_MAX_LENGTH);
        String clean = (creatorName == null || creatorName.isEmpty()) ? "console" : creatorName;

        String base = prefix + truncate(clean, max - prefix.length());
        if (!taken.test(base)) {
            return base;
        }
        for (int i = 2; i <= 99; i++) {
            String suffix = "_" + i;
            String candidate = prefix + truncate(clean, max - prefix.length() - suffix.length()) + suffix;
            if (!taken.test(candidate)) {
                return candidate;
            }
        }
        return null;
    }

    private static String truncate(String value, int maxChars) {
        if (maxChars <= 0) {
            return "";
        }
        return value.length() <= maxChars ? value : value.substring(0, maxChars);
    }
}
