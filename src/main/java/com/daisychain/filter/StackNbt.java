package com.daisychain.filter;

import com.daisychain.Daisychain;
import com.mojang.datafixers.DSL;
import com.mojang.serialization.Dynamic;
import net.minecraft.SharedConstants;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.util.datafix.DataFixers;
import net.minecraft.util.datafix.fixes.References;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.fluids.FluidStack;

/**
 * 26.1 port: ItemStack.save / ItemStack.parseOptional / FluidStack.save are gone; these do the same through the stacks'
 * codecs, so filter entries are saved exactly as on 1.21.1 and old saves read back the same.
 */
public final class StackNbt {
    /**
     * Step P41: the data version of Minecraft 1.21.1. Filter items and covers saved without a version were written there
     * (26.1 saves its own version next to them).
     */
    public static final int VERSION_1_21_1 = 3955;
    /** Step P41: the key the data version is saved under, next to a filter item or inside a cover. */
    public static final String VERSION_KEY = "DataVersion";

    private StackNbt() {
    }

    /** Step P41: the data version this game saves at. */
    public static int currentVersion() {
        return SharedConstants.getCurrentVersion().dataVersion().version();
    }

    /**
     * Step P41: a saved item stack brought up to this game's format by Minecraft's own data fixers (renamed items such as
     * 1.21.1's chain, changed component formats such as stored enchantments). Minecraft fixes the items in its own
     * blocks this way, but not the ones inside a mod's block entity. Returns the tag unchanged if it is already current.
     */
    public static CompoundTag upgradeItem(CompoundTag tag, int fromVersion) {
        return upgrade(References.ITEM_STACK, tag, fromVersion);
    }

    /** Step P41: the same for a saved block state (a pipe's cover). */
    public static CompoundTag upgradeBlockState(CompoundTag tag, int fromVersion) {
        return upgrade(References.BLOCK_STATE, tag, fromVersion);
    }

    private static CompoundTag upgrade(DSL.TypeReference type, CompoundTag tag, int fromVersion) {
        int now = currentVersion();
        if (fromVersion >= now) {
            return tag;
        }
        try {
            Tag fixed = DataFixers.getDataFixer().update(type, new Dynamic<>(NbtOps.INSTANCE, tag), fromVersion, now)
                    .getValue();
            return fixed instanceof CompoundTag compound ? compound : tag;
        } catch (RuntimeException e) {
            Daisychain.LOGGER.error("Daisychain: could not update a saved {} from data version {}", type.typeName(),
                    fromVersion, e);
            return tag;
        }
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
