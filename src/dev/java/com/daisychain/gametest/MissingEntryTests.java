package com.daisychain.gametest;

import com.daisychain.block.BasePipeBlock;
import com.daisychain.block.PipeDataBlockEntity;
import com.daisychain.block.PipeKind;
import com.daisychain.filter.ItemFilter;
import com.daisychain.filter.MissingGhost;
import com.daisychain.registry.ModBlocks;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.Registries;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.storage.TagValueInput;

/**
 * Step P44 (port of 209): a filter entry whose item can't be read (its mod was removed) is kept as a missing entry. It matches
 * nothing and is saved back unchanged; before, it was dropped, and an Allow filter left empty let everything through.
 */
public final class MissingEntryTests {
    private static final String EMPTY = "empty";

    private MissingEntryTests() {
    }

    /** A saved entry for an item from a mod that isn't here, matching by tag with its own Batch. */
    private static CompoundTag gizmoEntry(int slot) {
        CompoundTag item = new CompoundTag();
        item.putString("id", "notamod:gizmo");
        item.putInt("count", 1);
        CompoundTag entry = new CompoundTag();
        entry.putByte("Slot", (byte) slot);
        entry.put("Item", item);
        entry.putByte("Mode", (byte) 2);
        entry.putString("Tag", "notamod:things");
        entry.putInt("Batch", 5);
        return entry;
    }

    /** Only a missing entry: the Allow filter stays on and lets nothing through; saving writes the entry back as is. */
    @GameTest(template = EMPTY, timeoutTicks = 20)
    public static void missingEntryKeepsAllowFilterBlocking(GameTestHelper helper) {
        ListTag list = new ListTag();
        list.add(gizmoEntry(3));
        ItemFilter filter = new ItemFilter();
        filter.load(list, helper.getLevel().registryAccess());
        helper.assertTrue(filter.isActive(), "The filter with only a missing entry is off (lets everything through)");
        helper.assertTrue(!filter.test(new ItemStack(Items.STONE), false), "The missing entry let stone through");
        helper.assertTrue(MissingGhost.isGhost(filter.display(3)), "Slot 4 doesn't show the missing entry: "
                + filter.display(3));
        ListTag saved = filter.save(helper.getLevel().registryAccess());
        helper.assertTrue(saved.size() == 1 && saved.getCompoundOrEmpty(0).equals(gizmoEntry(3)),
                "The missing entry wasn't saved back unchanged: " + saved);
        helper.succeed();
    }

    /**
     * Step P64: a pipe that isn't in a world (made from saved data, the way copy and schematic tools do) still saves a
     * filter entry whose item carries registry data (an enchantment). Before, it saved with no registries and threw.
     */
    @GameTest(template = EMPTY, timeoutTicks = 20)
    public static void pipeOutsideAWorldSavesItsFilters(GameTestHelper helper) {
        BlockPos pos = new BlockPos(1, 1, 1);
        helper.setBlock(pos, ModBlocks.ITEM_PIPE.get().defaultBlockState().setValue(BasePipeBlock.HAS_DATA, true));
        BlockPos at = helper.absolutePos(pos);
        var registries = helper.getLevel().registryAccess();
        PipeDataBlockEntity data = BasePipeBlock.getData(helper.getLevel(), at, helper.getLevel().getBlockState(at));
        helper.assertTrue(data != null, "Setup: no settings storage");
        ItemStack sword = new ItemStack(Items.DIAMOND_SWORD);
        sword.enchant(registries.lookupOrThrow(Registries.ENCHANTMENT).getOrThrow(Enchantments.SHARPNESS), 3);
        data.setFilterEntry(Direction.NORTH, 0, sword, false, PipeKind.ITEMS);
        CompoundTag inWorld = data.saveWithoutMetadata(registries);
        helper.assertTrue(inWorld.contains("Filters"), "Setup: the filter entry wasn't saved");
        PipeDataBlockEntity copy = new PipeDataBlockEntity(BlockPos.ZERO, helper.getLevel().getBlockState(at));
        copy.loadWithComponents(TagValueInput.create(ProblemReporter.DISCARDING, registries, inWorld));
        CompoundTag outside;
        try {
            outside = copy.saveWithoutMetadata(registries);
        } catch (RuntimeException e) {
            throw new IllegalStateException("Saving a pipe outside a world threw: " + e);
        }
        helper.assertTrue(inWorld.get("Filters").equals(outside.get("Filters")),
                "The filters changed: " + inWorld.get("Filters") + " became " + outside.get("Filters"));
        helper.succeed();
    }

    /** A missing entry next to a real one: the real one still works, nothing else passes. */
    @GameTest(template = EMPTY, timeoutTicks = 20)
    public static void missingEntryNextToRealOne(GameTestHelper helper) {
        ItemFilter filter = new ItemFilter();
        filter.set(0, new ItemStack(Items.STONE), helper.getLevel().registryAccess());
        ListTag list = filter.save(helper.getLevel().registryAccess());
        list.add(gizmoEntry(1));
        filter.load(list, helper.getLevel().registryAccess());
        helper.assertTrue(filter.test(new ItemStack(Items.STONE), false), "Stone no longer passes");
        helper.assertTrue(!filter.test(new ItemStack(Items.DIRT), false), "Dirt passes");
        helper.succeed();
    }

