package com.daisychain.gametest;

import com.daisychain.Daisychain;
import com.daisychain.block.BasePipeBlock;
import com.daisychain.block.Distribution;
import com.daisychain.block.PipeDataBlockEntity;
import com.daisychain.block.PipeKind;
import com.daisychain.network.NetworkManager;
import com.daisychain.registry.ModBlocks;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;
import net.minecraftforge.items.IItemHandler;
import net.minecraftforge.items.ItemStackHandler;

/**
 * Step F65 (port of step 139): within one item transfer, destination slots already filled with another item (or seen
 * full) aren't asked again. Big transfers (Nether Star) into chests used to ask the first slot once per stack, the
 * second once per stack but one, and so on. Items must still land in exactly the same slots as before, and still find
 * any room there is.
 */
@GameTestHolder(Daisychain.MOD_ID)
@PrefixGameTestTemplate(false)
public final class SlotMemoryTests {
    private static final String EMPTY = "empty";
    private static final BlockPos A = new BlockPos(1, 1, 2);
    private static final BlockPos B = new BlockPos(5, 1, 2);
    /** Second destination for round robin: north of the middle pipe. */
    private static final BlockPos C = new BlockPos(3, 1, 1);
    private static final Item[] FILL = {Items.COBBLESTONE, Items.DIRT, Items.SAND};
    private static final int NETHER_STAR = 5;

    private SlotMemoryTests() {
    }

    /**
     * The stress test layout in one network: 13 stacks (cobblestone, dirt, sand in turn) moved by one Nether Star
     * transfer into an empty 27-slot inventory. Before step F65 the destination got 104 calls (stack k asked slots
     * 0..k-1 again, then 1 real insert); now 36 (each stack: at most its own item's last slot, the free slot, the
     * real insert). Same slots as before: stack k in slot k.
     */
    @GameTest(template = EMPTY, timeoutTicks = 60)
    public static void bigTransferSkipsFilledSlots(GameTestHelper helper) {
        TestInventories.Counting source = new TestInventories.Counting(27);
        for (int i = 0; i < 13; i++) {
            source.setStackInSlot(i, new ItemStack(FILL[i % 3], 64));
        }
        TestInventories.Counting destination = new TestInventories.Counting(27);
        table(helper, A, source);
        table(helper, B, destination);
        line(helper, A.east(), 3);
        pull(helper, A.east(), NETHER_STAR);
        helper.runAfterDelay(30, () -> {
            close(helper, A, B);
            helper.assertTrue(itemsOnGround(helper) == 0, "Items were dropped at the pipe");
            helper.assertTrue(source.total() == 0, "Source still holds " + source.total());
            helper.assertTrue(destination.total() == 832, "Destination holds " + destination.total() + " (should be 832)");
            for (int i = 0; i < 13; i++) {
                expect(helper, destination, i, FILL[i % 3], 64);
            }
            helper.assertTrue(destination.calls <= 36,
                    "Destination got " + destination.calls + " calls for 13 stacks (should be 36 at most)");
            helper.succeed();
        });
    }

    /**
     * Round robin splits every stack in two, so each destination gets half stacks. The second half of an item must top
     * up the first (vanilla packing: 6 full stacks and a half in each), not start a new slot.
     */
    @GameTest(template = EMPTY, timeoutTicks = 60)
    public static void roundRobinStillPacksStacks(GameTestHelper helper) {
        TestInventories.Counting source = new TestInventories.Counting(27);
        for (int i = 0; i < 13; i++) {
            source.setStackInSlot(i, new ItemStack(FILL[i % 3], 64));
        }
        TestInventories.Counting one = new TestInventories.Counting(27);
        TestInventories.Counting two = new TestInventories.Counting(27);
        table(helper, A, source);
        table(helper, B, one);
        table(helper, C, two);
        line(helper, A.east(), 3);
        pull(helper, A.east(), NETHER_STAR);
        data(helper, A.east()).applySetting(Direction.WEST, PipeDataBlockEntity.SETTING_DISTRIBUTION,
                Distribution.ROUND_ROBIN.ordinal(), PipeKind.ITEMS);
        helper.runAfterDelay(30, () -> {
            close(helper, A, B, C);
            helper.assertTrue(itemsOnGround(helper) == 0, "Items were dropped at the pipe");
            helper.assertTrue(one.total() == 416 && two.total() == 416,
                    "Destinations hold " + one.total() + " and " + two.total() + " (should be 416 each)");
            for (TestInventories.Counting destination : new TestInventories.Counting[]{one, two}) {
                for (int i = 0; i < 6; i++) {
                    expect(helper, destination, i, FILL[i % 3], 64);
                }
                expect(helper, destination, 6, Items.COBBLESTONE, 32);
            }
            helper.succeed();
        });
    }

