package io.yinwu.commandplayer;

import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;

import java.util.Arrays;

/**
 * 假人背包菜单 —— **1:1 复刻 GCA 的 {@code PlayerInventoryMenu}**（服务端实现，客户端不用装 mod）。
 *
 * <p>GCA 是个 9x6 的箱子菜单，容器是 {@code PlayerInventoryContainer}（{@code items36 + armor4 + offhand1 +
 * buttons13 = 54}），而且它的槽位映射不是"顺序拼接"，而是一张**手写的 54 格表**
 * （{@code getItemSlot(int)} 的 {@code tableswitch}）。本类照抄那张表：
 * <pre>
 * 槽 0        停止所有动作（按钮，GCA: gca.action.stop_all）
 * 槽 1-4      护甲：头盔 / 胸甲 / 护腿 / 靴子（= 假人背包 39/38/37/36；GCA 的 armor 表是 FEET..HEAD，再倒着摆）
 * 槽 5        间隔 12 gt 攻击（按钮，GCA: gca.action.attack.interval.12）
 * 槽 6        一直左键 · 连续攻击（按钮，GCA: gca.action.attack.continuous）
 * 槽 7        副手（= 假人背包 40）
 * 槽 8        一直右键 · 连续使用（按钮，GCA: gca.action.use.continuous）
 * 槽 9-17     快捷栏 1-9（按钮，GCA: gca.hotbar；物品数量显示格号，点亮 = 假人当前手持那格）
 * 槽 18-44    主背包（= 假人背包 9-35）
 * 槽 45-53    快捷栏物品（= 假人背包 0-8）
 * 下面        查看者自己的 36 格（原版容器界面自带）
 * </pre>
 * 槽位坐标照抄 {@code ChestMenu}（x = 8 + col*18，y = 18 + row*18；玩家背包 y = 18 + 6*18 + 13 = 139）。
 *
 * <p><b>区域线程（Folia/Canvas）</b>：
 * <ul>
 *   <li>菜单**只能在查看者自己的区域线程上开**（见 {@link BotInventoryService#open}）；</li>
 *   <li>槽位绑的是假人的背包对象，而点击发生在**查看者的**区域线程上 —— 所以打开期间用
 *       {@link FakePlayer#setInventoryOpen(boolean)} 把假人自己的动作包 / 自动补货停下来，
 *       避免两个区域线程同时改同一个背包（会丢东西 / 复制东西）；</li>
 *   <li>按钮动作会**转发到假人自己的区域线程**上执行（它改的是假人的动作状态）；</li>
 *   <li>关闭（掉线 / 传送门 / 被别的菜单顶掉 / 假人被移除）都要回到
 *       {@link BotInventoryService#onMenuClosed} 销账，否则假人会一直"以为背包被人开着"。</li>
 * </ul>
 */
final class FakePlayerInventoryMenu extends AbstractContainerMenu {

    /** 假人背包格数：0-8 快捷栏、9-35 主背包、36-39 护甲、40 副手。 */
    static final int BOT_SLOTS = 41;
    /** 容器区格数（9x6，= GCA 的 36+4+1+13）。 */
    static final int MENU_SLOTS = 54;
    /** 按钮格数（GCA 的 buttons 表大小）。 */
    static final int BUTTON_COUNT = 13;
    /** 玩家背包区起始 y（照抄 ChestMenu：18 + rows*18 + 13，rows = 6）。 */
    private static final int VIEWER_INV_Y = 139;

    /**
     * 槽位表：{@code SLOT_TO_BOT[slot] >= 0} 表示这一格显示假人背包的哪个下标；
     * {@code -1} 表示这是按钮格（具体按钮看 {@link #SLOT_TO_BUTTON}）。
     * 逐格照抄 GCA {@code PlayerInventoryContainer#getItemSlot}。
     */
    private static final int[] SLOT_TO_BOT = new int[MENU_SLOTS];
    private static final Btn[] SLOT_TO_BUTTON = new Btn[MENU_SLOTS];

