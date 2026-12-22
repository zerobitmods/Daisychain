package com.daisychain.gametest;

import com.daisychain.block.BasePipeBlock;
import com.daisychain.block.PipeDataBlockEntity;
import com.daisychain.block.PipeKind;
import com.daisychain.command.StressTestEnergy;
import com.daisychain.registry.ModBlocks;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LayeredCauldronBlock;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.phys.AABB;
import net.neoforged.neoforge.fluids.FluidStack;

/**
 * Step 185: a destination whose handler accepts in simulation and throws on the real insert (ThrowingHandlers), next
 * to a normal one. Nothing may be lost or made, the server tick must go on (before step 185 the exception went up
 * through the level tick), and once the throwing block is left alone everything reaches the normal destination.
 * Layout along row 2: source (1,1,2), pipes x 2..4 pulling west, normal destination (5,1,2); the throwing block sits
 * south of the middle pipe (3,1,3), so it is the nearest destination and is tried first.
 */
public final class HandlerFailureTests {
    private static final String EMPTY = "empty";
    private static final BlockPos SOURCE = new BlockPos(1, 1, 2);
    private static final BlockPos NORMAL = new BlockPos(5, 1, 2);
    private static final BlockPos THROWING = new BlockPos(3, 1, 3);

    private HandlerFailureTests() {
    }

    private static void line(GameTestHelper helper, Block pipe, Block throwing) {
        BlockPos at = helper.absolutePos(THROWING);
        ThrowingHandlers.on(at);
        helper.setBlock(THROWING, throwing.defaultBlockState());
        for (int x = 2; x <= 4; x++) {
            helper.setBlock(new BlockPos(x, 1, 2), pipe.defaultBlockState());
        }
        for (int x = 2; x <= 4; x++) {
            BasePipeBlock.refreshArms(helper.getLevel(), helper.absolutePos(new BlockPos(x, 1, 2)));
        }
        BasePipeBlock.setPullSidesForTest(helper.getLevel(), helper.absolutePos(new BlockPos(2, 1, 2)),
                1 << Direction.WEST.get3DDataValue());
    }

    private static int count(GameTestHelper helper, BlockPos pos) {
        int total = 0;
        if (helper.getLevel().getBlockEntity(helper.absolutePos(pos)) instanceof ChestBlockEntity chest) {
            for (int i = 0; i < chest.getContainerSize(); i++) {
                total += chest.getItem(i).getCount();
            }
        }
        return total;
    }

    /**
     * Step 185, 26.1 (step P8): a destination that throws on its real insert. On 26.1 that is a commit callback that
     * throws after the move is applied (the conduit keeps what it took, as a real block would): every item is still in
     * a chest or in the conduit, none on the ground, and the pipe leaves the conduit alone and fills the normal chest.
     * (1.21.1 put the items back into the source instead; a committed 26.1 move can't be undone.)
     */
    @GameTest(template = EMPTY, timeoutTicks = 200)
    public static void throwingItemDestinationLosesNothing(GameTestHelper helper) {
        int before = ThrowingHandlers.ITEMS_THROWN.get();
        int heldBefore = ThrowingHandlers.itemsHeld();
        helper.setBlock(SOURCE, Blocks.CHEST.defaultBlockState());
        if (helper.getLevel().getBlockEntity(helper.absolutePos(SOURCE)) instanceof ChestBlockEntity chest) {
            chest.setItem(0, new ItemStack(Items.COBBLESTONE, 64));
        }
        helper.setBlock(NORMAL, Blocks.CHEST.defaultBlockState());
        line(helper, ModBlocks.ITEM_PIPE.get(), Blocks.CONDUIT);
        AABB area = new AABB(helper.absolutePos(BlockPos.ZERO).getCenter(), helper.absolutePos(new BlockPos(7, 4, 5)).getCenter());
        helper.onEachTick(() -> {
            int held = ThrowingHandlers.itemsHeld() - heldBefore;
            int total = count(helper, SOURCE) + count(helper, NORMAL) + held;
            if (total != 64 || !helper.getLevel().getEntitiesOfClass(ItemEntity.class, area,
                    drop -> drop.getItem().is(Items.COBBLESTONE)).isEmpty()) {
                helper.fail("Cobblestone in the chests and the conduit: " + total + " (should be 64), none on the ground");
            }
        });
        helper.succeedWhen(() -> {
            int held = ThrowingHandlers.itemsHeld() - heldBefore;
            helper.assertTrue(ThrowingHandlers.ITEMS_THROWN.get() > before, "The throwing destination was never tried");
            helper.assertTrue(count(helper, SOURCE) == 0, "The source still has " + count(helper, SOURCE));
            helper.assertTrue(count(helper, NORMAL) == 64 - held, "The normal chest has " + count(helper, NORMAL)
                    + ", the conduit kept " + held);
            // Step P10: moves are committed together per transfer, so a throwing commit can't name its block at first;
            // the side then commits move by move, which names the conduit and leaves it alone. The chest gets the rest.
            helper.assertTrue(count(helper, NORMAL) > 0, "The conduit was never left alone: it kept all " + held);
            ThrowingHandlers.off(helper.absolutePos(THROWING));
        });
    }