    /**
     * A pipe pasted with an Allow filter whose only entry is missing pulls nothing from the chest beside it (before,
     * the filter was dropped on load and the pipe pulled everything).
     */
    @GameTest(template = EMPTY, timeoutTicks = 80)
    public static void pipeWithMissingEntryPullsNothing(GameTestHelper helper) {
        BlockPos source = new BlockPos(1, 1, 2);
        BlockPos target = new BlockPos(4, 1, 2);
        helper.setBlock(source, Blocks.CHEST.defaultBlockState());
        if (helper.getLevel().getBlockEntity(helper.absolutePos(source)) instanceof ChestBlockEntity chest) {
            chest.setItem(0, new ItemStack(Items.COBBLESTONE, 64));
        }
        helper.setBlock(target, Blocks.CHEST.defaultBlockState());
        BlockPos at = helper.absolutePos(source.east());
        String command = "setblock " + at.getX() + " " + at.getY() + " " + at.getZ()
                + " daisychain:item_pipe[west=extract,east=connected,has_data=true]{Extract:16b,Filters:[{Side:4b,"
                + "Resource:0b,Entries:[{Slot:0b,Item:{id:\"notamod:gizmo\",count:1},Mode:0b}]}]}";
        var server = helper.getLevel().getServer();
        server.getCommands().performPrefixedCommand(server.createCommandSourceStack().withSuppressedOutput()
                .withPermission(net.minecraft.server.permissions.LevelBasedPermissionSet.OWNER), command);
        helper.setBlock(source.east(2), ModBlocks.ITEM_PIPE.get().defaultBlockState());
        if (!(helper.getLevel().getBlockEntity(at) instanceof PipeDataBlockEntity data)) {
            throw new IllegalStateException("Setup: /setblock left no pipe settings");
        }
        helper.assertTrue(data.activeFilter(Direction.WEST, PipeKind.ITEMS) != null,
                "The pasted filter with a missing entry is off (the pipe would pull everything)");
        helper.runAfterDelay(60, () -> {
            int moved = 0;
            if (helper.getLevel().getBlockEntity(helper.absolutePos(target)) instanceof ChestBlockEntity chest) {
                for (int i = 0; i < chest.getContainerSize(); i++) {
                    moved += chest.getItem(i).getCount();
                }
            }
            helper.assertTrue(moved == 0, "The pipe moved " + moved + " items past a filter that lists only a missing item");
            helper.succeed();
        });
    }

    /**
     * Step P68: one entry whose item won't encode doesn't take the side's other entries with it (P64 left the whole
     * filter out of the save, so the side lost its filter). It comes back as a missing entry that matches nothing.
     */
    @GameTest(template = EMPTY, timeoutTicks = 40, batch = "filterSave")
    public static void brokenCodecKeepsOtherEntries(GameTestHelper helper) throws ReflectiveOperationException {
        var pos = new BlockPos(2, 1, 2);
        helper.setBlock(pos, ModBlocks.ITEM_PIPE.get().defaultBlockState().setValue(BasePipeBlock.HAS_DATA, true));
        var level = helper.getLevel();
        var at = helper.absolutePos(pos);
        var data = (PipeDataBlockEntity) level.getBlockEntity(at);
        data.setFilterEntry(Direction.NORTH, 0, new ItemStack(Items.STONE), false, PipeKind.ITEMS);
        data.setFilterEntry(Direction.NORTH, 1, new ItemStack(Items.DIRT), false, PipeKind.ITEMS);
        // Simulate a component which was valid when listed, but now fails its codec on save.
        var entries = ItemFilter.class.getDeclaredField("entries");
        entries.setAccessible(true);
        var stacks = (ItemStack[]) entries.get(data.activeFilter(Direction.NORTH, PipeKind.ITEMS));
        stacks[0].set(net.minecraft.core.component.DataComponents.MAX_STACK_SIZE, 999);
        var registries = level.registryAccess();
        CompoundTag saved = data.saveWithoutMetadata(registries);
        var copy = new PipeDataBlockEntity(BlockPos.ZERO, level.getBlockState(at));
        copy.loadWithComponents(TagValueInput.create(ProblemReporter.DISCARDING, registries, saved));
        var filter = copy.activeFilter(Direction.NORTH, PipeKind.ITEMS);
        helper.assertTrue(filter != null && MissingGhost.isGhost(filter.display(0)), "Failed entry lost its placeholder");
        helper.assertTrue(filter.test(new ItemStack(Items.DIRT), false), "Valid entry was lost");
        helper.assertTrue(!filter.test(new ItemStack(Items.STONE), false), "Failed entry became a plain match");
        // Step P68: the failed entry matches nothing (like a missing item), in Deny too; the other entry still denies.
        helper.assertTrue(filter.test(new ItemStack(Items.STONE), true), "A failed deny rule blocked everything");
        helper.assertTrue(!filter.test(new ItemStack(Items.DIRT), true), "The valid deny entry stopped denying");
        helper.assertTrue(MissingGhost.saveFailed(filter.display(0)), "The failed entry isn't marked as a failed save");
        helper.assertTrue(saved.get("Filters").equals(copy.saveWithoutMetadata(registries).get("Filters")),
                "A detached copy lost the failed entry");
        helper.succeed();
    }
}
