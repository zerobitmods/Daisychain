package com.daisychain.gametest;

import com.daisychain.block.BasePipeBlock;
import com.daisychain.block.Distribution;
import com.daisychain.block.PipeDataBlockEntity;
import com.daisychain.block.PipeKind;
import com.daisychain.command.StressTestEnergy;
import com.daisychain.filter.ItemFilter;
import com.daisychain.filter.MatchMode;
import com.daisychain.item.CopierSessions;
import com.daisychain.item.SettingsCopierItem;
import com.daisychain.network.NetworkManager;
import com.daisychain.registry.ModBlocks;
import com.daisychain.registry.ModItems;
import com.mojang.authlib.GameProfile;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.LayeredCauldronBlock;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.common.util.FakePlayerFactory;
import net.neoforged.neoforge.fluids.FluidStack;
import net.neoforged.neoforge.transfer.ResourceHandler;
import net.neoforged.neoforge.transfer.energy.EnergyHandler;
import net.neoforged.neoforge.transfer.fluid.FluidResource;
import net.neoforged.neoforge.transfer.fluid.FluidStacksResourceHandler;
import net.neoforged.neoforge.transfer.item.ItemResource;
import net.neoforged.neoforge.transfer.item.ItemStacksResourceHandler;
import net.neoforged.neoforge.transfer.transaction.Transaction;
import net.neoforged.neoforge.transfer.transaction.TransactionContext;

import java.util.UUID;

/**
 * How things move next to awkward blocks: handlers that throw while they are only being read, cauldrons (whole buckets
 * only), and the counting behind Keep, Fill and Max stock.
 * Layout: the source at (1,1,2), pipes from (2,1,2) eastwards, the first one pulling west.
 */
public final class MoveRuleTests {
    private static final String EMPTY = "empty";
    private static final Direction WEST = Direction.WEST;
    private static final BlockPos SOURCE = new BlockPos(1, 1, 2);
    private static final BlockPos FIRST = new BlockPos(2, 1, 2);
    /** South of the middle pipe: nearer to the pull side than FAR. */
    private static final BlockPos NEAR = new BlockPos(3, 1, 3);
    private static final BlockPos FAR = new BlockPos(5, 1, 2);

    private MoveRuleTests() {
    }

    /** Pipes from (2,1,2) to (last,1,2), the first pulling west with this upgrade. Place their neighbors first. */
    private static PipeDataBlockEntity pipes(GameTestHelper helper, Block pipe, int last, int upgrade) {
        for (int x = 2; x <= last; x++) {
            helper.setBlock(new BlockPos(x, 1, 2), pipe.defaultBlockState());
        }
        for (int x = 2; x <= last; x++) {
            BasePipeBlock.refreshArms(helper.getLevel(), helper.absolutePos(new BlockPos(x, 1, 2)));
        }
        BlockPos pull = helper.absolutePos(FIRST);
        BasePipeBlock.setPullSidesForTest(helper.getLevel(), pull, 1 << WEST.get3DDataValue());
        PipeDataBlockEntity data = (PipeDataBlockEntity) helper.getLevel().getBlockEntity(pull);
        data.setUpgradeLevel(WEST, upgrade);
        return data;
    }

    private static void sendTo(PipeDataBlockEntity data, Distribution mode) {
        data.applySetting(WEST, PipeDataBlockEntity.SETTING_DISTRIBUTION, mode.ordinal(), data.kind().resource());
    }

    private static PipeDataBlockEntity settings(GameTestHelper helper, BlockPos pipe) {
        BlockPos at = helper.absolutePos(pipe);
        BasePipeBlock.ensureData(helper.getLevel(), at);
        return (PipeDataBlockEntity) helper.getLevel().getBlockEntity(at);
    }

    private static void table(GameTestHelper helper, BlockPos pos, ResourceHandler<ItemResource> handler) {
        SwitchableInventory.setHandler(helper.absolutePos(pos), handler);
        helper.setBlock(pos, Blocks.ENCHANTING_TABLE.defaultBlockState());
    }

    /** One tank of this size holding this much water. */
    private static class Water extends FluidStacksResourceHandler {
        Water(int capacity, int amount) {
            super(1, capacity);
            if (amount > 0) {
                set(0, FluidResource.of(new FluidStack(Fluids.WATER, 1)), amount);
            }
        }

        int amount() {
            return getAmountAsInt(0);
        }
    }

