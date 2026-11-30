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
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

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
     * Step 200: Jade's "Last 10 s" line. A side that has been moving cobblestone reports some for the last full 10 s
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
}