    /** What one transfer learned is forgotten by the next: a slot emptied in between is filled first, like a hopper. */
    @GameTest(template = EMPTY, timeoutTicks = 120)
    public static void nextTransferStartsAtFirstSlot(GameTestHelper helper) {
        TestInventories.Counting source = new TestInventories.Counting(27);
        source.setStackInSlot(0, new ItemStack(Items.COBBLESTONE, 64));
        source.setStackInSlot(1, new ItemStack(Items.DIRT, 64));
        TestInventories.Counting destination = new TestInventories.Counting(27);
        table(helper, A, source);
        table(helper, B, destination);
        line(helper, A.east(), 3);
        pull(helper, A.east(), NETHER_STAR);
        helper.runAfterDelay(20, () -> {
            expect(helper, destination, 0, Items.COBBLESTONE, 64);
            expect(helper, destination, 1, Items.DIRT, 64);
            destination.setStackInSlot(0, ItemStack.EMPTY); // a player takes the cobblestone out
            source.setStackInSlot(0, new ItemStack(Items.GRAVEL, 64));
        });
        helper.runAfterDelay(60, () -> {
            close(helper, A, B);
            expect(helper, destination, 0, Items.GRAVEL, 64);
            expect(helper, destination, 1, Items.DIRT, 64);
            helper.assertTrue(destination.total() == 128, "Destination holds " + destination.total());
            helper.succeed();
        });
    }

    /**
     * A partial stack of an item in slot 0 is topped up (and only then a new slot is used), and what can't fit stays
     * in the source: same result as before step F65.
     */
    @GameTest(template = EMPTY, timeoutTicks = 60)
    public static void partialStackIsToppedUp(GameTestHelper helper) {
        TestInventories.Counting source = new TestInventories.Counting(27);
        source.setStackInSlot(0, new ItemStack(Items.DIRT, 64));
        source.setStackInSlot(1, new ItemStack(Items.COBBLESTONE, 64));
        source.setStackInSlot(2, new ItemStack(Items.COBBLESTONE, 64));
        TestInventories.Counting destination = new TestInventories.Counting(3);
        destination.setStackInSlot(0, new ItemStack(Items.COBBLESTONE, 10));
        table(helper, A, source);
        table(helper, B, destination);
        line(helper, A.east(), 3);
        pull(helper, A.east(), NETHER_STAR);
        helper.runAfterDelay(30, () -> {
            close(helper, A, B);
            helper.assertTrue(itemsOnGround(helper) == 0, "Items were dropped at the pipe");
            expect(helper, destination, 0, Items.COBBLESTONE, 64);
            expect(helper, destination, 1, Items.DIRT, 64);
            expect(helper, destination, 2, Items.COBBLESTONE, 64);
            helper.assertTrue(source.total() == 10, "Source holds " + source.total() + " (should be 10 cobblestone)");
            helper.succeed();
        });
    }

    /**
     * A slot that took one item may still take another (a void slot, a machine that pulls its input straight in): the
     * slot skipped for the second item is asked after all when nothing else has room. Nothing is refused that fits, and
     * not one transfer later either: both items must go in during the same tick (the same transfer). Port review:
     * without the same-tick check this passed with the second round removed (the next transfer delivered the dirt).
     */
    @GameTest(template = EMPTY, timeoutTicks = 60)
    public static void skippedSlotsStillAskedWhenNeeded(GameTestHelper helper) {
        TestInventories.Counting source = new TestInventories.Counting(27);
        source.setStackInSlot(0, new ItemStack(Items.COBBLESTONE, 64));
        source.setStackInSlot(1, new ItemStack(Items.DIRT, 64));
        VoidSlot destination = new VoidSlot(helper);
        table(helper, A, source);
        table(helper, B, destination);
        line(helper, A.east(), 3);
        pull(helper, A.east(), NETHER_STAR);
        helper.runAfterDelay(30, () -> {
            close(helper, A, B);
            helper.assertTrue(source.total() == 0, "Source still holds " + source.total() + " (the dirt was refused)");
            helper.assertTrue(destination.taken == 128, "Void slot took " + destination.taken + " (should be 128)");
            helper.assertTrue(destination.firstTick == destination.lastTick, "The dirt went in "
                    + (destination.lastTick - destination.firstTick) + " tick(s) after the cobblestone (should be the "
                    + "same transfer)");
            helper.succeed();
        });
    }

