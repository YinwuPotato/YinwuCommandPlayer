# YinwuCommandPlayer · Canvas 假人管理

[下载 0.8.12 版](https://github.com/YinwuPotato/YinwuCommandPlayer/releases/latest) · [第三方许可](THIRD-PARTY.md)

把 Fabric Carpet mod 的**假人**功能移植成 **Canvas / Paper(Folia) 服务端插件**。
用 `/bot` 生成一个**真正的 `ServerPlayer`**：能挂机加载区块、有召唤者的皮肤、能走能跟随、能挖方块用物品、重启后自己回来。

- **当前版本**：`0.8.12` · **目标服务端**：Canvas 26.4.1（Mojang 映射）· **构建**：JDK 25 / `--release 21`
- **上游**：gnembon/fabric-carpet（MIT，见 `THIRD-PARTY.md`）
- **名字规则**：假人固定叫 `bot_<创建者名>`（如 `bot_Alex`），玩家不用输入名字；重名自动 `_2`

---

## 0.8.12 更新

- 延迟召回期间预留名字和名额。世界尚未加载、同名玩家在线或生成失败时，保留原有 `bots.yml` 记录，供下次启动重试。
- 每 20 tick 在假人所在区域采样位置。多次保存请求合并写入，停服时等待最后一次写入，跨维度重建时旧实例的回调不会删除替代实例。
- 加载玩家存档抛出异常时取消生成。名单解析失败时保留原文件并暂停写入，修复后重启即可重新载入。
- 适配 Canvas 26.4.1 的背包和末影箱槽位接口。

## 功能总览

| 模块 | 能做什么 |
|---|---|
| **生成 / 移除** | `/bot spawn` 原地生成（管理员可 `at`/`in <世界>`）、`/bot kill`、`/bot list`、`/bot status`、`/bot reload` 热重载 |
| **皮肤** | **直接用召唤者自己的皮肤**：正版服直接复制已验签的档案；离线服走 Mojang 带签名接口；失败就用默认皮肤（绝不影响生成） |
| **体型** | 假人 = **正常玩家的一半**（`spawn.scale: 0.5` → 高 0.9 格，能钻 1 格空间；模型和碰撞箱一起缩） |
| **挂机 / 区块加载** | 所在区块**加载 + tick**（熔炉/作物/刷怪照常），半径可配（`chunk-loading.radius`，默认 3 = 7×7） |
| **传送** | `/bot tp <x y z> [in <世界>]`（仅管理员）；跨维度走"移除 + 重建"，同 UUID ⇒ 背包/经验延续 |
| **走传送门** | 地狱门 / 末地门都能走（原版异步传送路径 + 看门狗兜底把身份换回来） |
| **移动 / 视角** | `move forward\|backward\|left\|right`、`look`、`turn`、`sneak`、`sprint`、`jump`、`hotbar`、`mount`、`dismount` |
| **跟随** | `/bot follow` 跟着你走（保持 3 格、撞墙跳、沿墙滑行、水里上浮、卡住脱困、**跟丢就传送**） |
| **动作** | `use` / `attack`（**真的挖方块**，手写状态机）/ `drop` / `dropStack` / `swapHands`，支持 `once\|continuous\|interval <ticks>` |
| **背包界面** | **右键假人** / `/bot inv` → 原版 9x6 容器（= GCA 的 `PlayerInventoryMenu`）：前 41 格是假人背包（快捷栏/主背包/护甲/副手，**和箱子一样随便拿放**），后 13 格是**点不动的控制按钮**（纯服务端，客户端不用装 mod） |
| **末影箱** | **潜行 + 右键假人** / `/bot echest` → 假人末影箱（= GCA 的 `openFakePlayerEnderChest`） |
| **GUI 控制按钮** | 背包界面里 13 个按钮（= GCA 的按钮集）：**停止所有动作 / 快捷栏 1-9 / 间隔 12 gt 攻击 / 一直左键（连续攻击）/ 一直右键（连续使用）**，图标与文案参考 GCA（关=结构空位+红字、开=屏障+绿字），点一下开、再点一下关 |
| **界面手感** | 打开界面**不发聊天提示**；右键/命令本来就在你自己的区域线程上，所以**就地打开（零排队）**，按钮状态只在变化时才重建 |
| **自动补货** | 手上一叠用完（空了）且有动作在跑时，自动从背包把同一种物品补到手上（= GCA 的 `fakePlayerAutoReplenishment`），连续放/挖方块不会因为手空了停住 |
| **一条停** | `/bot stop` 停掉该假人的**所有**动作（移动/跟随/潜行/疾跑/跳跃/使用/攻击） |
| **持久化** | 假人名单/位置写进 `bots.yml`，**服务器重启后自动召回** |
| **审计** | `bots.log` 记录 spawn / kill / tp / 跨维度 / 死亡 / 召回 / 换身份（谁、什么时间、哪个假人、在哪） |

**假人是真玩家**：`PlayerJoinEvent` 会触发、`Bukkit.getPlayerExact()` 找得到、**CoreProtect 等插件会按 `bot_<创建者名>` 记录它的操作**。

---

## 安装

1. 使用带 Mojang 映射的 Canvas 26.4.1。插件直接调用 NMS 构建 `ServerPlayer`，其他服务端版本需另行验证。
2. 停服后备份插件数据目录与世界玩家存档，移出旧版，将 `yinwu-commandplayer-0.8.12.jar` 放入后端的 `plugins/` 目录。
3. 重启并检查 `plugins/YinwuCommandPlayer/config.yml`，按需调整动作权限和区块加载半径。
4. 输入 `/bot spawn`，用 `/bot status` 检查假人，再用 `/bot kill` 移除。

> 假人会真实放置和破坏方块。公开服务器建议先确认权限范围，并限制每人及全服的假人数量。

## 权限

| 权限 | 默认 | 说明 |
|---|---|---|
| `yinwu.commandplayer.use` | 所有人 | 生成/移除/查看自己的假人；`use/attack/drop/dropStack/swapHands` |
| `yinwu.commandplayer.admin` | OP | `spawn` 的 `at`/`in`、`/bot tp`、移动与视角（`move`/`follow`/`look`/`turn`/`hotbar`/`mount`）、管理别人的假人、`reload` |

- **每人限 1 个假人**（`limits.per-player: 1`）；控制台不受此限
- 只想让管理员用动作：`actions.require-admin: true`

## 命令

```
# 基础（所有人）
/bot spawn                                    原地生成你的假人（名字 = bot_你的名字，生存模式）
/bot kill                                     移除你的假人
/bot status                                   查看你的假人（位置/模式/区块票/是否已加载/当前动作）
/bot inv [创建者名]                           打开假人背包（9x6 = 54 格：41 格假人背包 + 13 个控制按钮）
                                              **右键假人**同样打开（不用潜行，和 GCA 一样）
/bot echest [创建者名]                        打开假人末影箱（**潜行 + 右键假人**同样打开）
                                              打开背包期间它的动作/自动补货会暂停，关掉即恢复
/bot list                                     列出假人
/bot stop                                     停掉它所有动作 ★
/bot use|attack|drop|dropStack|swapHands [once|continuous|interval <ticks>]   动作（不带模式 = once）
/bot drop|dropStack [all|mainhand|offhand|<0-40>] [模式]                     指定槽位丢（40 = 副手）

# 仅管理员
/bot spawn at <x> <y> <z> [facing <yaw> <pitch>] [in <世界>]
/bot tp <x> <y> <z> [in <世界>]               传送（跨维度也可以）
/bot move forward|backward|left|right         让它走（持续；用 /bot stop 停）
/bot follow [stop]                            跟着你走
/bot sneak|unsneak | sprint|unsprint | jump
/bot look <yaw> <pitch> | look at <x> <y> <z> | look at me | look north|south|east|west|up|down
/bot turn left|right|back | turn <yaw> <pitch>
/bot hotbar <1-9>   /bot mount   /bot dismount
/bot kill|status <创建者名>                    管理别人的假人
/bot reload                                   热重载配置
```

## 配置（`plugins\YinwuCommandPlayer\config.yml`）

| 段 | 关键项 | 说明 |
|---|---|---|
| `naming` | `prefix` / `max-length` | 假人名前缀（默认 `bot_`）与长度上限（16） |
| `limits` | `per-player` / `max-total` | 每人上限（1）/ 全服上限（0 = 不限） |
| `spawn` | `force-survival` / `offset-y` / `scale` | 强制生存+禁飞 / 生成点抬高 / **体型 0.5 = 半身** |
| `actions` | `require-admin` / `auto-replenish` | 动作是否仅管理员（默认 false = 所有人）/ **手上一叠用完自动从背包补同一种物品**（默认 true，只在有动作在跑时补） |
| `inventory` | `enabled` / `open-with` / `ender-chest` | 背包界面开关（默认开）/ 右键直接开（`right-click`，默认）/ 潜行右键开末影箱（默认开） |
| `chunk-loading` | `enabled` / `radius` | 区块票开关与半径（区块数，3 → 7×7，**加载 + tick**） |
| `sync` | `interval-ticks` | 位置同步间隔（10 tick，Carpet 同值） |
| `follow` | `distance` / `auto-jump` / `teleport-distance` / `stuck-ticks` / `stuck-teleport` | 跟随距离、撞墙跳、**跟丢传送阈值**、卡住判定、卡死也传送 |
| `persist` | `enabled` / `delay-seconds` | 重启召回开关与延迟 |
| `skin` | `enabled` / `console-name` / `timeout-ms` / `endpoint-*` | 皮肤开关、控制台假人用谁的皮肤、超时、镜像端点 |
| `listing` | `hide-from-server-list` | 只从"服务器列表的玩家样本"里隐藏（tab 里仍可见） |
| `messages` | `prefix` | 回执前缀 |

## 数据文件（`plugins\YinwuCommandPlayer\`）

- `skins.properties` 保存登录、生成或异步解析时取得的皮肤，升级后创建者至少需登录一次。重启召回可复用缓存。
- `bots.yml` 记录名字、创建者、维度、坐标和朝向。有更改时每 600 tick 定期保存，生成和移除也会触发保存。名单保留暂时无法召回的假人，修复缺失的世界后重启即可重试。
- `bots.log` —— 审计日志，一行一条：`2026-10-07 11:15:28  spawn  by=Alex  bot=bot_Alex  at=world -10.5/110.0/15.6`

## 已知限制（设计取舍，不是 bug）

- **跟随是启发式的，不是 A\* 寻路**：平地/台阶/简单绕墙没问题，复杂地形（大绕弯、翻栅栏、爬梯子）跟不住 —— 靠"跟丢/卡死直接传送"兜底
- **假人是强制生存 + 会死**：无光照有怪的地方会被打死（实测平地 10 秒），死后自动移除；挂机点请放在安全（有光/封闭）的地方
- **客户端看到的是半身小人**（靠原版 `scale` 属性，模型和碰撞箱一起缩）；`spawn.scale: 1.0` 可恢复原版大小
- **跨维度是"移除 + 重建"**：因为插件没有 Carpet 那种 mixin 注入点，vanilla 切维度会把 `ServerPlayer` 换成新实例
- **别人的插件会把假人当真玩家**（`@a` 选择器、睡眠、挂机检测、统计都可能把它算进去）
- 动作会**真实改世界**（挖/放方块），靠 CoreProtect 之类按 `bot_<创建者名>` 追溯

## 测试服自检

仅在独立测试服运行，测试会修改世界和假人数据。

- **自检**：启动参数 `-Dyinwu.selftest=true`（外加 `-Dyinwu.debug=true` 打印回执）。
  它会按时间轴真实敲一遍所有命令并断言结果（40+ 项，覆盖生成/权限/区块票/传送/跨维度/移动/动作/体型），
  一轮约 5 分钟（因为要等真实的皮肤解析、挖方块进度等）。**只有大改动才需要跑全量**。
  两个快速探针（同样要 `-Dyinwu.selftest=true`）：
  - `-Dyinwu.quickspawn=true` —— 只测「远离出生点生成」（0.7.2 的回归，约 30 秒）
  - `-Dyinwu.invtest=true` —— 只测「背包界面（含 13 个 GCA 同款按钮）+ 末影箱 + 自动补货 + kill→spawn 存档延续」（0.8.1，25 项断言，约 100 秒）
  结果行是 ASCII：`QUICKSPAWN RESULT: PASS|FAIL` / `INVTEST RESULT: PASS|FAIL`。

## 从源码构建

使用 JDK 25，在项目根目录打开 Windows 命令提示符。示例中 `%USERPROFILE%\Minecraft\Van` 是已启动过的 Canvas 服务端目录，需包含 `libraries` 和 `versions`。请将路径替换为自己的目录。

```bat
set "YINWU_SERVER_ROOT=%USERPROFILE%\Minecraft"
build-javac.bat
```

构建脚本读取 Canvas API、服务端 JAR 和依赖库，使用 `javac --release 21` 编译，生成 `yinwu-commandplayer-0.8.12.jar`。请使用与目标服务端匹配的依赖版本。

## 早期修复记录

- `0.8.3` 增加皮肤持久化。已有缓存时，创建者离线也能在重启召回时恢复皮肤。
- `0.8.2` 关服时同步移除假人，避免区域调度器停机后移除任务无法执行。

## 许可证

详见 [LICENSE](LICENSE)。
