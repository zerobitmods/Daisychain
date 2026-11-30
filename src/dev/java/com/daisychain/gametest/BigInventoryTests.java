package com.daisychain.gametest;

import com.daisychain.Daisychain;
import com.daisychain.block.BasePipeBlock;
import com.daisychain.block.PipeDataBlockEntity;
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
import net.neoforged.neoforge.items.IItemHandler;

/**
 * Step 188: a destination with thousands of slots (a big modded storage) must stop at the per-transfer call limit
 * (max_handler_calls_per_transfer, 2,048 by default) like everything else, and still reach its last slots over the
 * next transfers. Before, the slot scan inside one destination never looked at the limit.
 */
@GameTestHolder(Daisychain.MOD_ID)
@PrefixGameTestTemplate(false)
public final class BigInventoryTests {
    private static final String EMPTY = "empty";

    private BigInventoryTests() {
    }

    /** 4,096 slots full of dirt except the last, which is empty. Counts insert calls until reset. */
    private static final class AlmostFull implements IItemHandler {
        static final int SLOTS = 4_096;
        ItemStack last = ItemStack.EMPTY;
        int calls;
        int totalCalls;
        boolean full; // the last slot is taken too

        @Override
        public int getSlots() {
            return SLOTS;
        }

        @Override
        public ItemStack getStackInSlot(int slot) {
            return slot == SLOTS - 1 ? last : new ItemStack(Items.DIRT, 64);
        }

        @Override
        public ItemStack insertItem(int slot, ItemStack stack, boolean simulate) {
            calls++;
            totalCalls++;
            if (full || slot != SLOTS - 1 || stack.isEmpty()) {
                return stack;
            }
            if (!last.isEmpty() && !ItemStack.isSameItemSameComponents(last, stack)) {
                return stack;
            }
            int room = 64 - last.getCount();
            int take = Math.min(room, stack.getCount());
            if (!simulate && take > 0) {
                last = stack.copyWithCount(last.getCount() + take);
            }
            return stack.copyWithCount(stack.getCount() - take);
        }

        @Override
        public ItemStack extractItem(int slot, int amount, boolean simulate) {
            return ItemStack.EMPTY;
        }

        @Override
        public int getSlotLimit(int slot) {
            return 64;
        }

        @Override
        public boolean isItemValid(int slot, ItemStack stack) {
            return true;
        }
    }

    @GameTest(template = EMPTY, timeoutTicks = 200)
    public static void bigDestinationKeepsToCallLimit(GameTestHelper helper) {
        BlockPos source = new BlockPos(1, 1, 2);
        BlockPos table = new BlockPos(5, 1, 2);
        AlmostFull big = new AlmostFull();
        SwitchableInventory.setHandler(helper.absolutePos(table), big);
        helper.setBlock(table, Blocks.ENCHANTING_TABLE.defaultBlockState());
        helper.setBlock(source, Blocks.CHEST.defaultBlockState());
        if (helper.getLevel().getBlockEntity(helper.absolutePos(source)) instanceof ChestBlockEntity chest) {
            chest.setItem(0, new ItemStack(Items.COBBLESTONE, 64));
        }
        for (int x = 2; x <= 4; x++) {
            helper.setBlock(new BlockPos(x, 1, 2), ModBlocks.ITEM_PIPE.get().defaultBlockState());
        }
        for (int x = 2; x <= 4; x++) {
            BasePipeBlock.refreshArms(helper.getLevel(), helper.absolutePos(new BlockPos(x, 1, 2)));
        }
        BlockPos pull = helper.absolutePos(new BlockPos(2, 1, 2));
        BasePipeBlock.setPullSidesForTest(helper.getLevel(), pull, 1 << Direction.WEST.get3DDataValue());
        if (helper.getLevel().getBlockEntity(pull) instanceof PipeDataBlockEntity data) {
            data.setUpgradeLevel(Direction.WEST, 3); // diamond: a transfer every tick
        }
        int limit = 2_048 + 8; // the per-transfer limit, plus the few calls after the last check
        helper.onEachTick(() -> {
            int calls = big.calls;
            big.calls = 0;
            if (calls > limit) {
                SwitchableInventory.set(helper.absolutePos(table), false);
                helper.fail("One tick asked the big destination " + calls + " times (limit 2,048 per transfer)");
            }
        });
        helper.succeedWhen(() -> {
            helper.assertTrue(big.last.getCount() > 0, "The last slot was never reached");
            SwitchableInventory.set(helper.absolutePos(table), false);
        });
    }

    /**
     * The same destination with no free slot at all: a scan that stops at the call limit can never finish a round, so
     * it must not cost the limit every tick. Waiting items make the side wait (blocked_wait_ticks) like any side whose
     * destinations refuse, so 200 ticks cost about one try per second. Before step 188 each try asked all 4,096 slots.
     */
    @GameTest(template = EMPTY, timeoutTicks = 260)
    public static void fullBigDestinationWaits(GameTestHelper helper) {
        BlockPos source = new BlockPos(1, 1, 2);
        BlockPos table = new BlockPos(5, 1, 2);
        AlmostFull big = new AlmostFull();
        big.full = true;
        SwitchableInventory.setHandler(helper.absolutePos(table), big);
        helper.setBlock(table, Blocks.ENCHANTING_TABLE.defaultBlockState());
        helper.setBlock(source, Blocks.CHEST.defaultBlockState());
        if (helper.getLevel().getBlockEntity(helper.absolutePos(source)) instanceof ChestBlockEntity chest) {
            chest.setItem(0, new ItemStack(Items.COBBLESTONE, 64));
        }
        for (int x = 2; x <= 4; x++) {
            helper.setBlock(new BlockPos(x, 1, 2), ModBlocks.ITEM_PIPE.get().defaultBlockState());
        }
        for (int x = 2; x <= 4; x++) {
            BasePipeBlock.refreshArms(helper.getLevel(), helper.absolutePos(new BlockPos(x, 1, 2)));
        }
        BlockPos pull = helper.absolutePos(new BlockPos(2, 1, 2));
        BasePipeBlock.setPullSidesForTest(helper.getLevel(), pull, 1 << Direction.WEST.get3DDataValue());
        if (helper.getLevel().getBlockEntity(pull) instanceof PipeDataBlockEntity data) {
            data.setUpgradeLevel(Direction.WEST, 3);
        }
        helper.runAfterDelay(20, () -> big.totalCalls = 0); // after the first tries (backoff 1, 2, 4, 8 ticks)
        helper.runAfterDelay(220, () -> {
            SwitchableInventory.set(helper.absolutePos(table), false);
            // 200 ticks at one try per 20 ticks, at most 2,048 calls each: about 20,000. Every tick would be 400,000.
            helper.assertTrue(big.totalCalls <= 30_000, "200 ticks cost " + big.totalCalls + " calls on a full destination");
            helper.succeed();
        });
    }
}