    static {
        Arrays.fill(SLOT_TO_BOT, -1);
        SLOT_TO_BOT[1] = 39;   // 头盔
        SLOT_TO_BOT[2] = 38;   // 胸甲
        SLOT_TO_BOT[3] = 37;   // 护腿
        SLOT_TO_BOT[4] = 36;   // 靴子
        SLOT_TO_BOT[7] = 40;   // 副手
        for (int i = 0; i < 27; i++) {
            SLOT_TO_BOT[18 + i] = 9 + i;   // 主背包 9-35
        }
        for (int i = 0; i < 9; i++) {
            SLOT_TO_BOT[45 + i] = i;       // 快捷栏 0-8
        }
    }

    /**
     * 13 个控制按钮 —— 槽位、图标、文案全部对齐 GCA：
     * 图标用 GCA {@code ButtonBuilder} 的默认值（**关=结构空位 structure_void、开=屏障 barrier**），
     * 文案是 GCA 的 {@code <按钮名>：开启/关闭}（绿/红），快捷栏按钮是白色「快捷栏：N」且物品数量=N。
     */
    enum Btn {
        STOP(0, "停止所有动作", -1),
        ATTACK_12(5, "间隔 12 gt攻击", -1),
        ATTACK_ON(6, "一直左键", -1),
        USE_ON(8, "一直右键", -1),
        HOTBAR_1(9, "快捷栏", 0),
        HOTBAR_2(10, "快捷栏", 1),
        HOTBAR_3(11, "快捷栏", 2),
        HOTBAR_4(12, "快捷栏", 3),
        HOTBAR_5(13, "快捷栏", 4),
        HOTBAR_6(14, "快捷栏", 5),
        HOTBAR_7(15, "快捷栏", 6),
        HOTBAR_8(16, "快捷栏", 7),
        HOTBAR_9(17, "快捷栏", 8);

        /** 在 9x6 容器里的槽位（= GCA addButton 的第一个参数）。 */
        final int slot;
        /** GCA 语言文件里的按钮名（{@code gca.action.*} / {@code gca.hotbar}）。 */
        final String label;
        /** 快捷栏按钮对应的格号（0-8）；不是快捷栏按钮 = -1。 */
        final int hotbar;

        Btn(int slot, String label, int hotbar) {
            this.slot = slot;
            this.label = label;
            this.hotbar = hotbar;
        }

        boolean isHotbar() {
            return this.hotbar >= 0;
        }
    }

    static {
        for (Btn b : Btn.values()) {
            SLOT_TO_BUTTON[b.slot] = b;
        }
    }

    private final FakePlayer bot;
    private final BotInventoryService service;
    /** 查看者本人（给 Bukkit 的 InventoryView 用，Paper 要求这里必须给个 HumanEntity）。 */
    private final Player viewer;
    /** 按钮格的哑容器（物品只是显示，永远拿不走）。 */
    private final SimpleContainer display = new SimpleContainer(MENU_SLOTS);
    private org.bukkit.inventory.InventoryView bukkitView;

    FakePlayerInventoryMenu(int containerId, Inventory viewerInventory, FakePlayer bot, BotInventoryService service) {
        super(MenuType.GENERIC_9x6, containerId);
        this.bot = bot;
        this.service = service;
        this.viewer = viewerInventory.player;

        Inventory botInventory = bot.getInventory();
        for (int slot = 0; slot < MENU_SLOTS; slot++) {
            int x = 8 + (slot % 9) * 18;
            int y = 18 + (slot / 9) * 18;
            int botIndex = SLOT_TO_BOT[slot];
            if (botIndex >= 0 && botIndex < botInventory.getContainerSize()) {
                this.addSlot(new Slot(botInventory, botIndex, x, y, Slot.Section.CONTAINER));
            } else {
                this.addSlot(new DisplaySlot(this.display, slot, x, y));
            }
        }
        this.addStandardInventorySlots(viewerInventory, 8, VIEWER_INV_Y);
        this.refreshButtons();
    }

    /** 假人本体（给命令 / 断言用）。 */
    FakePlayer bot() {
        return this.bot;
    }