    /** One slot that takes anything and keeps nothing. */
    private static final class VoidSlot extends ItemStackHandler {
        private final GameTestHelper helper;
        int taken;
        long firstTick = -1;
        long lastTick = -1;

        VoidSlot(GameTestHelper helper) {
            super(1);
            this.helper = helper;
        }

        @Override
        public ItemStack insertItem(int slot, ItemStack stack, boolean simulate) {
            if (!simulate && !stack.isEmpty()) {
                taken += stack.getCount();
                lastTick = helper.getLevel().getGameTime();
                if (firstTick < 0) {
                    firstTick = lastTick;
                }
            }
            return ItemStack.EMPTY;
        }
    }

    // ---------------------------------------------------------------- helpers

    private static void expect(GameTestHelper helper, TestInventories.Counting inventory, int slot, Item item, int count) {
        ItemStack stack = inventory.peek(slot);
        helper.assertTrue(stack.is(item) && stack.getCount() == count, "Slot " + slot + " holds " + stack.getCount()
                + " " + stack.getItem() + " (should be " + count + " " + item + ")");
    }

    private static void table(GameTestHelper helper, BlockPos pos, IItemHandler inventory) {
        SwitchableInventory.setHandler(helper.absolutePos(pos), inventory);
        helper.setBlock(pos, Blocks.ENCHANTING_TABLE.defaultBlockState());
    }

    private static void close(GameTestHelper helper, BlockPos... tables) {
        for (BlockPos pos : tables) {
            SwitchableInventory.set(helper.absolutePos(pos), false);
        }
    }

    private static void line(GameTestHelper helper, BlockPos first, int length) {
        for (int i = 0; i < length; i++) {
            helper.setBlock(first.east(i), ModBlocks.ITEM_PIPE.get().defaultBlockState());
        }
        for (int i = 0; i < length; i++) {
            BasePipeBlock.refreshArms(helper.getLevel(), helper.absolutePos(first.east(i)));
        }
    }

    private static void pull(GameTestHelper helper, BlockPos pipe, int upgrade) {
        BasePipeBlock.setPullSidesForTest(helper.getLevel(), helper.absolutePos(pipe),
                1 << Direction.WEST.get3DDataValue());
        data(helper, pipe).setUpgradeLevel(Direction.WEST, upgrade);
    }

    private static PipeDataBlockEntity data(GameTestHelper helper, BlockPos pipe) {
        if (helper.getLevel().getBlockEntity(helper.absolutePos(pipe)) instanceof PipeDataBlockEntity data) {
            return data;
        }
        throw new IllegalStateException("No pipe settings at " + pipe);
    }

    private static int itemsOnGround(GameTestHelper helper) {
        AABB area = new AABB(Vec3.atLowerCornerOf(helper.absolutePos(BlockPos.ZERO)),
                Vec3.atLowerCornerOf(helper.absolutePos(new BlockPos(9, 4, 5))));
        return helper.getLevel().getEntitiesOfClass(ItemEntity.class, area).size();
    }

    @GameTest(template = EMPTY, timeoutTicks = 100, batch = "audit")
    public static void farOrderFollowsPriority(GameTestHelper helper) {
        var source = new TestInventories.Counting(1);
        source.setStackInSlot(0, new ItemStack(Items.DIRT, 2));
        var near = new TestInventories.Counting(1);
        var far = new TestInventories.Counting(1);
        table(helper, A, source);
        table(helper, C, near);
        table(helper, B, far);
        line(helper, A.east(), 3);
        pull(helper, A.east(), NETHER_STAR);
        BasePipeBlock.ensureData(helper.getLevel(), helper.absolutePos(C.south()));
        var sender = data(helper, A.east());
        sender.applySetting(Direction.WEST, PipeDataBlockEntity.SETTING_DISTRIBUTION,
                Distribution.FARTHEST.ordinal(), PipeKind.ITEMS);
        sender.applySetting(Direction.WEST, PipeDataBlockEntity.SETTING_BATCH, 1, PipeKind.ITEMS);
        sender.applySetting(Direction.WEST, PipeDataBlockEntity.SETTING_INTERVAL, 40, PipeKind.ITEMS);
        helper.runAfterDelay(20, () -> {
            helper.assertTrue(far.total() == 1 && near.total() == 0, "Far did not start with the distant target");
            data(helper, C.south()).applySetting(Direction.NORTH, PipeDataBlockEntity.SETTING_PRIORITY, 1, PipeKind.ITEMS);
        });
        helper.runAfterDelay(75, () -> {
            close(helper, A, B, C);
            helper.assertTrue(far.total() == 1 && near.total() == 1, "Far used an obsolete priority order");
            helper.succeed();
        });
    }

