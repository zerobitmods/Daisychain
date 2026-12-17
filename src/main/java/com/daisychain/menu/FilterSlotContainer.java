package com.daisychain.menu;

import com.daisychain.filter.ItemFilter;
import net.minecraft.world.Container;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;

/**
 * Server side of the 54 filter slots: a live view of the pipe's filter for one side (its pull filter, or its insert
 * filter when the menu is for an insert side).
 * Entries are ghost copies, so nothing here can ever create or delete a real item:
 * taking from these slots is blocked by PullSideMenu and by the slots themselves.
 */
final class FilterSlotContainer implements Container {
    // Slot objects outlive a channel selection. Resolve the current rule for every read and write.
    private final PullSideMenu menu;

    FilterSlotContainer(PullSideMenu menu) {
        this.menu = menu;
    }

    @Override
    public int getContainerSize() {
        return ItemFilter.SIZE;
    }

    @Override
    public boolean isEmpty() {
        return !menu.rule().hasFilterEntries(menu.side(), menu.isInsert(), menu.resource());
    }

    @Override
    public ItemStack getItem(int slot) {
        return menu.rule().filterEntry(menu.side(), slot, menu.isInsert(), menu.resource());
    }

    /** Never hands out an item: filter entries are not real. */
    @Override
    public ItemStack removeItem(int slot, int amount) {
        return ItemStack.EMPTY;
    }

    @Override
    public ItemStack removeItemNoUpdate(int slot) {
        return ItemStack.EMPTY;
    }

    @Override
    public void setItem(int slot, ItemStack stack) {
        menu.rule().setFilterEntry(menu.side(), slot, stack, menu.isInsert(), menu.resource());
    }

    @Override
    public int getMaxStackSize() {
        return 1;
    }

    @Override
    public void setChanged() {
    }

    @Override
    public boolean stillValid(Player player) {
        return !menu.rule().isRemoved();
    }

    @Override
    public void clearContent() {
        menu.rule().clearFilter(menu.side(), menu.isInsert(), menu.resource());
    }
}