    private static void tank(GameTestHelper helper, BlockPos pos, Water tank) {
        FluidTestHandlers.put(helper.absolutePos(pos), tank);
        helper.setBlock(pos, Blocks.OAK_SIGN.defaultBlockState());
    }

    private static Container barrel(GameTestHelper helper, BlockPos pos) {
        helper.setBlock(pos, Blocks.BARREL.defaultBlockState());
        return (Container) helper.getLevel().getBlockEntity(helper.absolutePos(pos));
    }

    private static int cobble(GameTestHelper helper, BlockPos pos) {
        return ((Container) helper.getLevel().getBlockEntity(helper.absolutePos(pos))).countItem(Items.COBBLESTONE);
    }

    private static int total(ItemStacksResourceHandler inventory) {
        int total = 0;
        for (int i = 0; i < inventory.size(); i++) {
            total += inventory.getAmountAsInt(i);
        }
        return total;
    }

    private static ItemStacksResourceHandler stacks(int slots, ItemStack... contents) {
        ItemStacksResourceHandler handler = new ItemStacksResourceHandler(slots);
        for (int i = 0; i < contents.length; i++) {
            handler.set(i, ItemResource.of(contents[i]), contents[i].getCount());
        }
        return handler;
    }

    // ---------------------------------------------------------------- handlers that throw while they are read

    /** An inventory that throws as soon as anyone asks how big it is. */
    private static final class ThrowsWhenRead extends ItemStacksResourceHandler {
        int asked;

        ThrowsWhenRead() {
            super(1);
        }

        @Override
        public int size() {
            asked++;
            throw new IllegalStateException("test handler: throws when read");
        }
    }

    /**
     * The nearest destination throws on a plain size(): it is left alone and the chest behind it still gets the
     * items. Before, the exception ended the side's whole run every time, so nothing behind it got anything.
     */
    @GameTest(template = EMPTY, timeoutTicks = 100)
    public static void destinationThatThrowsWhenReadIsSkipped(GameTestHelper helper) {
        throwsWhenRead(helper, 0);
    }

    /** The same while it is counted for Fill destination to. */
    @GameTest(template = EMPTY, timeoutTicks = 100)
    public static void destinationThatThrowsWhenCountedIsSkipped(GameTestHelper helper) {
        throwsWhenRead(helper, 1_000);
    }

    private static void throwsWhenRead(GameTestHelper helper, int fill) {
        ThrowsWhenRead bad = new ThrowsWhenRead();
        table(helper, NEAR, bad);
        barrel(helper, SOURCE).setItem(0, new ItemStack(Items.COBBLESTONE, 64));
        barrel(helper, FAR);
        PipeDataBlockEntity data = pipes(helper, ModBlocks.ITEM_PIPE.get(), 4, 5);
        sendTo(data, Distribution.NEAREST);
        data.applySetting(WEST, PipeDataBlockEntity.SETTING_FILL, fill, PipeKind.ITEMS);
        helper.succeedWhen(() -> {
            helper.assertTrue(bad.asked > 0, "The throwing destination was never tried");
            helper.assertTrue(cobble(helper, FAR) == 64, "The far barrel has " + cobble(helper, FAR));
            SwitchableInventory.set(helper.absolutePos(NEAR), false);
        });
    }

    /** The nearest block's capability lookup itself throws (its mod's provider, not its handler). */
    @GameTest(template = EMPTY, timeoutTicks = 100)
    public static void destinationWhoseLookupThrowsIsSkipped(GameTestHelper helper) {
        table(helper, NEAR, new ItemStacksResourceHandler(1));
        Container source = barrel(helper, SOURCE);
        barrel(helper, FAR);
        PipeDataBlockEntity data = pipes(helper, ModBlocks.ITEM_PIPE.get(), 4, 5);
        sendTo(data, Distribution.NEAREST);
        BlockPos near = helper.absolutePos(NEAR);
        // Nothing to send yet, so no transfer has looked the destinations up; the arms are drawn already.
        helper.runAfterDelay(5, () -> {
            SwitchableInventory.breakLookup(near, true);
            source.setItem(0, new ItemStack(Items.COBBLESTONE, 64));
        });
        helper.runAfterDelay(60, () -> {
            SwitchableInventory.breakLookup(near, false);
            SwitchableInventory.set(near, false);
            helper.assertTrue(cobble(helper, FAR) == 64, "The far barrel has " + cobble(helper, FAR));
            helper.succeed();
        });
    }

