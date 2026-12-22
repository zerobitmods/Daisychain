package com.daisychain.gametest;

import com.daisychain.Daisychain;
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
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.LayeredCauldronBlock;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.common.util.FakePlayerFactory;
import net.neoforged.neoforge.fluids.FluidStack;
import net.neoforged.neoforge.fluids.capability.templates.FluidTank;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.ItemStackHandler;

import java.util.UUID;

/**
 * How things move next to awkward blocks: handlers that throw while they are only being read, sources that throw when
 * they get items back, cauldrons (whole buckets only), and the counting behind Keep, Fill and Max stock.
 * Layout: the source at (1,1,2), pipes from (2,1,2) eastwards, the first one pulling west.
 */
@GameTestHolder(Daisychain.MOD_ID)
@PrefixGameTestTemplate(false)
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

    private static void table(GameTestHelper helper, BlockPos pos, IItemHandler handler) {
        SwitchableInventory.setHandler(helper.absolutePos(pos), handler);
        helper.setBlock(pos, Blocks.ENCHANTING_TABLE.defaultBlockState());
    }

    private static void tank(GameTestHelper helper, BlockPos pos, FluidTank tank) {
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

    private static int total(ItemStackHandler inventory) {
        int total = 0;
        for (int i = 0; i < inventory.getSlots(); i++) {
            total += inventory.getStackInSlot(i).getCount();
        }
        return total;
    }

    /** Counts the cobblestone lying in this test's area; with pickUp, takes it away too. */
    private static int onTheGround(GameTestHelper helper, boolean pickUp) {
        AABB area = new AABB(helper.absolutePos(BlockPos.ZERO).getCenter(),
                helper.absolutePos(new BlockPos(8, 3, 4)).getCenter()).inflate(1);
        int total = 0;
        for (ItemEntity entity : helper.getLevel().getEntitiesOfClass(ItemEntity.class, area)) {
            if (entity.getItem().is(Items.COBBLESTONE)) {
                total += entity.getItem().getCount();
                if (pickUp) {
                    entity.discard();
                }
            }
        }
        return total;
    }

    private static ItemStackHandler stacks(int slots, ItemStack... contents) {
        ItemStackHandler handler = new ItemStackHandler(slots);
        for (int i = 0; i < contents.length; i++) {
            handler.setStackInSlot(i, contents[i]);
        }
        return handler;
    }

    // ---------------------------------------------------------------- handlers that throw while they are read

    /** An inventory that throws as soon as anyone asks how big it is. */
    private static final class ThrowsWhenRead extends ItemStackHandler {
        int asked;

        @Override
        public int getSlots() {
            asked++;
            throw new IllegalStateException("test handler: throws when read");
        }
    }

    /**
     * The nearest destination throws on a plain getSlots(): it is left alone and the chest behind it still gets the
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
        table(helper, NEAR, new ItemStackHandler(1));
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
        table(helper, NEAR, new ItemStackHandler(1));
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
        FluidTank source = new FluidTank(4_000);
        source.setFluid(new FluidStack(Fluids.WATER, 4_000));
        FluidTank far = new FluidTank(64_000);
        tank(helper, SOURCE, source);
        tank(helper, NEAR, new FluidTank(64_000) {
            @Override
            public FluidStack getFluidInTank(int tank) {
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
            helper.assertTrue(far.getFluidAmount() == 4_000, "The far tank got " + far.getFluidAmount());
            helper.succeed();
        });
    }

    /**
     * Energy pushed into a pull side, split between a sink and a battery that throws while it is counted. What the sink
     * really got is what the pushing block must be told. Before, it was told 0 and kept energy the sink already had.
     */
    @GameTest(template = EMPTY, timeoutTicks = 60)
    public static void pushIsReportedWhenADestinationThrows(GameTestHelper helper) {
        pushNextToThrowingBattery(helper, false);
    }

    /** A block that asks first (simulate) must not be told 0 because one battery on the line throws. */
    @GameTest(template = EMPTY, timeoutTicks = 60)
    public static void askingToPushSkipsAThrowingBattery(GameTestHelper helper) {
        pushNextToThrowingBattery(helper, true);
    }

    private static void pushNextToThrowingBattery(GameTestHelper helper, boolean simulate) {
        helper.setBlock(SOURCE, Blocks.STONE.defaultBlockState());
        // A real push must reach the sink before the battery throws; a simulated one would stop at the sink, so there
        // the battery comes first.
        BlockPos sink = simulate ? FAR : NEAR;
        BlockPos battery = simulate ? NEAR : FAR;
        helper.setBlock(sink, Blocks.LECTERN.defaultBlockState()); // counting dev sink
        FluidTestHandlers.putEnergy(helper.absolutePos(battery), new BatteryThatThrows());
        helper.setBlock(battery, Blocks.OAK_SIGN.defaultBlockState());
        PipeDataBlockEntity data = pipes(helper, ModBlocks.energyPipes()[0], 4, 0);
        data.applySetting(WEST, PipeDataBlockEntity.SETTING_FILL, 1_000_000, PipeKind.ENERGY_RES);
        helper.runAfterDelay(10, () -> {
            int taken = NetworkManager.get(helper.getLevel()).receivePushedEnergy(helper.absolutePos(FIRST), WEST,
                    1_000, simulate);
            FluidTestHandlers.remove(helper.absolutePos(battery));
            long got = StressTestEnergy.received(helper.getLevel().getBlockEntity(helper.absolutePos(sink)));
            helper.assertTrue(taken == 1_000,
                    "The pushing block was told " + taken + " FE were taken (should be 1000)");
            helper.assertTrue(got == (simulate ? 0 : taken), "The sink got " + got + " FE, the pusher gave " + taken);
            helper.succeed();
        });
    }

    /** Takes energy, but throws when asked how much it holds. */
    private static final class BatteryThatThrows extends net.neoforged.neoforge.energy.EnergyStorage {
        BatteryThatThrows() {
            super(1_000_000);
        }

        @Override
        public int getEnergyStored() {
            throw new IllegalStateException("test battery: throws when read");
        }
    }

    // ---------------------------------------------------------------- giving items back

    /** Gives its items, but throws when any are put (back) into it, like some machine outputs. */
    private static final class ThrowsBack extends ItemStackHandler {
        ThrowsBack() {
            super(1);
            setStackInSlot(0, new ItemStack(Items.COBBLESTONE, 64));
        }

        @Override
        public ItemStack insertItem(int slot, ItemStack stack, boolean simulate) {
            throw new IllegalStateException("test source: throws when given items");
        }
    }

    /**
     * The destination throws on the real insert, then the source throws when it should take the items back: they drop
     * at the pipe. Before, the second exception deleted them.
     */
    @GameTest(template = EMPTY, timeoutTicks = 100)
    public static void itemsSurviveASourceThatThrowsOnPutBack(GameTestHelper helper) {
        ThrowsBack source = new ThrowsBack();
        table(helper, SOURCE, source);
        table(helper, FAR, new ItemStackHandler(1) {
            @Override
            public ItemStack insertItem(int slot, ItemStack stack, boolean simulate) {
                if (simulate) {
                    return ItemStack.EMPTY;
                }
                throw new IllegalStateException("test destination: throws on a real insert");
            }
        });
        pipes(helper, ModBlocks.ITEM_PIPE.get(), 4, 5);
        // One try: the destination is left alone after it. Looked at right away, before the dropped items wander off.
        helper.succeedWhen(() -> {
            int left = source.getStackInSlot(0).getCount();
            helper.assertTrue(left < 64, "Setup: nothing was ever taken out");
            int dropped = onTheGround(helper, false);
            helper.assertTrue(left + dropped == 64, "Items: " + left + " in the source, " + dropped
                    + " on the ground (should be 64 together)");
            onTheGround(helper, true);
            SwitchableInventory.set(helper.absolutePos(SOURCE), false);
            SwitchableInventory.set(helper.absolutePos(FAR), false);
        });
    }

    /**
     * A destination that takes less than it promised, then throws in the middle of taking the rest: what its first
     * slots took is not given back to the source as well. Before, those items were doubled.
     */
    @GameTest(template = EMPTY, timeoutTicks = 100)
    public static void partlyTakenItemsAreNotDoubled(GameTestHelper helper) {
        ItemStackHandler source = stacks(1, new ItemStack(Items.COBBLESTONE, 64));
        ItemStackHandler taker = new ItemStackHandler(3) {
            @Override
            public ItemStack insertItem(int slot, ItemStack stack, boolean simulate) {
                if (simulate) {
                    return ItemStack.EMPTY;
                }
                if (slot == 2) {
                    throw new IllegalStateException("test destination: its third slot throws");
                }
                return super.insertItem(slot, stack, false);
            }

            @Override
            public int getSlotLimit(int slot) {
                return 5;
            }
        };
        table(helper, SOURCE, source);
        table(helper, FAR, taker);
        pipes(helper, ModBlocks.ITEM_PIPE.get(), 4, 5);
        helper.runAfterDelay(60, () -> {
            SwitchableInventory.set(helper.absolutePos(SOURCE), false);
            SwitchableInventory.set(helper.absolutePos(FAR), false);
            helper.assertTrue(total(taker) == 10, "Setup: the destination holds " + total(taker));
            int dropped = onTheGround(helper, true);
            helper.assertTrue(total(source) + total(taker) + dropped == 64, "Items: " + total(source)
                    + " in the source, " + total(taker) + " in the destination, " + dropped + " on the ground");
            helper.succeed();
        });
    }

    // ---------------------------------------------------------------- cauldrons: whole buckets only

    /** Robin out of a cauldron into two tanks: half a bucket each is no move at all, so one of them gets the bucket. */
    @GameTest(template = EMPTY, timeoutTicks = 100)
    public static void robinEmptiesACauldron(GameTestHelper helper) {
        helper.setBlock(SOURCE, Blocks.WATER_CAULDRON.defaultBlockState().setValue(LayeredCauldronBlock.LEVEL, 3));
        FluidTank near = new FluidTank(8_000);
        FluidTank far = new FluidTank(8_000);
        tank(helper, NEAR, near);
        tank(helper, FAR, far);
        PipeDataBlockEntity data = pipes(helper, ModBlocks.FLUID_PIPE.get(), 4, 0);
        sendTo(data, Distribution.ROUND_ROBIN);
        helper.succeedWhen(() -> {
            helper.assertBlockPresent(Blocks.CAULDRON, SOURCE);
            helper.assertTrue(near.getFluidAmount() + far.getFluidAmount() == 1_000,
                    "Near " + near.getFluidAmount() + " mB, far " + far.getFluidAmount() + " mB");
            FluidTestHandlers.remove(helper.absolutePos(NEAR));
            FluidTestHandlers.remove(helper.absolutePos(FAR));
        });
    }

    /** Robin into more cauldrons than there are buckets in one transfer: each still gets filled in turn. */
    @GameTest(template = EMPTY, timeoutTicks = 200)
    public static void robinFillsManyCauldrons(GameTestHelper helper) {
        FluidTank source = new FluidTank(64_000);
        source.setFluid(new FluidStack(Fluids.WATER, 64_000));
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
            helper.assertTrue(source.getFluidAmount() == 58_000, "The source has " + source.getFluidAmount() + " mB");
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
        FluidTank near = new FluidTank(maxStock ? 8_000 : 1_000);
        near.setFluid(new FluidStack(Fluids.WATER, 400));
        FluidTank far = new FluidTank(8_000);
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
            helper.assertTrue(near.getFluidAmount() == 400 && far.getFluidAmount() == 1_000,
                    "Near " + near.getFluidAmount() + " mB, far " + far.getFluidAmount() + " mB");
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
        ItemStackHandler source = stacks(5, new ItemStack(Items.COBBLESTONE, 64), named,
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

    // ---------------------------------------------------------------- a block that threw is left alone

    /** Takes everything when asked, and throws on every real insert. */
    private static final class ThrowsOnInsert extends ItemStackHandler {
        int thrown;

        @Override
        public ItemStack insertItem(int slot, ItemStack stack, boolean simulate) {
            if (simulate) {
                return ItemStack.EMPTY;
            }
            thrown++;
            throw new IllegalStateException("test destination: throws on a real insert");
        }
    }

    /** A throwing block nearest to the pull side, a barrel behind it, and enough cobblestone to keep going. */
    private static ThrowsOnInsert nextToAThrowingBlock(GameTestHelper helper) {
        ThrowsOnInsert bad = new ThrowsOnInsert();
        table(helper, NEAR, bad);
        Container source = barrel(helper, SOURCE);
        for (int i = 0; i < source.getContainerSize(); i++) {
            source.setItem(i, new ItemStack(Items.COBBLESTONE, 64));
        }
        barrel(helper, FAR);
        sendTo(pipes(helper, ModBlocks.ITEM_PIPE.get(), 4, 1), Distribution.NEAREST);
        return bad;
    }

    /** Its 10 seconds don't start over because the network was rebuilt (a pipe placed or broken, a chunk loaded). */
    @GameTest(template = EMPTY, timeoutTicks = 100)
    public static void rebuildKeepsAThrowingBlockLeftAlone(GameTestHelper helper) {
        ThrowsOnInsert bad = nextToAThrowingBlock(helper);
        BlockPos extra = new BlockPos(3, 1, 1);
        helper.runAfterDelay(30, () -> {
            helper.assertTrue(bad.thrown == 1, "Setup: it threw " + bad.thrown + " times before the rebuild");
            helper.setBlock(extra, ModBlocks.ITEM_PIPE.get().defaultBlockState());
            BasePipeBlock.refreshArms(helper.getLevel(), helper.absolutePos(extra));
            BasePipeBlock.refreshArms(helper.getLevel(), helper.absolutePos(new BlockPos(3, 1, 2)));
        });
        helper.runAfterDelay(80, () -> {
            SwitchableInventory.set(helper.absolutePos(NEAR), false);
            helper.assertTrue(bad.thrown == 1, "Asked again after the rebuild: it threw " + bad.thrown + " times");
            helper.assertTrue(cobble(helper, FAR) > 0, "The far barrel got nothing");
            helper.succeed();
        });
    }

    /** Four channels sending into one throwing block ask it once together, not once each. */
    @GameTest(template = EMPTY, timeoutTicks = 120)
    public static void channelsShareAThrowingBlocksPause(GameTestHelper helper) {
        ThrowsOnInsert bad = nextToAThrowingBlock(helper);
        for (int i = 1; i < 4; i++) {
            settings(helper, FIRST).configureChannel(WEST, i, false, true, false);
            settings(helper, new BlockPos(3, 1, 2)).configureChannel(Direction.SOUTH, i, true, true, false);
            settings(helper, new BlockPos(4, 1, 2)).configureChannel(Direction.EAST, i, true, true, false);
        }
        helper.runAfterDelay(100, () -> {
            SwitchableInventory.set(helper.absolutePos(NEAR), false);
            helper.assertTrue(bad.thrown == 1, "The throwing block was asked " + bad.thrown + " times in 100 ticks");
            helper.succeed();
        });
    }

    /** Swapped for a working block, it is used at once: the pause belongs to the block that threw, not to its place. */
    @GameTest(template = EMPTY, timeoutTicks = 100)
    public static void replacedThrowingBlockIsUsedAtOnce(GameTestHelper helper) {
        ThrowsOnInsert bad = nextToAThrowingBlock(helper);
        helper.runAfterDelay(20, () -> {
            helper.assertTrue(bad.thrown == 1, "Setup: it threw " + bad.thrown + " times");
            SwitchableInventory.set(helper.absolutePos(NEAR), false);
            barrel(helper, NEAR);
        });
        helper.runAfterDelay(60, () -> {
            helper.assertTrue(cobble(helper, NEAR) > 0, "The new barrel got nothing 40 ticks after it was placed");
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
        ItemStackHandler source = new ItemStackHandler(512);
        java.util.List<ItemStack> kinds = kinds(300);
        for (int i = 0; i < 300; i++) {
            source.setStackInSlot(i, kinds.get(i));
        }
        source.setStackInSlot(511, kinds.get(299).copyWithCount(10));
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
    private static ItemStackHandler refusing(StringBuilder asked, String name) {
        return new ItemStackHandler(1) {
            @Override
            public ItemStack insertItem(int slot, ItemStack stack, boolean simulate) {
                if (!asked.toString().endsWith(name)) {
                    asked.append(name);
                }
                return stack;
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
