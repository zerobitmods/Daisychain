package com.daisychain.gametest;

import com.daisychain.Daisychain;
import com.daisychain.block.BasePipeBlock;
import com.daisychain.block.PipeKind;
import com.daisychain.network.NetworkManager;
import com.daisychain.network.SideStatus;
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
import net.minecraftforge.items.ItemStackHandler;

/**
 * Step F114 (Forge only, council review 2026-11-30): a pull side asleep with nothing to pull from, a settings change
 * (a general wake) and, before the side runs again, the block next to it starts offering items and tells its neighbors
 * once (as a Mekanism multiblock does when it forms). The side must pull: before F114 its cache still said "nothing
 * here", the notice found no sleeping side to wake, and the side went back to sleep for good.
 */
@GameTestHolder(Daisychain.MOD_ID)
@PrefixGameTestTemplate(false)
public final class WakeTests {
    private static final String EMPTY = "empty";
    private static final BlockPos TABLE = new BlockPos(1, 1, 2);
    private static final BlockPos PIPE = new BlockPos(2, 1, 2);
    private static final BlockPos CHEST = new BlockPos(3, 1, 2);

    private WakeTests() {
    }

    @GameTest(template = EMPTY, timeoutTicks = 120)
    public static void sleepingSideSeesSourceAfterWakeAndNotice(GameTestHelper helper) {
        BlockPos table = helper.absolutePos(TABLE);
        BlockPos pipe = helper.absolutePos(PIPE);
        SwitchableInventory.set(table, false); // offers nothing yet
        helper.setBlock(TABLE, Blocks.ENCHANTING_TABLE.defaultBlockState());
        helper.setBlock(CHEST, Blocks.CHEST.defaultBlockState());
        helper.setBlock(PIPE, ModBlocks.ITEM_PIPE.get().defaultBlockState());
        BasePipeBlock.refreshArms(helper.getLevel(), pipe);
        BasePipeBlock.setPullSidesForTest(helper.getLevel(), pipe, 1 << Direction.WEST.get3DDataValue());
        boolean[] done = {false};
        helper.onEachTick(() -> {
            if (done[0]) {
                return;
            }
            NetworkManager manager = NetworkManager.getExisting(helper.getLevel());
            if (manager == null || manager.sideStatus(pipe, Direction.WEST, PipeKind.ITEMS) != SideStatus.NO_SOURCE) {
                return;
            }
            done[0] = true;
            manager.wakeExtractor(pipe); // a settings change: the general wake
            ItemStackHandler items = new ItemStackHandler(1);
            items.setStackInSlot(0, new ItemStack(Items.COBBLESTONE, 64));
            SwitchableInventory.setHandler(table, items); // the block starts offering items ...
            helper.getLevel().neighborChanged(pipe, Blocks.ENCHANTING_TABLE, table); // ... and says so once
        });
        helper.succeedWhen(() -> {
            helper.assertTrue(done[0], "Setup: the side never slept with nothing to pull from");
            int count = 0;
            if (helper.getLevel().getBlockEntity(helper.absolutePos(CHEST)) instanceof ChestBlockEntity chest) {
                for (int i = 0; i < chest.getContainerSize(); i++) {
                    count += chest.getItem(i).getCount();
                }
            }
            helper.assertTrue(count > 0, "Nothing arrived in the chest (the side kept sleeping)");
            SwitchableInventory.set(table, false);
        });
    }
}