    /** The same block changes or its chunk loads: the pipe looks at its arms again, and the arm stays as it was. */
    @GameTest(template = EMPTY, timeoutTicks = 100)
    public static void armNextToABrokenLookupStays(GameTestHelper helper) {
        table(helper, NEAR, new ItemStacksResourceHandler(1));
        pipes(helper, ModBlocks.ITEM_PIPE.get(), 4, 5);
        BlockPos near = helper.absolutePos(NEAR);
        BlockPos pipe = near.relative(Direction.NORTH);
        var level = helper.getLevel();
        helper.runAfterDelay(5, () -> {
            helper.assertTrue(level.getBlockState(pipe).getValue(BasePipeBlock.propertyFor(Direction.SOUTH))
                    == com.daisychain.block.SideState.CONNECTED, "Setup: no arm toward the block");
            SwitchableInventory.breakLookup(near, true);
            BasePipeBlock.refreshArms(level, pipe);
            level.scheduleTick(pipe, level.getBlockState(pipe).getBlock(), 1);
        });
        helper.runAfterDelay(20, () -> {
            var arm = level.getBlockState(pipe).getValue(BasePipeBlock.propertyFor(Direction.SOUTH));
            SwitchableInventory.breakLookup(near, false);
            SwitchableInventory.set(near, false);
            helper.assertTrue(arm == com.daisychain.block.SideState.CONNECTED,
                    "The arm toward the broken block is " + arm);
            helper.succeed();
        });
    }

    /** A tank that throws while it is counted for Fill destination to. */
    @GameTest(template = EMPTY, timeoutTicks = 100)
    public static void tankThatThrowsWhenCountedIsSkipped(GameTestHelper helper) {
        Water source = new Water(4_000, 4_000);
        Water far = new Water(64_000, 0);
        tank(helper, SOURCE, source);
        tank(helper, NEAR, new Water(64_000, 0) {
            @Override
            public FluidResource getResource(int index) {
                throw new IllegalStateException("test tank: throws when read");
            }
        });
        tank(helper, FAR, far);
        PipeDataBlockEntity data = pipes(helper, ModBlocks.FLUID_PIPE.get(), 4, 5);
        sendTo(data, Distribution.NEAREST);
        data.applySetting(WEST, PipeDataBlockEntity.SETTING_FILL, 50_000, PipeKind.FLUIDS);
        helper.runAfterDelay(60, () -> {
            for (BlockPos pos : new BlockPos[]{SOURCE, NEAR, FAR}) {
                FluidTestHandlers.remove(helper.absolutePos(pos));
            }
            helper.assertTrue(far.amount() == 4_000, "The far tank got " + far.amount());
            helper.succeed();
        });
    }

    /**
     * Energy pushed into a pull side, split between a sink and a battery that throws while it is counted: the battery
     * is left alone and the push still goes through. Before, every push on such a line was refused.
     */
    @GameTest(template = EMPTY, timeoutTicks = 60)
    public static void pushGoesPastABatteryThatThrows(GameTestHelper helper) {
        helper.setBlock(SOURCE, Blocks.STONE.defaultBlockState());
        helper.setBlock(NEAR, Blocks.LECTERN.defaultBlockState()); // counting dev sink
        FluidTestHandlers.putEnergy(helper.absolutePos(FAR), new BatteryThatThrows());
        helper.setBlock(FAR, Blocks.OAK_SIGN.defaultBlockState());
        PipeDataBlockEntity data = pipes(helper, ModBlocks.energyPipes()[0], 4, 0);
        data.applySetting(WEST, PipeDataBlockEntity.SETTING_FILL, 1_000_000, PipeKind.ENERGY_RES);
        helper.runAfterDelay(10, () -> {
            int taken;
            try (Transaction transaction = Transaction.openRoot()) {
                taken = NetworkManager.get(helper.getLevel()).receivePushedEnergy(helper.absolutePos(FIRST), WEST,
                        1_000, transaction);
                transaction.commit();
            }
            FluidTestHandlers.remove(helper.absolutePos(FAR));
            long got = StressTestEnergy.received(helper.getLevel().getBlockEntity(helper.absolutePos(NEAR)));
            helper.assertTrue(taken == 1_000 && got == taken, "The pushing block was told " + taken
                    + " FE were taken, the sink got " + got + " (should be 1000)");
            helper.succeed();
        });
    }