    /** 某个按钮在容器里的槽位（自检/诊断用）。 */
    static int slotOf(Btn btn) {
        return btn.slot;
    }

    /** 某个假人背包下标显示在容器第几格（自检/诊断用）。 */
    static int slotOfBotSlot(int botIndex) {
        for (int slot = 0; slot < MENU_SLOTS; slot++) {
            if (SLOT_TO_BOT[slot] == botIndex) {
                return slot;
            }
        }
        return -1;
    }

    /**
     * Shift+点击：容器里**真物品**的格子与查看者背包互搬（按钮格和护甲/副手也照常能搬，跟 GCA 一样）。
     */
    @Override
    public ItemStack quickMoveStack(Player player, int index) {
        if (index < 0 || index >= this.slots.size() || isButton(index)) {
            return ItemStack.EMPTY;
        }
        Slot slot = this.slots.get(index);
        if (!slot.hasItem()) {
            return ItemStack.EMPTY;
        }
        ItemStack stack = slot.getItem();
        ItemStack original = stack.copy();
        boolean moved;
        if (index < MENU_SLOTS) {
            moved = this.moveItemStackTo(stack, MENU_SLOTS, this.slots.size(), true);
        } else {
            moved = this.moveItemStackTo(stack, 0, MENU_SLOTS, false);
        }
        if (!moved) {
            return ItemStack.EMPTY;
        }
        if (stack.isEmpty()) {
            slot.setByPlayer(ItemStack.EMPTY);
        } else {
            slot.setChanged();
        }
        return original;
    }

    /**
     * 点击拦截：按钮格不搬东西，只当成"开关"（GCA 的按钮也是这个语义）。
     * 动作本身会转发到**假人自己的区域线程**（{@link BotInventoryService#onMenuButton}）。
     */
    @Override
    public void clicked(int slotId, int button, ContainerInput input, Player player) {
        Btn pressed = (slotId >= 0 && slotId < MENU_SLOTS) ? SLOT_TO_BUTTON[slotId] : null;
        if (pressed != null) {
            if (this.service != null) {
                this.service.onMenuButton(this.bot, pressed);
            }
            this.refreshButtons();
            this.broadcastChanges();     // 立刻把按钮"按回去"（物品没被拿走）
            return;
        }
        super.clicked(slotId, button, input, player);
    }

    /**
     * 每 tick 由查看者自己的 tick 调用 —— 顺手把按钮显示刷新成假人的最新动作状态，
     * 再交给原版同步。**状态没变就一个对象都不造**（只比对一次签名），
     * 避免每 tick 13 个 ItemStack + 一堆 Component 的垃圾（那会拖慢开界面的手感）。
     */
    @Override
    public void broadcastChanges() {
        this.refreshButtons();
        super.broadcastChanges();
    }

    private static boolean isButton(int slotId) {
        return slotId >= 0 && slotId < MENU_SLOTS && SLOT_TO_BUTTON[slotId] != null;
    }

    /** 上一轮按钮状态的指纹：一样就整轮跳过（连 ItemStack 都不造）。 */
    private long buttonStateSignature = Long.MIN_VALUE;

    private void refreshButtons() {
        BotActionPack.Type active = this.bot.actions().activeType();
        String mode = this.bot.actions().activeMode();
        int selected = this.bot.getInventory().getSelectedSlot();

        long signature = ((long) (active == null ? -1 : active.ordinal()) << 40)
                ^ ((long) (mode == null ? -1 : mode.hashCode()) << 8)
                ^ (selected & 0xFFL);
        if (signature == this.buttonStateSignature) {
            return;      // 状态没变 → 什么都不做（这是"开界面手感"的关键优化）
        }
        this.buttonStateSignature = signature;

        for (Btn b : Btn.values()) {
            boolean on = switch (b) {
                case STOP -> active != null;
                case ATTACK_12 -> active == BotActionPack.Type.ATTACK && mode != null && mode.startsWith("interval");
                case ATTACK_ON -> active == BotActionPack.Type.ATTACK && "continuous".equals(mode);
                case USE_ON -> active == BotActionPack.Type.USE && "continuous".equals(mode);
                default -> b.isHotbar() && selected == b.hotbar;
            };
            this.display.setItem(b.slot, display(b, on));
        }
    }

