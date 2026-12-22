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

    /**
     * An empty tank is looked at every 10 ticks (max_empty_wait_ticks). Once it has fluid and only the destination is
     * full, the tries come every 4 ticks (max_backoff_multiplier) again. Before, the side kept the longer wait.
     */
    @GameTest(template = EMPTY, timeoutTicks = 160)
    public static void blockedTankDoesNotKeepTheEmptyWait(GameTestHelper helper) {
        java.util.List<Long> tries = new java.util.ArrayList<>();
        var source = new net.minecraftforge.fluids.capability.templates.FluidTank(4_000) {
            @Override
            public net.minecraftforge.fluids.FluidStack getFluidInTank(int tank) {
                tries.add(helper.getLevel().getGameTime());
                return super.getFluidInTank(tank);
            }
        };
        var full = new net.minecraftforge.fluids.capability.templates.FluidTank(1_000);
        var water = new net.minecraftforge.fluids.FluidStack(net.minecraft.world.level.material.Fluids.WATER, 1_000);
        full.setFluid(water.copy());
        FluidTestHandlers.put(helper.absolutePos(TABLE), source);
        FluidTestHandlers.put(helper.absolutePos(CHEST), full);
        helper.setBlock(TABLE, Blocks.OAK_SIGN.defaultBlockState());
        helper.setBlock(CHEST, Blocks.OAK_SIGN.defaultBlockState());
        helper.setBlock(PIPE, ModBlocks.FLUID_PIPE.get().defaultBlockState());
        BlockPos pipe = helper.absolutePos(PIPE);
        BasePipeBlock.refreshArms(helper.getLevel(), pipe);
        BasePipeBlock.setPullSidesForTest(helper.getLevel(), pipe, 1 << Direction.WEST.get3DDataValue());
        ((com.daisychain.block.PipeDataBlockEntity) helper.getLevel().getBlockEntity(pipe))
                .setUpgradeLevel(Direction.WEST, 5); // a try every tick, but for the waits
        helper.runAfterDelay(60, () -> source.setFluid(water.copy()));
        helper.runAfterDelay(120, () -> {
            FluidTestHandlers.remove(helper.absolutePos(TABLE));
            FluidTestHandlers.remove(helper.absolutePos(CHEST));
            int n = tries.size();
            int wait = com.daisychain.config.DaisychainConfig.MAX_IDLE_BACKOFF.get();
            helper.assertTrue(n > 3 && tries.get(n - 1) - tries.get(n - 2) == wait
                    && tries.get(n - 2) - tries.get(n - 3) == wait, "Expected " + wait
                    + " ticks between tries with a full destination, got " + tries);
            helper.succeed();
        });
    }
}