    /** Takes energy, but throws when asked how much it holds. */
    private static final class BatteryThatThrows implements EnergyHandler {
        @Override
        public long getAmountAsLong() {
            throw new IllegalStateException("test battery: throws when read");
        }

        @Override
        public long getCapacityAsLong() {
            return 1_000_000;
        }

        @Override
        public int insert(int amount, TransactionContext transaction) {
            return amount;
        }

        @Override
        public int extract(int amount, TransactionContext transaction) {
            return 0;
        }
    }

    // ---------------------------------------------------------------- cauldrons: whole buckets only

    /** Robin out of a cauldron into two tanks: half a bucket each is no move at all, so one of them gets the bucket. */
    @GameTest(template = EMPTY, timeoutTicks = 100)
    public static void robinEmptiesACauldron(GameTestHelper helper) {
        helper.setBlock(SOURCE, Blocks.WATER_CAULDRON.defaultBlockState().setValue(LayeredCauldronBlock.LEVEL, 3));
        Water near = new Water(8_000, 0);
        Water far = new Water(8_000, 0);
        tank(helper, NEAR, near);
        tank(helper, FAR, far);
        PipeDataBlockEntity data = pipes(helper, ModBlocks.FLUID_PIPE.get(), 4, 0);
        sendTo(data, Distribution.ROUND_ROBIN);
        helper.succeedWhen(() -> {
            helper.assertBlockPresent(Blocks.CAULDRON, SOURCE);
            helper.assertTrue(near.amount() + far.amount() == 1_000,
                    "Near " + near.amount() + " mB, far " + far.amount() + " mB");
            FluidTestHandlers.remove(helper.absolutePos(NEAR));
            FluidTestHandlers.remove(helper.absolutePos(FAR));
        });
    }

    /** Robin into more cauldrons than there are buckets in one transfer: each still gets filled in turn. */
    @GameTest(template = EMPTY, timeoutTicks = 200)
    public static void robinFillsManyCauldrons(GameTestHelper helper) {
        Water source = new Water(64_000, 64_000);
        tank(helper, SOURCE, source);
        BlockPos[] cauldrons = new BlockPos[6];
        for (int i = 0; i < 6; i++) {
            cauldrons[i] = new BlockPos(2 + i / 2, 1, i % 2 == 0 ? 1 : 3);
            helper.setBlock(cauldrons[i], Blocks.CAULDRON.defaultBlockState());
        }
        PipeDataBlockEntity data = pipes(helper, ModBlocks.FLUID_PIPE.get(), 4, 0);
        sendTo(data, Distribution.ROUND_ROBIN);
        helper.succeedWhen(() -> {
            for (BlockPos cauldron : cauldrons) {
                helper.assertBlockPresent(Blocks.WATER_CAULDRON, cauldron);
            }
            helper.assertTrue(source.amount() == 58_000, "The source has " + source.amount() + " mB");
            FluidTestHandlers.remove(helper.absolutePos(SOURCE));
        });
    }

    /**
     * Nearest out of a cauldron, with less than a bucket of room in the first tank: the bucket goes to the next one.
     */
    @GameTest(template = EMPTY, timeoutTicks = 100)
    public static void cauldronSkipsATankWithoutRoomForABucket(GameTestHelper helper) {
        cauldronPastSmallRoom(helper, false);
    }

    /** The same when it is the first tank's Max stock that leaves less than a bucket of room. */
    @GameTest(template = EMPTY, timeoutTicks = 100)
    public static void cauldronSkipsATankNearItsMaxStock(GameTestHelper helper) {
        cauldronPastSmallRoom(helper, true);
    }

    private static void cauldronPastSmallRoom(GameTestHelper helper, boolean maxStock) {
        helper.setBlock(SOURCE, Blocks.WATER_CAULDRON.defaultBlockState().setValue(LayeredCauldronBlock.LEVEL, 3));
        Water near = new Water(maxStock ? 8_000 : 1_000, 400);
        Water far = new Water(8_000, 0);
        tank(helper, NEAR, near);
        tank(helper, FAR, far);
        PipeDataBlockEntity data = pipes(helper, ModBlocks.FLUID_PIPE.get(), 4, 0);
        sendTo(data, Distribution.NEAREST);
        if (maxStock) {
            settings(helper, new BlockPos(3, 1, 2)).applySetting(Direction.SOUTH, PipeDataBlockEntity.SETTING_MAX_STOCK,
                    1_000, PipeKind.FLUIDS);
        }
        helper.succeedWhen(() -> {
            helper.assertBlockPresent(Blocks.CAULDRON, SOURCE);
            helper.assertTrue(near.amount() == 400 && far.amount() == 1_000,
                    "Near " + near.amount() + " mB, far " + far.amount() + " mB");
            FluidTestHandlers.remove(helper.absolutePos(NEAR));
            FluidTestHandlers.remove(helper.absolutePos(FAR));
        });
    }

