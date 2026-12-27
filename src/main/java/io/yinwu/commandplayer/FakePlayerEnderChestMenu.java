package io.yinwu.commandplayer;

import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;

/**
 * 假人末影箱菜单 —— 对齐 GCA 的 {@code PlayerEnderChestContainer}（服务端实现，客户端不用装 mod）。
 *
 * <p>GCA 的规则：**右键 = 假人背包**、**潜行 + 右键 = 假人末影箱**。这里是后者：一个 9x3 的
 * 原版箱子，27 格直接映射假人自己的末影箱（{@code Player#getEnderChestInventory()}），
 * 下面挂查看者自己的 36 格。
 *
 * <p>末影箱**不会**被假人自己的 tick 改动（不像背包会被动作包/自动补货碰），
 * 所以这里不需要 {@link FakePlayer#setInventoryOpen(boolean)} 那套"让假人停手"的处理。
 * 但菜单一样只在**查看者自己的区域线程**上开（{@link BotInventoryService#openEnderChest}）。
 */
final class FakePlayerEnderChestMenu extends AbstractContainerMenu {

    /** 末影箱格数（原版 27）。 */
    static final int CHEST_SLOTS = 27;
    /** 容器区格数（9x3）。 */
    static final int MENU_SLOTS = 27;
    /** 玩家背包区起始 y（照抄 ChestMenu：18 + rows*18 + 13，rows = 3）。 */
    private static final int VIEWER_INV_Y = 85;

    private final FakePlayer bot;
    private final Player viewer;
    private org.bukkit.inventory.InventoryView bukkitView;

    FakePlayerEnderChestMenu(int containerId, Inventory viewerInventory, FakePlayer bot) {
        super(MenuType.GENERIC_9x3, containerId);
        this.bot = bot;
        this.viewer = viewerInventory.player;

        net.minecraft.world.Container enderChest = bot.getEnderChestInventory();
        int chestSlots = Math.min(CHEST_SLOTS, enderChest.getContainerSize());
        for (int i = 0; i < MENU_SLOTS; i++) {
            int x = 8 + (i % 9) * 18;
            int y = 18 + (i / 9) * 18;
            if (i < chestSlots) {
                this.addSlot(new Slot(enderChest, i, x, y, Slot.Section.CONTAINER));
            } else {
                this.addSlot(new Slot(enderChest, Math.max(0, chestSlots - 1), x, y, Slot.Section.CONTAINER));
            }
        }
        this.addStandardInventorySlots(viewerInventory, 8, VIEWER_INV_Y);
    }

    FakePlayer bot() {
        return this.bot;
    }

    /** Shift+点击：末影箱 ↔ 查看者背包。 */
    @Override
    public ItemStack quickMoveStack(Player player, int index) {
        if (index < 0 || index >= this.slots.size()) {
            return ItemStack.EMPTY;
        }
        Slot slot = this.slots.get(index);
        if (!slot.hasItem()) {
            return ItemStack.EMPTY;
        }
        ItemStack stack = slot.getItem();
        ItemStack original = stack.copy();
        boolean moved = index < MENU_SLOTS
                ? this.moveItemStackTo(stack, MENU_SLOTS, this.slots.size(), true)
                : this.moveItemStackTo(stack, 0, MENU_SLOTS, false);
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

    @Override
    public boolean stillValid(Player player) {
        return !this.bot.isRemoved();
    }

    @Override
    public org.bukkit.inventory.InventoryView getBukkitView() {
        if (this.bukkitView == null) {
            this.bukkitView = new org.bukkit.craftbukkit.inventory.CraftInventoryView<>(
                    (org.bukkit.entity.HumanEntity) this.viewer.getBukkitEntity(),
                    new org.bukkit.craftbukkit.inventory.CraftInventory(this.bot.getEnderChestInventory()),
                    this);
        }
        return this.bukkitView;
    }

    /** 给命令回执用的标题文案。 */
    static Component title(String botName) {
        return Component.literal(botName + " 的末影箱");
    }
}
