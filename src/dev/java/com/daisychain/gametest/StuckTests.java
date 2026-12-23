package com.daisychain.gametest;

import com.daisychain.Daisychain;
import com.daisychain.block.BasePipeBlock;
import com.daisychain.network.NetworkManager;
import com.daisychain.registry.ModBlocks;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;

import java.util.List;

/**
 * Step 198: /daisychain stuck. A pull side with items and nowhere to send them is listed once it has waited long
 * enough; a side that moves things is not.
 */
@GameTestHolder(Daisychain.MOD_ID)
@PrefixGameTestTemplate(false)
public final class StuckTests {
    private static final String EMPTY = "empty";

    private StuckTests() {
    }

    private static void chestWithCobble(GameTestHelper helper, BlockPos pos) {
        helper.setBlock(pos, Blocks.CHEST.defaultBlockState());
        if (helper.getLevel().getBlockEntity(helper.absolutePos(pos)) instanceof ChestBlockEntity c) {
            c.setItem(0, new ItemStack(Items.COBBLESTONE, 64));
        }
    }

    @GameTest(template = EMPTY, timeoutTicks = 100)
    public static void stuckSideIsListedMovingSideIsNot(GameTestHelper helper) {
        // Row 1: chest -> one pulling pipe, nothing to send to (stuck).
        chestWithCobble(helper, new BlockPos(1, 1, 1));
        helper.setBlock(new BlockPos(2, 1, 1), ModBlocks.ITEM_PIPE.get().defaultBlockState());
        BlockPos stuck = helper.absolutePos(new BlockPos(2, 1, 1));
        BasePipeBlock.refreshArms(helper.getLevel(), stuck);
        BasePipeBlock.setPullSidesForTest(helper.getLevel(), stuck, 1 << Direction.WEST.get3DDataValue());
        // Row 3: chest -> pipe -> chest (moving).
        chestWithCobble(helper, new BlockPos(1, 1, 3));
        helper.setBlock(new BlockPos(2, 1, 3), ModBlocks.ITEM_PIPE.get().defaultBlockState());
        helper.setBlock(new BlockPos(3, 1, 3), Blocks.CHEST.defaultBlockState());
        BlockPos moving = helper.absolutePos(new BlockPos(2, 1, 3));
        BasePipeBlock.refreshArms(helper.getLevel(), moving);
        BasePipeBlock.setPullSidesForTest(helper.getLevel(), moving, 1 << Direction.WEST.get3DDataValue());
        helper.runAfterDelay(60, () -> {
            List<NetworkManager.StuckSide> list = NetworkManager.get(helper.getLevel()).stuckSides(20);
            boolean stuckListed = list.stream().anyMatch(s -> s.pos().equals(stuck) && s.side() == Direction.WEST);
            boolean movingListed = list.stream().anyMatch(s -> s.pos().equals(moving));
            helper.assertTrue(stuckListed, "The pipe with nowhere to send isn't listed as stuck");
            helper.assertFalse(movingListed, "The moving pipe is listed as stuck");
            helper.succeed();
        });
    }


    /**
     * Step 200 / F123: Jade's "Last 10 s" line. A side that has been moving cobblestone reports some for the last full 10 s
     * window, never more than really arrived.
     */
    @GameTest(template = EMPTY, timeoutTicks = 300)
    public static void recentlyMovedCountsLastWindow(GameTestHelper helper) {
        chestWithCobble(helper, new BlockPos(1, 1, 2));
        helper.setBlock(new BlockPos(2, 1, 2), ModBlocks.ITEM_PIPE.get().defaultBlockState());
        helper.setBlock(new BlockPos(3, 1, 2), Blocks.CHEST.defaultBlockState());
        BlockPos pipe = helper.absolutePos(new BlockPos(2, 1, 2));
        BasePipeBlock.refreshArms(helper.getLevel(), pipe);
        BasePipeBlock.setPullSidesForTest(helper.getLevel(), pipe, 1 << Direction.WEST.get3DDataValue());
        helper.runAfterDelay(NetworkManager.MOVED_WINDOW + 20, () -> {
            long moved = NetworkManager.get(helper.getLevel()).recentlyMoved(pipe, Direction.WEST,
                    com.daisychain.block.PipeKind.ITEMS);
            int arrived = 0;
            if (helper.getLevel().getBlockEntity(helper.absolutePos(new BlockPos(3, 1, 2))) instanceof ChestBlockEntity c) {
                for (int i = 0; i < c.getContainerSize(); i++) {
                    arrived += c.getItem(i).getCount();
                }
            }
            // The windows don't line up with the test, so the last full one holds part or all of the 64.
            helper.assertTrue(moved > 0 && moved <= arrived, "Last 10 s shows " + moved + " items; " + arrived
                    + " arrived");
            helper.succeed();
        });
    }