    @GameTest(template = EMPTY, timeoutTicks = 60, batch = "audit")
    public static void auditRobinPriority(GameTestHelper helper) {
        var source = new TestInventories.Counting(1);
        source.setStackInSlot(0, new ItemStack(Items.DIRT, 1));
        var full = new TestInventories.Counting(1);
        full.setStackInSlot(0, new ItemStack(Items.STONE, 64));
        var open = new TestInventories.Counting(1);
        var low = new TestInventories.Counting(1);
        var fourth = new BlockPos(3, 1, 3);
        table(helper, A, source);
        table(helper, C, full);
        table(helper, fourth, open);
        table(helper, B, low);
        line(helper, A.east(), 3);
        pull(helper, A.east(), NETHER_STAR);
        data(helper, A.east()).applySetting(Direction.WEST, PipeDataBlockEntity.SETTING_DISTRIBUTION,
                Distribution.ROUND_ROBIN.ordinal(), PipeKind.ITEMS);
        BasePipeBlock.ensureData(helper.getLevel(), helper.absolutePos(A.east(2)));
        var middle = data(helper, A.east(2));
        middle.applySetting(Direction.NORTH, PipeDataBlockEntity.SETTING_PRIORITY, 1, PipeKind.ITEMS);
        middle.applySetting(Direction.SOUTH, PipeDataBlockEntity.SETTING_PRIORITY, 1, PipeKind.ITEMS);
        helper.runAfterDelay(30, () -> {
            close(helper, A, B, C, fourth);
            helper.assertTrue(open.total() == 1 && low.total() == 0, "Robin priority test. High open got "
                    + open.total() + ", low got " + low.total() + ", source kept " + source.total());
            helper.succeed();
        });
    }

    @GameTest(template = EMPTY, timeoutTicks = 140, batch = "audit")
    public static void auditFullStorage(GameTestHelper helper) {
        fullStorage(helper, false);
    }

    @GameTest(template = EMPTY, timeoutTicks = 160, batch = "audit")
    public static void auditRobinFullStorage(GameTestHelper helper) {
        fullStorage(helper, true);
    }

    private static void fullStorage(GameTestHelper helper, boolean robin) {
        var source = new TestInventories.Counting(1);
        source.setStackInSlot(0, new ItemStack(Items.DIRT, 1));
        var near = new TestInventories.Counting(4096);
        var other = new TestInventories.Counting(4096);
        for (int i = 0; i < 4096; i++) {
            near.setStackInSlot(i, new ItemStack(Items.STONE, 64));
            other.setStackInSlot(i, new ItemStack(Items.STONE, 64));
        }
        var far = new TestInventories.Counting(1);
        var fourth = new BlockPos(3, 1, 3);
        table(helper, A, source);
        table(helper, C, near);
        table(helper, fourth, other);
        table(helper, B, far);
        line(helper, A.east(), 3);
        pull(helper, A.east(), NETHER_STAR);
        if (robin) {
            data(helper, A.east()).applySetting(Direction.WEST, PipeDataBlockEntity.SETTING_DISTRIBUTION,
                    Distribution.ROUND_ROBIN.ordinal(), PipeKind.ITEMS);
        }
        helper.runAfterDelay(120, () -> {
            close(helper, A, B, C, fourth);
            helper.assertTrue(far.total() == 1 && source.total() == 0 && near.calls == 4096 && other.calls == 4096,
                    "Expected one sweep each, got " + near.calls + " and " + other.calls + ", delivered " + far.total());
            helper.succeed();
        });
    }

