package com.daisychain.gametest;

import com.daisychain.block.PipeDataBlockEntity;
import com.daisychain.filter.ItemFilter;
import com.daisychain.filter.StackNbt;
import com.daisychain.registry.ModBlocks;
import com.daisychain.registry.ModDataComponents;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.Registries;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import net.minecraft.world.level.block.Blocks;

/**
 * Step P41: filter items and covers saved by Daisychain on 1.21.1 load correctly on 26.1. Minecraft's data fixers
 * update the items in its own blocks, not the ones inside a mod's block entity, so Daisychain runs them itself for
 * entries saved without a data version.
 */
public final class SaveUpgradeTests {
    private static final String EMPTY = "empty";

    private SaveUpgradeTests() {
    }

    /**
     * An Allow filter saved on 1.21.1 with one entry: minecraft:chain (renamed iron_chain in 26.1). It must load as
     * iron_chain and stay active (before P41 the entry was dropped and the empty filter let everything through).
     */
    @GameTest(template = EMPTY, timeoutTicks = 20)
    public static void renamedFilterItemCarriesOver(GameTestHelper helper) {
        CompoundTag item = new CompoundTag();
        item.putString("id", "minecraft:chain");
        item.putInt("count", 1);
        ItemFilter filter = load(helper, item, 0);
        helper.assertTrue(filter.isActive(), "The 1.21.1 chain entry was dropped: the filter is empty and lets everything"
                + " through");
        helper.assertTrue(filter.test(new ItemStack(Items.IRON_CHAIN), false), "The entry doesn't match iron chain");
        helper.assertTrue(!filter.test(new ItemStack(Items.STONE), false), "The filter lets stone through");
        helper.succeed();
    }

    /**
     * An "item + data" entry saved on 1.21.1: an enchanted book with Sharpness III in 1.21.1's format
     * (stored_enchantments {levels: {...}}). It must load with its enchantment.
     */
    @GameTest(template = EMPTY, timeoutTicks = 20)
    public static void filterItemDataCarriesOver(GameTestHelper helper) {
        CompoundTag levels = new CompoundTag();
        levels.putInt("minecraft:sharpness", 3);
        CompoundTag stored = new CompoundTag();
        stored.put("levels", levels);
        stored.putBoolean("show_in_tooltip", true);
        CompoundTag components = new CompoundTag();
        components.put("minecraft:stored_enchantments", stored);
        CompoundTag item = new CompoundTag();
        item.putString("id", "minecraft:enchanted_book");
        item.putInt("count", 1);
        item.put("components", components);
        ItemFilter filter = load(helper, item, 1);
        helper.assertTrue(filter.isActive(), "The 1.21.1 enchanted book entry was dropped");
        HolderLookup.Provider registries = helper.getLevel().registryAccess();
        ItemEnchantments enchantments = filter.display(0).getOrDefault(DataComponents.STORED_ENCHANTMENTS,
                ItemEnchantments.EMPTY);
        int level = enchantments.getLevel(registries.lookupOrThrow(Registries.ENCHANTMENT)
                .getOrThrow(Enchantments.SHARPNESS));
        helper.assertTrue(level == 3, "The book loaded with Sharpness " + level + ", not III: " + filter.display(0));
        helper.succeed();
    }

    /** A filter saved on 26.1 records its data version and loads back the same. */
    @GameTest(template = EMPTY, timeoutTicks = 20)
    public static void filterSavesItsDataVersion(GameTestHelper helper) {
        HolderLookup.Provider registries = helper.getLevel().registryAccess();
        ItemFilter filter = new ItemFilter();
        filter.set(0, new ItemStack(Items.IRON_CHAIN), registries);
        ListTag saved = filter.save(registries);
        int version = saved.getCompoundOrEmpty(0).getIntOr(StackNbt.VERSION_KEY, -1);
        helper.assertTrue(version == StackNbt.currentVersion(), "Saved data version " + version + ", not "
                + StackNbt.currentVersion());
        ItemFilter loaded = new ItemFilter();
        loaded.load(saved, registries);
        helper.assertTrue(loaded.test(new ItemStack(Items.IRON_CHAIN), false), "The saved entry didn't load back");
        helper.succeed();
    }