    /**
     * Step 201 / F124: "Add from block" lists each item in the block on this side once (cobblestone twice in the chest, dirt
     * once: 2 entries); pressing it again adds nothing new.
     */
    @GameTest(template = EMPTY)
    public static void addFromBlockListsEachItemOnce(GameTestHelper helper) {
        BlockPos chest = new BlockPos(1, 1, 2);
        helper.setBlock(chest, Blocks.CHEST.defaultBlockState());
        if (helper.getLevel().getBlockEntity(helper.absolutePos(chest)) instanceof ChestBlockEntity c) {
            c.setItem(0, new ItemStack(Items.COBBLESTONE, 64));
            c.setItem(1, new ItemStack(Items.DIRT, 5));
            c.setItem(2, new ItemStack(Items.COBBLESTONE, 3));
        }
        helper.setBlock(new BlockPos(2, 1, 2), ModBlocks.ITEM_PIPE.get().defaultBlockState());
        BlockPos pipe = helper.absolutePos(new BlockPos(2, 1, 2));
        BasePipeBlock.refreshArms(helper.getLevel(), pipe);
        BasePipeBlock.setPullSidesForTest(helper.getLevel(), pipe, 1 << Direction.WEST.get3DDataValue());
        com.daisychain.block.PipeDataBlockEntity data =
                (com.daisychain.block.PipeDataBlockEntity) helper.getLevel().getBlockEntity(pipe);
        int first = data.addFromNeighbor(helper.getLevel(), pipe, Direction.WEST, false,
                com.daisychain.block.PipeKind.ITEMS, 256);
        int second = data.addFromNeighbor(helper.getLevel(), pipe, Direction.WEST, false,
                com.daisychain.block.PipeKind.ITEMS, 256);
        com.daisychain.filter.ItemFilter filter = data.activeFilter(Direction.WEST, com.daisychain.block.PipeKind.ITEMS);
        helper.assertTrue(first == 2, "Added " + first + " entries (should be 2: cobblestone and dirt)");
        helper.assertTrue(second == 0, "Pressing again added " + second);
        helper.assertTrue(filter != null && filter.test(new ItemStack(Items.DIRT), false)
                && !filter.test(new ItemStack(Items.STONE), false), "The filter doesn't list what the chest holds");
        helper.succeed();
    }

    /**
     * Step F124 (Forge only, port review): "Add from block" next to a water cauldron lists water on a fluid pipe.
     * Cauldrons have no block entity on 1.20.1; the pipes read them through CauldronFluidHandler, so this does too.
     */
    @GameTest(template = EMPTY)
    public static void addFromCauldronListsWater(GameTestHelper helper) {
        BlockPos cauldron = new BlockPos(1, 1, 2);
        helper.setBlock(cauldron, Blocks.WATER_CAULDRON.defaultBlockState()
                .setValue(net.minecraft.world.level.block.LayeredCauldronBlock.LEVEL, 3));
        helper.setBlock(new BlockPos(2, 1, 2), ModBlocks.FLUID_PIPE.get().defaultBlockState());
        BlockPos pipe = helper.absolutePos(new BlockPos(2, 1, 2));
        BasePipeBlock.refreshArms(helper.getLevel(), pipe);
        BasePipeBlock.setPullSidesForTest(helper.getLevel(), pipe, 1 << Direction.WEST.get3DDataValue());
        com.daisychain.block.PipeDataBlockEntity data =
                (com.daisychain.block.PipeDataBlockEntity) helper.getLevel().getBlockEntity(pipe);
        int added = data.addFromNeighbor(helper.getLevel(), pipe, Direction.WEST, false,
                com.daisychain.block.PipeKind.FLUIDS, 256);
        helper.assertTrue(added == 1, "Added " + added + " entries from a water cauldron (should be 1: water)");
        helper.succeed();
    }

    /**
     * Step 204 / F126: a side that was stuck and is then switched off by redstone ("On with signal", no signal) isn't stuck any
     * more: it isn't trying to send. Before, it never reached the stuck tracking again and stayed listed for good.
     */
    @GameTest(template = EMPTY, timeoutTicks = 120)
    public static void stuckSideSwitchedOffIsNotListed(GameTestHelper helper) {
        chestWithCobble(helper, new BlockPos(1, 1, 2));
        helper.setBlock(new BlockPos(2, 1, 2), ModBlocks.ITEM_PIPE.get().defaultBlockState());
        BlockPos pipe = helper.absolutePos(new BlockPos(2, 1, 2));
        BasePipeBlock.refreshArms(helper.getLevel(), pipe);
        BasePipeBlock.setPullSidesForTest(helper.getLevel(), pipe, 1 << Direction.WEST.get3DDataValue());
        helper.startSequence()
                .thenIdle(40)
                .thenExecute(() -> {
                    helper.assertTrue(listed(helper, pipe, 20), "Setup: the side with nowhere to send isn't listed");
                    com.daisychain.block.PipeDataBlockEntity data =
                            (com.daisychain.block.PipeDataBlockEntity) helper.getLevel().getBlockEntity(pipe);
                    data.applySetting(Direction.WEST, com.daisychain.block.PipeDataBlockEntity.SETTING_REDSTONE,
                            com.daisychain.block.RedstoneMode.ON_WITH_SIGNAL.ordinal(), com.daisychain.block.PipeKind.ITEMS);
                })
                .thenIdle(30)
                .thenExecute(() -> helper.assertFalse(listed(helper, pipe, 1),
                        "The side switched off by redstone is still listed as stuck"))
                .thenSucceed();
    }