    // ---------------------------------------------------------------- Keep in source

    /**
     * Keep 64 on cobblestone, next to an entry for one named cobblestone with its own Keep 0. What the second entry
     * sends counts too, so 64 stay behind. Before, the count missed it and the chest was emptied.
     */
    @GameTest(template = EMPTY, timeoutTicks = 100)
    public static void keepCountsItemsAnotherEntrySent(GameTestHelper helper) {
        ItemStack named = named(new ItemStack(Items.COBBLESTONE, 64));
        ItemStacksResourceHandler source = stacks(5, new ItemStack(Items.COBBLESTONE, 64), named,
                new ItemStack(Items.COBBLESTONE, 64), new ItemStack(Items.COBBLESTONE, 64),
                new ItemStack(Items.COBBLESTONE, 44));
        table(helper, SOURCE, source);
        barrel(helper, FAR);
        PipeDataBlockEntity data = pipes(helper, ModBlocks.ITEM_PIPE.get(), 4, 0);
        data.setFilterEntry(WEST, 0, named, false, PipeKind.ITEMS);
        data.setFilterMatch(WEST, 0, MatchMode.DATA, null, false, PipeKind.ITEMS);
        data.setFilterNumber(WEST, 0, ItemFilter.KEEP, 0, false, PipeKind.ITEMS);
        data.setFilterEntry(WEST, 1, new ItemStack(Items.COBBLESTONE), false, PipeKind.ITEMS);
        data.setFilterNumber(WEST, 1, ItemFilter.KEEP, 64, false, PipeKind.ITEMS);
        data.setUpgradeLevel(WEST, 5);
        helper.runAfterDelay(60, () -> {
            SwitchableInventory.set(helper.absolutePos(SOURCE), false);
            helper.assertTrue(cobble(helper, FAR) + total(source) == 300, "Lost items: " + cobble(helper, FAR)
                    + " arrived, " + total(source) + " left");
            helper.assertTrue(total(source) == 64, "The source keeps " + total(source) + " (should be 64)");
            helper.succeed();
        });
    }

    private static ItemStack named(ItemStack stack) {
        stack.set(net.minecraft.core.component.DataComponents.CUSTOM_NAME,
                net.minecraft.network.chat.Component.literal("Named"));
        return stack;
    }

    // ---------------------------------------------------------------- Fill destination to and Max stock

    /**
     * Fill destination to 64 with Robin, and two arms on one double chest: together they stop at 64. Before, each arm
     * kept its own count of the chest and it ended at 96.
     */
    @GameTest(template = EMPTY, timeoutTicks = 100)
    public static void fillCountsADoubleChestOnce(GameTestHelper helper) {
        BlockPos other = new BlockPos(4, 1, 3);
        helper.setBlock(NEAR, Blocks.CHEST.defaultBlockState().setValue(ChestBlock.FACING, Direction.SOUTH)
                .setValue(ChestBlock.TYPE, ChestType.RIGHT));
        helper.setBlock(other, Blocks.CHEST.defaultBlockState().setValue(ChestBlock.FACING, Direction.SOUTH)
                .setValue(ChestBlock.TYPE, ChestType.LEFT));
        Container source = barrel(helper, SOURCE);
        PipeDataBlockEntity data = pipes(helper, ModBlocks.ITEM_PIPE.get(), 4, 5);
        sendTo(data, Distribution.ROUND_ROBIN);
        data.applySetting(WEST, PipeDataBlockEntity.SETTING_FILL, 64, PipeKind.ITEMS);
        source.setItem(0, new ItemStack(Items.COBBLESTONE, 64));
        source.setItem(1, new ItemStack(Items.COBBLESTONE, 64));
        helper.runAfterDelay(40, () -> {
            helper.assertTrue(helper.getBlockState(NEAR).getValue(ChestBlock.TYPE) == ChestType.RIGHT
                    && helper.getBlockState(other).getValue(ChestBlock.TYPE) == ChestType.LEFT,
                    "Setup: no double chest");
            int held = cobble(helper, NEAR) + cobble(helper, other);
            helper.assertTrue(held == 64, "The double chest holds " + held + " (should be 64)");
            helper.succeed();
        });
    }

