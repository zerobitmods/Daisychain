package com.daisychain.filter;

import com.daisychain.registry.ModItems;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.CustomData;

import javax.annotation.Nullable;

/**
 * Step P44 (port of 209): a filter entry whose item can't be read any more (its mod was removed, or the item no longer
 * exists). The daisychain:missing item carries the entry exactly as it was saved, in its custom data. It matches
 * nothing, so an Allow filter keeps blocking instead of turning into "everything passes", and the entry is saved back
 * unchanged, so it comes back if the mod does. Shift-click removes it like any entry. It only ever lives in filter
 * slots.
 */
public final class MissingGhost {
    /** Largest saved entry kept (a real one is far smaller), so an edited Settings Copier can't bloat saves. */
    private static final int MAX_ENTRY_BYTES = 4096;

    private MissingGhost() {
    }

    public static boolean isGhost(ItemStack stack) {
        return !stack.isEmpty() && stack.is(ModItems.MISSING_GHOST.get());
    }

    /** A ghost holding this saved filter entry, or EMPTY if the entry is too big to keep. */
    public static ItemStack of(CompoundTag savedEntry) {
        if (savedEntry.sizeInBytes() > MAX_ENTRY_BYTES) {
            return ItemStack.EMPTY;
        }
        ItemStack ghost = new ItemStack(ModItems.MISSING_GHOST.get());
        ghost.set(DataComponents.CUSTOM_DATA, CustomData.of(savedEntry));
        return ghost;
    }

    /** The saved entry this ghost holds (a copy), or null if the stack isn't one. */
    @Nullable
    public static CompoundTag entryOf(ItemStack stack) {
        CustomData data = isGhost(stack) ? stack.get(DataComponents.CUSTOM_DATA) : null;
        return data == null ? null : data.copyTag();
    }

    /** Step P68: true if this entry is here because its item couldn't be saved (not because the item is gone). */
    public static boolean saveFailed(ItemStack stack) {
        CompoundTag entry = entryOf(stack);
        return entry != null && entry.getBooleanOr(ItemFilter.SAVE_FAILED, false);
    }

    /** The missing item's id as it was saved ("?" if it can't be told). */
    public static String idOf(ItemStack stack) {
        CompoundTag entry = entryOf(stack);
        String id = entry == null ? "" : entry.getCompoundOrEmpty("Item").getStringOr("id", "");
        return id.isEmpty() ? "?" : id;
    }
}