    /**
     * Step 185, 26.1 (step P9): as throwingItemDestinationLosesNothing, for fluid. The beacon throws when its fill is
     * committed and keeps what it took (as a real block would). The bucket of water is in exactly one place on every
     * tick: the source cauldron, the normal cauldron or the beacon (1.21.1 put it back into the source; a committed 26.1
     * move can't be undone, and putting it back as well would double it).
     */
    @GameTest(template = EMPTY, timeoutTicks = 200)
    public static void throwingFluidDestinationLosesNothing(GameTestHelper helper) {
        int before = ThrowingHandlers.FLUIDS_THROWN.get();
        int heldBefore = ThrowingHandlers.fluidsHeld();
        helper.setBlock(SOURCE, Blocks.WATER_CAULDRON.defaultBlockState().setValue(LayeredCauldronBlock.LEVEL, 3));
        helper.setBlock(NORMAL, Blocks.CAULDRON.defaultBlockState());
        line(helper, ModBlocks.FLUID_PIPE.get(), Blocks.BEACON);
        helper.onEachTick(() -> {
            int total = water(helper, SOURCE) + water(helper, NORMAL) + ThrowingHandlers.fluidsHeld() - heldBefore;
            if (total != 1000) {
                helper.fail("Water in the cauldrons and the beacon: " + total + " mB (should be 1000)");
            }
        });
        helper.succeedWhen(() -> {
            helper.assertTrue(ThrowingHandlers.FLUIDS_THROWN.get() > before, "The throwing destination was never tried");
            helper.assertBlockPresent(Blocks.CAULDRON, SOURCE);
            ThrowingHandlers.off(helper.absolutePos(THROWING));
        });
    }

    /** mB of water in a cauldron: 1000 if full (water cauldron level 3), 0 if empty; other levels fail the test. */
    private static int water(GameTestHelper helper, BlockPos pos) {
        net.minecraft.world.level.block.state.BlockState state = helper.getBlockState(pos);
        if (state.is(Blocks.CAULDRON)) {
            return 0;
        }
        if (state.is(Blocks.WATER_CAULDRON) && state.getValue(LayeredCauldronBlock.LEVEL) == 3) {
            return 1000;
        }
        throw new IllegalStateException("Unexpected cauldron at " + pos + ": " + state);
    }

    @GameTest(template = EMPTY, timeoutTicks = 200)
    public static void throwingEnergyDestinationKeepsOthersFed(GameTestHelper helper) {
        int before = ThrowingHandlers.ENERGY_THROWN.get();
        helper.setBlock(SOURCE, Blocks.DAYLIGHT_DETECTOR.defaultBlockState()); // endless dev source
        helper.setBlock(NORMAL, Blocks.LECTERN.defaultBlockState()); // counting dev sink
        line(helper, ModBlocks.energyPipes()[0], Blocks.WHITE_BANNER);
        long[] fedAtThrow = {-1};
        helper.succeedWhen(() -> {
            helper.assertTrue(ThrowingHandlers.ENERGY_THROWN.get() > before, "The throwing destination was never tried");
            long fed = StressTestEnergy.received(helper.getLevel().getBlockEntity(helper.absolutePos(NORMAL)));
            if (fedAtThrow[0] < 0) {
                fedAtThrow[0] = fed;
            }
            helper.assertTrue(fed > fedAtThrow[0], "The lectern got nothing after the banner threw");
            ThrowingHandlers.off(helper.absolutePos(THROWING));
        });
    }

    /**
     * Steps 186 / 190, redone for 26.1: a destination that takes half of what it is offered, next to a source that
     * won't take fluid back. The rest goes to a destination that takes fluids; one switched off for fluids gets
     * nothing.
     */
    @GameTest(template = EMPTY, timeoutTicks = 100)
    public static void fluidPutBackPrefersAcceptingDestination(GameTestHelper helper) {
        fluidPutBack(helper, true);
    }