    // ---------------------------------------------------------------- how often blocks are asked

    /** The most calls counting got within one tick (one transfer per tick at most here), noted every tick. */
    private static int[] mostCallsInATick(GameTestHelper helper, TestInventories.Counting counting) {
        int[] most = {0};
        helper.onEachTick(() -> {
            most[0] = Math.max(most[0], counting.calls);
            counting.calls = 0;
        });
        return most;
    }

    /**
     * 27 stacks of cobblestone and twelve full destinations: once every one has refused cobblestone, the other 26
     * stacks don't go round them all again in the same transfer. The last destination's 27 slots are asked once each.
     */
    @GameTest(template = EMPTY, timeoutTicks = 80)
    public static void fullDestinationsAreAskedOncePerItem(GameTestHelper helper) {
        Container source = barrel(helper, SOURCE);
        for (int i = 0; i < source.getContainerSize(); i++) {
            source.setItem(i, new ItemStack(Items.COBBLESTONE, 64));
        }
        barrel(helper, new BlockPos(2, 2, 2));
        for (int x = 2; x <= 6; x++) {
            barrel(helper, new BlockPos(x, 1, 1));
            barrel(helper, new BlockPos(x, 1, 3));
        }
        for (BlockPos pos : BlockPos.betweenClosed(new BlockPos(2, 1, 1), new BlockPos(6, 2, 3))) {
            if (helper.getLevel().getBlockEntity(helper.absolutePos(pos)) instanceof Container full) {
                for (int i = 0; i < full.getContainerSize(); i++) {
                    full.setItem(i, new ItemStack(Items.DIRT, 64));
                }
            }
        }
        BlockPos last = new BlockPos(7, 1, 2);
        TestInventories.Counting counting = new TestInventories.Counting(27);
        for (int i = 0; i < 27; i++) {
            counting.setStackInSlot(i, new ItemStack(Items.DIRT, 64));
        }
        table(helper, last, counting);
        sendTo(pipes(helper, ModBlocks.ITEM_PIPE.get(), 6, 5), Distribution.NEAREST);
        int[] most = mostCallsInATick(helper, counting);
        helper.runAfterDelay(60, () -> {
            SwitchableInventory.set(helper.absolutePos(last), false);
            helper.assertTrue(most[0] > 0, "Setup: the last destination was never asked");
            helper.assertTrue(most[0] <= 27, "The last destination's 27 slots were asked " + most[0]
                    + " times in one transfer");
            helper.succeed();
        });
    }

    /** 54 slots a filter lets through and a full destination: each slot is looked at once per try, not twice. */
    @GameTest(template = EMPTY, timeoutTicks = 60)
    public static void filteredSlotsAreLookedAtOnce(GameTestHelper helper) {
        TestInventories.Counting source = new TestInventories.Counting(54);
        for (int i = 0; i < 54; i++) {
            source.setStackInSlot(i, new ItemStack(Items.DIRT, 64));
        }
        table(helper, SOURCE, source);
        Container full = barrel(helper, FAR);
        for (int i = 0; i < full.getContainerSize(); i++) {
            full.setItem(i, new ItemStack(Items.COBBLESTONE, 64));
        }
        pipes(helper, ModBlocks.ITEM_PIPE.get(), 4, 5)
                .setFilterEntry(WEST, 0, new ItemStack(Items.DIRT), false, PipeKind.ITEMS);
        int[] most = mostCallsInATick(helper, source);
        helper.runAfterDelay(40, () -> {
            SwitchableInventory.set(helper.absolutePos(SOURCE), false);
            // One look per slot, plus the check that the source really gives (a look and a take that is undone).
            helper.assertTrue(most[0] == 54 + 2, "One try asked the 54 slots " + most[0] + " times");
            helper.succeed();
        });
    }

    // ---------------------------------------------------------------- counting for Keep

    /** One stack each of this many different items. */
    private static java.util.List<ItemStack> kinds(int count) {
        return net.minecraft.core.registries.BuiltInRegistries.ITEM.stream().map(ItemStack::new)
                .filter(stack -> !stack.isEmpty() && stack.getMaxStackSize() == 64).limit(count)
                .map(stack -> stack.copyWithCount(64)).toList();
    }