    @GameTest(template = EMPTY, timeoutTicks = 100, batch = "audit")
    public static void robinExactBudget(GameTestHelper helper) {
        var source = new TestInventories.Counting(1);
        source.setStackInSlot(0, new ItemStack(Items.DIRT));
        // One source lookup and 2047 rejected inserts consume the default call budget exactly.
        var near = new TestInventories.Counting(2047);
        for (int i = 0; i < 2047; i++) {
            near.setStackInSlot(i, new ItemStack(Items.STONE, 64));
        }
        var far = new TestInventories.Counting(1);
        table(helper, A, source);
        table(helper, C, near);
        table(helper, B, far);
        line(helper, A.east(), 3);
        pull(helper, A.east(), NETHER_STAR);
        data(helper, A.east()).applySetting(Direction.WEST, PipeDataBlockEntity.SETTING_DISTRIBUTION,
                Distribution.ROUND_ROBIN.ordinal(), PipeKind.ITEMS);
        BasePipeBlock.ensureData(helper.getLevel(), helper.absolutePos(C.south()));
        data(helper, C.south()).applySetting(Direction.NORTH, PipeDataBlockEntity.SETTING_PRIORITY, 1, PipeKind.ITEMS);
        helper.runAfterDelay(60, () -> {
            close(helper, A, B, C);
            helper.assertTrue(far.total() == 1 && near.calls == 2047, "Near calls " + near.calls + ", delivered " + far.total());
            helper.succeed();
        });
    }

    @GameTest(template = EMPTY, timeoutTicks = 80, batch = "audit")
    public static void keepAboveIntegerLimit(GameTestHelper helper) {
        var source = new TestInventories.Counting(3);
        source.setStackInSlot(0, new ItemStack(Items.DIRT, 8));
        source.setStackInSlot(1, new ItemStack(Items.DIRT, 1_500_000_000));
        source.setStackInSlot(2, new ItemStack(Items.DIRT, 1_500_000_000));
        var target = new TestInventories.Counting(1);
        table(helper, A, source);
        table(helper, B, target);
        line(helper, A.east(), 3);
        pull(helper, A.east(), NETHER_STAR);
        var sender = data(helper, A.east());
        sender.applySetting(Direction.WEST, PipeDataBlockEntity.SETTING_KEEP, 10, PipeKind.ITEMS);
        sender.applySetting(Direction.WEST, PipeDataBlockEntity.SETTING_BATCH, 1, PipeKind.ITEMS);
        sender.applySetting(Direction.WEST, PipeDataBlockEntity.SETTING_INTERVAL, 100, PipeKind.ITEMS);
        helper.runAfterDelay(40, () -> {
            close(helper, A, B);
            helper.assertTrue(target.total() == 1, "Keep blocked an overstocked source");
            helper.succeed();
        });
    }

    @GameTest(template = EMPTY, timeoutTicks = 80, batch = "audit")
    public static void queuedPulseSurvivesResort(GameTestHelper helper) {
        var source = new TestInventories.Counting(1);
        source.setStackInSlot(0, new ItemStack(Items.DIRT, 8));
        var target = new TestInventories.Counting(1);
        table(helper, A, source);
        table(helper, B, target);
        line(helper, A.east(), 3);
        pull(helper, A.east(), 0); // 20 ticks between sends. Pulse ignores the 60-tick setting.
        var sender = data(helper, A.east());
        sender.applySetting(Direction.WEST, PipeDataBlockEntity.SETTING_BATCH, 1, PipeKind.ITEMS);
        sender.applySetting(Direction.WEST, PipeDataBlockEntity.SETTING_INTERVAL, 60, PipeKind.ITEMS);
        sender.applySetting(Direction.WEST, PipeDataBlockEntity.SETTING_REDSTONE,
                com.daisychain.block.RedstoneMode.PULSE.ordinal(), PipeKind.ITEMS);
        BasePipeBlock.ensureData(helper.getLevel(), helper.absolutePos(B.west()));
        var signal = A.east().above();
        helper.runAfterDelay(10, () -> helper.setBlock(signal, Blocks.REDSTONE_BLOCK.defaultBlockState()));
        helper.runAfterDelay(13, () -> helper.setBlock(signal, Blocks.AIR.defaultBlockState()));
        helper.runAfterDelay(16, () -> helper.setBlock(signal, Blocks.REDSTONE_BLOCK.defaultBlockState()));
        helper.runAfterDelay(18, () -> data(helper, B.west()).applySetting(
                Direction.EAST, PipeDataBlockEntity.SETTING_PRIORITY, 1, PipeKind.ITEMS));
        helper.runAfterDelay(24, () -> helper.assertTrue(target.total() == 1, "Pulse count before cooldown " + target.total()));
        helper.runAfterDelay(48, () -> {
            close(helper, A, B);
            helper.assertTrue(target.total() == 2, "Expected one send per pulse, got " + target.total());
            helper.succeed();
        });
    }