    /**
     * Step 190, redone for 26.1: the same with only a switched-off destination left. On 1.21.1 the rest went in
     * there so it wasn't lost; on 26.1 it stays in the source until the half-taker takes it, so the switched-off
     * destination still gets nothing and no water is lost.
     */
    @GameTest(template = EMPTY, timeoutTicks = 100)
    public static void fluidPutBackNeverDeletes(GameTestHelper helper) {
        fluidPutBack(helper, false);
    }

    private static void fluidPutBack(GameTestHelper helper, boolean withAccepting) {
        BlockPos source = helper.absolutePos(SOURCE);
        BlockPos half = helper.absolutePos(THROWING);
        BlockPos off = helper.absolutePos(NORMAL);
        BlockPos accepting = helper.absolutePos(new BlockPos(4, 1, 3)); // south of the last pipe
        FluidTestHandlers.GiveOnly giver =
                new FluidTestHandlers.GiveOnly(new FluidStack(net.minecraft.world.level.material.Fluids.WATER, 1_000));
        FluidTestHandlers.TakesHalf taker = new FluidTestHandlers.TakesHalf();
        FluidTestHandlers.Tank offTank = new FluidTestHandlers.Tank();
        FluidTestHandlers.Tank goodTank = new FluidTestHandlers.Tank();
        FluidTestHandlers.put(source, giver);
        FluidTestHandlers.put(half, taker);
        FluidTestHandlers.put(off, offTank);
        helper.setBlock(SOURCE, Blocks.OAK_SIGN.defaultBlockState());
        helper.setBlock(THROWING, Blocks.OAK_SIGN.defaultBlockState());
        helper.setBlock(NORMAL, Blocks.OAK_SIGN.defaultBlockState());
        if (withAccepting) {
            FluidTestHandlers.put(accepting, goodTank);
            helper.setBlock(new BlockPos(4, 1, 3), Blocks.OAK_SIGN.defaultBlockState());
        }
        for (int x = 2; x <= 4; x++) {
            helper.setBlock(new BlockPos(x, 1, 2), ModBlocks.FLUID_PIPE.get().defaultBlockState());
        }
        for (int x = 2; x <= 4; x++) {
            BasePipeBlock.refreshArms(helper.getLevel(), helper.absolutePos(new BlockPos(x, 1, 2)));
        }
        BlockPos lastPipe = helper.absolutePos(new BlockPos(4, 1, 2));
        BasePipeBlock.ensureData(helper.getLevel(), lastPipe);
        if (!(helper.getLevel().getBlockEntity(lastPipe) instanceof PipeDataBlockEntity data)) {
            throw new IllegalStateException("Setup: no settings on the last pipe");
        }
        data.applySetting(Direction.EAST, PipeDataBlockEntity.SETTING_INSERT_OFF, 1, PipeKind.FLUIDS);
        if (withAccepting) {
            // Lower priority, so the switched-off destination comes first in the list: put-back must still skip it.
            data.applySetting(Direction.SOUTH, PipeDataBlockEntity.SETTING_PRIORITY, -1, PipeKind.FLUIDS);
        }
        helper.assertFalse(data.acceptsResource(Direction.EAST, PipeKind.FLUIDS), "Setup: the side still takes fluids");
        BasePipeBlock.setPullSidesForTest(helper.getLevel(), helper.absolutePos(new BlockPos(2, 1, 2)),
                1 << Direction.WEST.get3DDataValue());
        helper.succeedWhen(() -> {
            helper.assertTrue(taker.getFluidAmount() > 0, "Setup: the half-taker never got anything");
            helper.assertTrue(taker.halved > 0, "Setup: the half-taker never took less than it was offered");
            helper.assertTrue(giver.getFluidAmount() == 0, "Setup: the source still has " + giver.getFluidAmount());
            int total = taker.getFluidAmount() + offTank.getFluidAmount() + goodTank.getFluidAmount();
            helper.assertTrue(total == 1_000, "Water lost or made: " + total + " mB (should be 1000)");
            helper.assertTrue(offTank.getFluidAmount() == 0,
                    "The switched-off destination got " + offTank.getFluidAmount() + " mB");
            FluidTestHandlers.remove(source);
            FluidTestHandlers.remove(half);
            FluidTestHandlers.remove(off);
            FluidTestHandlers.remove(accepting);
        });
    }