    /**
     * Keep in source with 54 kinds of items at their Keep amount: the source is counted once per transfer, not per
     * kind.
     */
    @GameTest(template = EMPTY, timeoutTicks = 60)
    public static void keepCountsTheSourceOnce(GameTestHelper helper) {
        TestInventories.Counting source = new TestInventories.Counting(54);
        java.util.List<ItemStack> kinds = kinds(54);
        for (int i = 0; i < 54; i++) {
            source.setStackInSlot(i, kinds.get(i));
        }
        table(helper, SOURCE, source);
        barrel(helper, FAR);
        pipes(helper, ModBlocks.ITEM_PIPE.get(), 4, 5)
                .applySetting(WEST, PipeDataBlockEntity.SETTING_KEEP, 64, PipeKind.ITEMS);
        int[] most = mostCallsInATick(helper, source);
        helper.runAfterDelay(40, () -> {
            SwitchableInventory.set(helper.absolutePos(SOURCE), false);
            helper.assertTrue(source.total() == 54 * 64, "Items left although all are at Keep");
            // One look per slot to count it, one per slot to see what it offers.
            helper.assertTrue(most[0] > 0 && most[0] <= 2 * 54 + 4,
                    "One transfer asked the 54 slots " + most[0] + " times");
            helper.succeed();
        });
    }

    /** 512 slots with 300 kinds of items: the one kind above Keep, in the last slot, leaves within a few tries. */
    @GameTest(template = EMPTY, timeoutTicks = 100)
    public static void keepReachesTheLastSlotOfABigStorage(GameTestHelper helper) {
        java.util.List<ItemStack> kinds = kinds(300);
        ItemStacksResourceHandler source = stacks(512, kinds.toArray(new ItemStack[0]));
        source.set(511, ItemResource.of(kinds.get(299)), 10);
        table(helper, SOURCE, source);
        Container far = barrel(helper, FAR);
        pipes(helper, ModBlocks.ITEM_PIPE.get(), 4, 5)
                .applySetting(WEST, PipeDataBlockEntity.SETTING_KEEP, 64, PipeKind.ITEMS);
        helper.runAfterDelay(60, () -> {
            SwitchableInventory.set(helper.absolutePos(SOURCE), false);
            int arrived = far.countItem(kinds.get(299).getItem());
            helper.assertTrue(arrived == 10 && total(source) == 300 * 64,
                    arrived + " of the 10 items above Keep arrived, "
                    + total(source) + " are left in the source");
            helper.succeed();
        });
    }

    // ---------------------------------------------------------------- a source whose lookup throws

    /**
     * The capability lookup of the block a side pulls from throws: that side waits and tries again, and works once the
     * lookup does. Before, the check whether there is anything to pull from asked again, unguarded, in the server tick.
     */
    @GameTest(template = EMPTY, timeoutTicks = 100)
    public static void sourceWhoseLookupThrowsIsTriedAgain(GameTestHelper helper) {
        sourceLookupThrows(helper, false);
    }

    @GameTest(template = EMPTY, timeoutTicks = 100)
    public static void sourceOfAChannelWhoseLookupThrowsIsTriedAgain(GameTestHelper helper) {
        sourceLookupThrows(helper, true);
    }

    private static void sourceLookupThrows(GameTestHelper helper, boolean channel) {
        table(helper, SOURCE, stacks(1, new ItemStack(Items.COBBLESTONE, 64)));
        barrel(helper, FAR);
        PipeDataBlockEntity data = pipes(helper, ModBlocks.ITEM_PIPE.get(), 4, 5);
        // Off until the signal comes, so the pipe hasn't looked its source up yet when the lookup breaks.
        data.applySetting(WEST, PipeDataBlockEntity.SETTING_REDSTONE,
                com.daisychain.block.RedstoneMode.ON_WITH_SIGNAL.ordinal(), PipeKind.ITEMS);
        if (channel) {
            data.configureChannel(WEST, 1, false, false, false);
        }
        BlockPos source = helper.absolutePos(SOURCE);
        helper.runAfterDelay(5, () -> {
            SwitchableInventory.breakLookup(source, true);
            helper.setBlock(FIRST.above(), Blocks.REDSTONE_BLOCK.defaultBlockState());
        });
        helper.runAfterDelay(25, () -> {
            helper.assertTrue(cobble(helper, FAR) == 0, "Setup: the lookup didn't throw");
            SwitchableInventory.breakLookup(source, false);
        });
        helper.runAfterDelay(60, () -> {
            SwitchableInventory.set(source, false);
            helper.assertTrue(cobble(helper, FAR) == 64, "The far barrel has " + cobble(helper, FAR));
            helper.succeed();
        });
    }