    /**
     * 按钮显示物品 —— **图标/文案照抄 GCA**：
     * <ul>
     *   <li>图标：GCA {@code ButtonBuilder} 的默认值 —— 关 = {@code structure_void}（结构空位），开 = {@code barrier}（屏障）；</li>
     *   <li>文案：{@code <按钮名>：开启/关闭}（开=绿、关=红）；快捷栏按钮是白色「快捷栏：N」且**物品数量 = N**（GCA 的 setItemCount）。</li>
     * </ul>
     * GCA 的按钮没有 lore，所以这里也不塞自定义说明。
     */
    private static ItemStack display(Btn b, boolean on) {
        ItemStack stack = new ItemStack(
                on ? net.minecraft.world.item.Items.BARRIER : net.minecraft.world.item.Items.STRUCTURE_VOID,
                b.isHotbar() ? b.hotbar + 1 : 1);
        if (b.isHotbar()) {
            stack.set(DataComponents.CUSTOM_NAME,
                    Component.literal(b.label + "：" + (b.hotbar + 1)).withStyle(net.minecraft.ChatFormatting.WHITE));
        } else if (b == Btn.STOP) {
            // GCA 的 gca.action.stop_all 文案里没有 %s → 不拼开启/关闭
            stack.set(DataComponents.CUSTOM_NAME,
                    Component.literal(b.label).withStyle(net.minecraft.ChatFormatting.WHITE));
        } else {
            stack.set(DataComponents.CUSTOM_NAME,
                    Component.literal(b.label + "：" + (on ? "开启" : "关闭"))
                            .withStyle(on ? net.minecraft.ChatFormatting.GREEN : net.minecraft.ChatFormatting.RED));
        }
        return stack;
    }

    /** 假人还在就允许继续看（不要求查看者和假人同区域/同维度）。 */
    @Override
    public boolean stillValid(Player player) {
        return !this.bot.isRemoved();
    }

    /** 关闭时销账（掉线 / 传送门 / 被顶掉 / 主动关都会走到这里）。 */
    @Override
    public void removed(Player player) {
        super.removed(player);
        if (this.service != null) {
            this.service.onMenuClosed(player.getUUID(), this);
        }
    }

    /**
     * Paper 给 {@code AbstractContainerMenu} 加的抽象方法：必须返回一个 Bukkit 的 {@code InventoryView}，
     * 否则类都编译不过。上面那半区就是假人的背包（护甲/副手也在里面，所以用 {@code CraftInventoryPlayer}）。
     */
    @Override
    public org.bukkit.inventory.InventoryView getBukkitView() {
        if (this.bukkitView == null) {
            this.bukkitView = new org.bukkit.craftbukkit.inventory.CraftInventoryView<>(
                    (org.bukkit.entity.HumanEntity) this.viewer.getBukkitEntity(),
                    new org.bukkit.craftbukkit.inventory.CraftInventoryPlayer(this.bot.getInventory()),
                    this);
        }
        return this.bukkitView;
    }

    /** 显示槽：看得见、放不进、也拿不出（按钮格都用它）。 */
    private static final class DisplaySlot extends Slot {
        DisplaySlot(net.minecraft.world.Container container, int index, int x, int y) {
            super(container, index, x, y, Slot.Section.CONTAINER);
        }

        @Override
        public boolean mayPlace(ItemStack stack) {
            return false;
        }

        @Override
        public boolean mayPickup(Player player) {
            return false;
        }
    }

    /** 供自检/诊断用：把某个槽位的物品描述出来。 */
    static String describeSlot(AbstractContainerMenu menu, int index) {
        if (menu == null || index < 0 || index >= menu.slots.size()) {
            return "-";
        }
        ItemStack stack = menu.slots.get(index).getItem();
        return stack.isEmpty() ? "空" : (stack.getItem() + "×" + stack.getCount());
    }
}