    /**
     * Step 189: a source whose handler throws (here on every extract) ends its side's run each time; the side then
     * waits like a side that moved nothing, so it isn't asked every tick, and the server keeps running.
     */
    @GameTest(template = EMPTY, timeoutTicks = 160)
    public static void throwingSourceBacksOff(GameTestHelper helper) {
        int[] throwsSeen = {0};
        net.neoforged.neoforge.transfer.item.ItemStacksResourceHandler throwing =
                new net.neoforged.neoforge.transfer.item.ItemStacksResourceHandler(1) {
            {
                set(0, net.neoforged.neoforge.transfer.item.ItemResource.of(Items.COBBLESTONE), 64);
            }

            @Override
            public int extract(int index, net.neoforged.neoforge.transfer.item.ItemResource resource, int amount,
                               net.neoforged.neoforge.transfer.transaction.TransactionContext transaction) {
                throwsSeen[0]++;
                throw new IllegalStateException("test handler: throws on extract");
            }
        };
        SwitchableInventory.setHandler(helper.absolutePos(SOURCE), throwing);
        helper.setBlock(SOURCE, Blocks.ENCHANTING_TABLE.defaultBlockState());
        helper.setBlock(NORMAL, Blocks.CHEST.defaultBlockState());
        for (int x = 2; x <= 4; x++) {
            helper.setBlock(new BlockPos(x, 1, 2), ModBlocks.ITEM_PIPE.get().defaultBlockState());
        }
        for (int x = 2; x <= 4; x++) {
            BasePipeBlock.refreshArms(helper.getLevel(), helper.absolutePos(new BlockPos(x, 1, 2)));
        }
        BlockPos pull = helper.absolutePos(new BlockPos(2, 1, 2));
        BasePipeBlock.setPullSidesForTest(helper.getLevel(), pull, 1 << Direction.WEST.get3DDataValue());
        if (helper.getLevel().getBlockEntity(pull) instanceof PipeDataBlockEntity data) {
            data.setUpgradeLevel(Direction.WEST, 3); // diamond: a try every tick unless it backs off
        }
        helper.runAfterDelay(20, () -> throwsSeen[0] = 0);
        helper.runAfterDelay(140, () -> {
            SwitchableInventory.set(helper.absolutePos(SOURCE), false);
            helper.assertTrue(count(helper, NORMAL) == 0, "Items arrived from a source that throws");
            helper.assertTrue(throwsSeen[0] > 0, "Setup: the source was never asked");
            helper.assertTrue(throwsSeen[0] <= 30, "The throwing source was asked " + throwsSeen[0] + " times in 120 ticks");
            helper.succeed();
        });
    }

    @GameTest(template = EMPTY, timeoutTicks = 140, batch = "audit")
    public static void auditLastTank(GameTestHelper helper) {
        class Wide extends net.neoforged.neoforge.transfer.fluid.FluidStacksResourceHandler {
            Wide() {
                super(257, 1000);
                var water = new FluidStack(net.minecraft.world.level.material.Fluids.WATER, 1000);
                set(256, net.neoforged.neoforge.transfer.fluid.FluidResource.of(water), 1000);
            }
        }
        var src = new Wide();
        var target = new FluidTestHandlers.Tank();
        FluidTestHandlers.put(helper.absolutePos(SOURCE), src);
        FluidTestHandlers.put(helper.absolutePos(NORMAL), target);
        helper.setBlock(SOURCE, Blocks.OAK_SIGN.defaultBlockState());
        helper.setBlock(NORMAL, Blocks.OAK_SIGN.defaultBlockState());
        for (int x = 2; x <= 4; x++) {
            helper.setBlock(new BlockPos(x, 1, 2), ModBlocks.FLUID_PIPE.get().defaultBlockState());
        }
        for (int x = 2; x <= 4; x++) {
            BasePipeBlock.refreshArms(helper.getLevel(), helper.absolutePos(new BlockPos(x, 1, 2)));
        }
        var pipe = helper.absolutePos(SOURCE.east());
        BasePipeBlock.setPullSidesForTest(helper.getLevel(), pipe, 1 << Direction.WEST.get3DDataValue());
        ((PipeDataBlockEntity) helper.getLevel().getBlockEntity(pipe)).setUpgradeLevel(Direction.WEST, 5);
        helper.runAfterDelay(100, () -> {
            FluidTestHandlers.remove(helper.absolutePos(SOURCE));
            FluidTestHandlers.remove(helper.absolutePos(NORMAL));
            helper.assertTrue(target.getFluidAmount() == 1000,
                    "Tank 257 still holds " + src.getAmountAsLong(256) + ", target got " + target.getFluidAmount());
            helper.succeed();
        });
    }
}