    @GameTest(template = EMPTY, timeoutTicks = 80, batch = "audit")
    public static void fillAboveIntegerLimit(GameTestHelper helper) {
        var source = new TestInventories.Counting(1);
        source.setStackInSlot(0, new ItemStack(Items.DIRT, 8));
        var target = new TestInventories.Counting(3);
        target.setStackInSlot(0, new ItemStack(Items.DIRT, Integer.MAX_VALUE));
        target.setStackInSlot(1, new ItemStack(Items.DIRT, Integer.MAX_VALUE));
        table(helper, A, source);
        table(helper, B, target);
        line(helper, A.east(), 3);
        pull(helper, A.east(), NETHER_STAR);
        data(helper, A.east()).applySetting(Direction.WEST, PipeDataBlockEntity.SETTING_FILL, 1, PipeKind.ITEMS);
        helper.runAfterDelay(40, () -> {
            close(helper, A, B);
            helper.assertTrue(source.total() == 8, "Sent into overstocked inventory, left " + source.total());
            helper.succeed();
        });
    }

    @GameTest(template = EMPTY, timeoutTicks = 80, batch = "audit")
    public static void auditSendEvery(GameTestHelper helper) {
        var source = new TestInventories.Counting(1);
        source.setStackInSlot(0, new ItemStack(Items.DIRT, 64));
        var target = new TestInventories.Counting(1);
        table(helper, A, source);
        table(helper, B, target);
        line(helper, A.east(), 3);
        pull(helper, A.east(), NETHER_STAR);
        var sender = data(helper, A.east());
        sender.applySetting(Direction.WEST, PipeDataBlockEntity.SETTING_INTERVAL, 100, PipeKind.ITEMS);
        sender.applySetting(Direction.WEST, PipeDataBlockEntity.SETTING_BATCH, 1, PipeKind.ITEMS);
        BasePipeBlock.ensureData(helper.getLevel(), helper.absolutePos(B.west()));
        helper.runAfterDelay(20, () -> {
            helper.assertTrue(target.total() == 1, "Setup expected a single item by tick 20, got " + target.total());
            data(helper, B.west()).applySetting(Direction.EAST, PipeDataBlockEntity.SETTING_PRIORITY, 1, PipeKind.ITEMS);
        });
        helper.runAfterDelay(50, () -> {
            close(helper, A, B);
            helper.assertTrue(target.total() == 1, "Batch 1 every 100 ticks sent " + target.total() + " by tick 50 after a priority change");
            helper.succeed();
        });
    }

    /**
     * Step F131: a big storage whose first 3,000 slots are full, behind a pipe that is woken every tick (here
     * through the settings path; a redstone clock on another destination does the same). Each transfer runs out
     * of calls before slot 3,000, and a wake drops the pull side's saved place, so the storage's own slot hint has
     * to move on to where the scan stopped or the empty slots are never reached.
     */
    @GameTest(template = EMPTY, timeoutTicks = 100, batch = "audit")
    public static void bigStorageReachedThroughWakes(GameTestHelper helper) {
        var source = new TestInventories.Counting(1);
        source.setStackInSlot(0, new ItemStack(Items.DIRT, 1));
        var big = new TestInventories.Counting(4096);
        for (int i = 0; i < 3000; i++) {
            big.setStackInSlot(i, new ItemStack(Items.STONE, 64));
        }
        table(helper, A, source);
        table(helper, B, big);
        line(helper, A.east(), 3);
        pull(helper, A.east(), NETHER_STAR);
        BlockPos pipe = helper.absolutePos(A.east());
        for (int t = 1; t < 90; t++) { // still waking when checked
            helper.runAfterDelay(t, () -> NetworkManager.get(helper.getLevel()).wakeExtractor(pipe));
        }
        helper.runAfterDelay(60, () -> {
            close(helper, A, B);
            helper.assertTrue(source.total() == 0 && big.total() == 3000 * 64 + 1,
                    "The dirt never reached the empty slots past 3000 (" + big.calls + " calls on the storage)");
            helper.succeed();
        });
    }
}
