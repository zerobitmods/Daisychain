package com.daisychain.filter;

import com.daisychain.Daisychain;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.fluids.FluidStack;

/**
 * 26.1 port: ItemStack.save / ItemStack.parseOptional / FluidStack.save are gone; these do the same through the stacks'
 * codecs, so filter entries are saved exactly as on 1.21.1 and old saves read back the same.
 */
public final class StackNbt {
    private StackNbt() {
    }

    /** As 1.21.1's ItemStack.save(registries): the stack must not be empty. */
    public static Tag save(ItemStack stack, HolderLookup.Provider registries) {
        return ItemStack.CODEC.encodeStart(registries.createSerializationContext(NbtOps.INSTANCE), stack).getOrThrow();
    }

    /** As 1.21.1's FluidStack.save(registries): the stack must not be empty. */
    public static Tag save(FluidStack stack, HolderLookup.Provider registries) {
        return FluidStack.CODEC.encodeStart(registries.createSerializationContext(NbtOps.INSTANCE), stack).getOrThrow();
    }

    /** As 1.21.1's ItemStack.parseOptional: an empty stack for anything that can't be read (logged). */
    public static ItemStack parseItem(HolderLookup.Provider registries, Tag tag) {
        return ItemStack.OPTIONAL_CODEC.parse(registries.createSerializationContext(NbtOps.INSTANCE), tag)
                .resultOrPartial(error -> Daisychain.LOGGER.error("Daisychain: could not read a filter item: {}", error))
                .orElse(ItemStack.EMPTY);
    }
}