    // ---------------------------------------------------------------- pasted insert settings

    /**
     * The Settings Copier's network paste, its undo and its redo each wake the network's pulls, once the last side is
     * done, and put the destinations in their new order. Both destinations refuse everything and the pull tries once a
     * minute, so they are only asked right after a paste. The far one goes first by priority until the paste makes both
     * the same.
     */
    @GameTest(template = EMPTY, timeoutTicks = 60)
    public static void networkPasteWakesPullsInTheNewOrder(GameTestHelper helper) {
        StringBuilder asked = new StringBuilder();
        table(helper, NEAR, refusing(asked, "near "));
        table(helper, FAR, refusing(asked, "far "));
        barrel(helper, SOURCE).setItem(0, new ItemStack(Items.COBBLESTONE, 64));
        PipeDataBlockEntity data = pipes(helper, ModBlocks.ITEM_PIPE.get(), 4, 5);
        sendTo(data, Distribution.NEAREST);
        data.applySetting(WEST, PipeDataBlockEntity.SETTING_INTERVAL, 1_200, PipeKind.ITEMS);
        settings(helper, new BlockPos(4, 1, 2)).applySetting(Direction.EAST, PipeDataBlockEntity.SETTING_PRIORITY, 5,
                PipeKind.ITEMS);
        // A pipe of its own with an untouched insert side, to copy from.
        BlockPos other = new BlockPos(7, 1, 4);
        barrel(helper, other.east());
        helper.setBlock(other, ModBlocks.ITEM_PIPE.get().defaultBlockState());
        BasePipeBlock.refreshArms(helper.getLevel(), helper.absolutePos(other));

        ServerPlayer player = FakePlayerFactory.get(helper.getLevel(),
                new GameProfile(UUID.randomUUID(), "daisychain_test"));
        player.getAbilities().mayBuild = true;
        player.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(ModItems.SETTINGS_COPIER.get()));
        helper.runAfterDelay(5, () -> {
            askedInOrder(helper, asked, "far near ", "before the paste");
            useCopier(helper, player, other, Direction.EAST);
            player.setShiftKeyDown(true);
            useCopier(helper, player, FIRST, null);
            useCopier(helper, player, FIRST, null); // the second click confirms
        });
        helper.runAfterDelay(10, () -> {
            askedInOrder(helper, asked, "near far ", "after the paste");
            SettingsCopierItem.undo(player, 0);
        });
        helper.runAfterDelay(15, () -> {
            askedInOrder(helper, asked, "far near ", "after the undo");
            SettingsCopierItem.redo(player);
        });
        helper.runAfterDelay(20, () -> {
            askedInOrder(helper, asked, "near far ", "after the redo");
            CopierSessions.remove(player.getUUID());
            SwitchableInventory.set(helper.absolutePos(NEAR), false);
            SwitchableInventory.set(helper.absolutePos(FAR), false);
            helper.succeed();
        });
    }

    private static void askedInOrder(GameTestHelper helper, StringBuilder asked, String wanted, String when) {
        helper.assertTrue(asked.toString().equals(wanted), "Asked " + when + ": " + asked);
        asked.setLength(0);
    }

    /** Takes nothing, and writes down its name when asked (once, however many questions in a row). */
    private static ItemStacksResourceHandler refusing(StringBuilder asked, String name) {
        return new ItemStacksResourceHandler(1) {
            @Override
            public int insert(int slot, ItemResource resource, int amount, TransactionContext transaction) {
                if (!asked.toString().endsWith(name)) {
                    asked.append(name);
                }
                return 0;
            }
        };
    }

    /** Clicks the end of one of the pipe's arms, or its center (side null). */
    private static void useCopier(GameTestHelper helper, ServerPlayer player, BlockPos pipe, Direction side) {
        BlockPos at = helper.absolutePos(pipe);
        Vec3 hit = Vec3.atCenterOf(at);
        if (side != null) {
            hit = hit.add(0.45 * side.getStepX(), 0.45 * side.getStepY(), 0.45 * side.getStepZ());
        }
        ModItems.SETTINGS_COPIER.get().useOn(new UseOnContext(player, InteractionHand.MAIN_HAND,
                new BlockHitResult(hit, side == null ? Direction.UP : side, at, false)));
    }
}