    /**
     * A pull side facing air, on a pipe with nowhere to send, has nothing to be stuck with. It sleeps from its first
     * run on, so a waiting time noted in that run would list it for good.
     */
    @GameTest(template = EMPTY, timeoutTicks = 80)
    public static void pullSideFacingAirIsNotStuck(GameTestHelper helper) {
        helper.setBlock(new BlockPos(2, 1, 2), ModBlocks.ITEM_PIPE.get().defaultBlockState());
        BlockPos pipe = helper.absolutePos(new BlockPos(2, 1, 2));
        BasePipeBlock.refreshArms(helper.getLevel(), pipe);
        BasePipeBlock.setPullSidesForTest(helper.getLevel(), pipe, 1 << Direction.WEST.get3DDataValue());
        helper.runAfterDelay(40, () -> {
            helper.assertFalse(listed(helper, pipe, 20), "A pull side with no block next to it is listed as stuck");
            helper.succeed();
        });
    }

    /**
     * An empty chest (ordinary, Universal, or numbered channel) with no destination has nothing to send and must not be
     * listed by /daisychain stuck, while a populated chest with no destination still is.
     */
    @GameTest(template = EMPTY, timeoutTicks = 100)
    public static void emptySourcesWithoutDestinationAreNotStuck(GameTestHelper helper) {
        // Row 1: empty chest -> item pipe (no destination)
        helper.setBlock(new BlockPos(1, 1, 1), Blocks.CHEST.defaultBlockState());
        helper.setBlock(new BlockPos(2, 1, 1), ModBlocks.ITEM_PIPE.get().defaultBlockState());
        BlockPos emptyItem = helper.absolutePos(new BlockPos(2, 1, 1));
        BasePipeBlock.refreshArms(helper.getLevel(), emptyItem);
        BasePipeBlock.setPullSidesForTest(helper.getLevel(), emptyItem, 1 << Direction.WEST.get3DDataValue());

        // Row 3: empty chest -> universal pipe (no destination)
        helper.setBlock(new BlockPos(1, 1, 3), Blocks.CHEST.defaultBlockState());
        helper.setBlock(new BlockPos(2, 1, 3), ModBlocks.UNIVERSAL_PIPE.get().defaultBlockState());
        BlockPos emptyUni = helper.absolutePos(new BlockPos(2, 1, 3));
        BasePipeBlock.refreshArms(helper.getLevel(), emptyUni);
        BasePipeBlock.setPullSidesForTest(helper.getLevel(), emptyUni, 1 << Direction.WEST.get3DDataValue());

        // Row 5: empty chest -> item pipe on numbered channel 2 (no destination)
        helper.setBlock(new BlockPos(1, 1, 5), Blocks.CHEST.defaultBlockState());
        helper.setBlock(new BlockPos(2, 1, 5), ModBlocks.ITEM_PIPE.get().defaultBlockState());
        BlockPos emptyChan = helper.absolutePos(new BlockPos(2, 1, 5));
        BasePipeBlock.refreshArms(helper.getLevel(), emptyChan);
        BasePipeBlock.setPullSidesForTest(helper.getLevel(), emptyChan, 1 << Direction.WEST.get3DDataValue());
        var chanData = (com.daisychain.block.PipeDataBlockEntity) helper.getLevel().getBlockEntity(emptyChan);
        chanData.configureChannel(Direction.WEST, 1, false, true, false);
        chanData.configureChannel(Direction.WEST, 0, false, false, true);

        helper.runAfterDelay(50, () -> {
            helper.assertFalse(listed(helper, emptyItem, 20), "Empty item pipe without destination listed as stuck");
            helper.assertFalse(listed(helper, emptyUni, 20), "Empty universal pipe without destination listed as stuck");
            helper.assertFalse(listed(helper, emptyChan, 20), "Empty channel 2 without destination listed as stuck");
            helper.succeed();
        });
    }

    private static boolean listed(GameTestHelper helper, BlockPos pipe, long minTicks) {
        return NetworkManager.get(helper.getLevel()).stuckSides(minTicks).stream()
                .anyMatch(s -> s.pos().equals(pipe) && s.side() == Direction.WEST);
    }
}