    /** A pipe pasted with a cover saved on 1.21.1 (minecraft:chain) keeps its cover, as iron_chain. */
    @GameTest(template = EMPTY, timeoutTicks = 20)
    public static void renamedCoverCarriesOver(GameTestHelper helper) {
        BlockPos at = helper.absolutePos(new BlockPos(1, 1, 1));
        String command = "setblock " + at.getX() + " " + at.getY() + " " + at.getZ()
                + " daisychain:item_pipe[has_data=true]{Cover:{Name:\"minecraft:chain\",Properties:{axis:\"y\","
                + "waterlogged:\"false\"}}}";
        var server = helper.getLevel().getServer();
        server.getCommands().performPrefixedCommand(server.createCommandSourceStack().withSuppressedOutput()
                .withPermission(net.minecraft.server.permissions.LevelBasedPermissionSet.OWNER), command);
        helper.assertTrue(helper.getLevel().getBlockState(at).is(ModBlocks.ITEM_PIPE.get()), "Setup: /setblock placed "
                + helper.getLevel().getBlockState(at));
        if (!(helper.getLevel().getBlockEntity(at) instanceof PipeDataBlockEntity data)) {
            throw new IllegalStateException("Setup: no pipe data");
        }
        helper.assertTrue(data.cover() != null && data.cover().is(Blocks.IRON_CHAIN), "The 1.21.1 chain cover loaded as "
                + data.cover());
        helper.succeed();
    }

    /**
     * Step P42: a chain facade item saved on 1.21.1, loaded as a vanilla chest on 26.1 loads it (Minecraft's fixers
     * update the item, but not the block inside Daisychain's facade component). It must keep its block, as iron_chain
     * (before P42 the component failed to read and the facade lost its block).
     */
    @GameTest(template = EMPTY, timeoutTicks = 20)
    public static void renamedFacadeItemCarriesOver(GameTestHelper helper) {
        CompoundTag properties = new CompoundTag();
        properties.putString("axis", "y");
        properties.putString("waterlogged", "false");
        CompoundTag facade = new CompoundTag();
        facade.putString("Name", "minecraft:chain");
        facade.put("Properties", properties);
        CompoundTag components = new CompoundTag();
        components.put("daisychain:facade", facade);
        CompoundTag item = new CompoundTag();
        item.putString("id", "daisychain:facade");
        item.putInt("count", 3);
        item.put("components", components);
        CompoundTag fixed = StackNbt.upgradeItem(item, StackNbt.VERSION_1_21_1); // what a vanilla chest does
        var result = ItemStack.CODEC.parse(helper.getLevel().registryAccess()
                .createSerializationContext(net.minecraft.nbt.NbtOps.INSTANCE), fixed);
        helper.assertTrue(result.isSuccess(), "The facade item didn't load: " + result);
        ItemStack stack = result.getOrThrow();
        var block = stack.get(ModDataComponents.FACADE.get());
        helper.assertTrue(stack.getCount() == 3 && block != null && block.is(Blocks.IRON_CHAIN),
                "The 1.21.1 chain facade loaded as " + stack + " with block " + block);
        helper.succeed();
    }

    /** One 1.21.1 filter entry (no data version) in slot 0 with the given match mode id, loaded. */
    private static ItemFilter load(GameTestHelper helper, CompoundTag item, int mode) {
        CompoundTag entry = new CompoundTag();
        entry.putByte("Slot", (byte) 0);
        entry.put("Item", item);
        entry.putByte("Mode", (byte) mode);
        ListTag list = new ListTag();
        list.add(entry);
        ItemFilter filter = new ItemFilter();
        filter.load(list, helper.getLevel().registryAccess());
        return filter;
    }
}
