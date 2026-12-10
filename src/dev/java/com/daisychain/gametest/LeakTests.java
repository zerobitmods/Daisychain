package com.daisychain.gametest;

import com.daisychain.block.BasePipeBlock;
import com.daisychain.command.StressTestEnergy;
import com.daisychain.registry.ModBlocks;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LayeredCauldronBlock;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.transfer.energy.EnergyHandler;
import net.neoforged.neoforge.transfer.transaction.Transaction;

/**
 * Step P55: destinations from a buggy mod (LeakyHandlers) next to a normal one. Layout as HandlerFailureTests: source
 * (1,1,2), pipes x 2..4 pulling west, normal destination (5,1,2), the buggy block south of the middle pipe (3,1,3),
 * the nearest destination, so it is tried first.
 */
public final class LeakTests {
    private static final String EMPTY = "empty";
    private static final BlockPos SOURCE = new BlockPos(1, 1, 2);
    private static final BlockPos NORMAL = new BlockPos(5, 1, 2);
    private static final BlockPos BAD = new BlockPos(3, 1, 3);

    private LeakTests() {
    }

    /** The pipes; bad (switched on) at BAD unless null. */
    private static void line(GameTestHelper helper, Block pipe, Block bad) {
        if (bad != null) {
            LeakyHandlers.on(helper.absolutePos(BAD));
            helper.setBlock(BAD, bad.defaultBlockState());
        }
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

    private static void chestWithCobble(GameTestHelper helper, BlockPos pos) {
        helper.setBlock(pos, Blocks.CHEST.defaultBlockState());
        if (helper.getLevel().getBlockEntity(helper.absolutePos(pos)) instanceof ChestBlockEntity chest) {
            chest.setItem(0, new ItemStack(Items.COBBLESTONE, 64));
        }
    }

    /** No transaction may be left open on the server thread between ticks (a leftover one blocks every transfer). */
    private static void assertNoOpenTransaction(GameTestHelper helper) {
        if (Transaction.getLifecycle() != Transaction.Lifecycle.NONE) {
            helper.fail("A transaction was left open on the server thread: " + Transaction.getLifecycle());
        }
    }

    /**
     * An item destination that keeps what it takes in a transaction it never closes. The pipe must close what it left
     * open, roll its own move back (the skull keeps nothing), leave the skull alone, and fill the normal chest; the
     * server thread must be left with no open transaction. Before P55 the pipe's own close threw out of the level tick.
     */
    @GameTest(template = EMPTY, timeoutTicks = 200)
    public static void leakyItemDestinationNeverJams(GameTestHelper helper) {
        int leaksBefore = LeakyHandlers.LEAKS.get();
        int heldBefore = LeakyHandlers.leakyItemsHeld();
        chestWithCobble(helper, SOURCE);
        helper.setBlock(NORMAL, Blocks.CHEST.defaultBlockState());
        line(helper, ModBlocks.ITEM_PIPE.get(), Blocks.SKELETON_SKULL);
        helper.onEachTick(() -> {
            assertNoOpenTransaction(helper);
            int total = count(helper, SOURCE) + count(helper, NORMAL) + LeakyHandlers.leakyItemsHeld() - heldBefore;
            if (total != 64) {
                helper.fail("Cobblestone in the chests and the skull: " + total + " (should be 64)");
            }
        });
        helper.succeedWhen(() -> {
            helper.assertTrue(LeakyHandlers.LEAKS.get() > leaksBefore, "The leaky destination was never tried");
            helper.assertTrue(LeakyHandlers.leakyItemsHeld() == heldBefore, "The skull kept "
                    + (LeakyHandlers.leakyItemsHeld() - heldBefore) + " items");
            helper.assertTrue(count(helper, NORMAL) == 64, "The normal chest has " + count(helper, NORMAL));
            LeakyHandlers.off(helper.absolutePos(BAD));
        });
    }

    /** The same for energy: the shrieker keeps nothing, the lectern is fed, nothing is left open. */
    @GameTest(template = EMPTY, timeoutTicks = 200)
    public static void leakyEnergyDestinationNeverJams(GameTestHelper helper) {
        int leaksBefore = LeakyHandlers.LEAKS.get();
        long heldBefore = LeakyHandlers.leakyEnergyHeld();
        helper.setBlock(SOURCE, Blocks.DAYLIGHT_DETECTOR.defaultBlockState()); // endless dev source
        helper.setBlock(NORMAL, Blocks.LECTERN.defaultBlockState()); // counting dev sink
        line(helper, ModBlocks.energyPipes()[0], Blocks.SCULK_SHRIEKER);
        long[] fedAtLeak = {-1};
        helper.onEachTick(() -> assertNoOpenTransaction(helper));
        helper.succeedWhen(() -> {
            helper.assertTrue(LeakyHandlers.LEAKS.get() > leaksBefore, "The leaky destination was never tried");
            helper.assertTrue(LeakyHandlers.leakyEnergyHeld() == heldBefore, "The shrieker kept "
                    + (LeakyHandlers.leakyEnergyHeld() - heldBefore) + " FE");
            long fed = StressTestEnergy.received(helper.getLevel().getBlockEntity(helper.absolutePos(NORMAL)));
            if (fedAtLeak[0] < 0) {
                fedAtLeak[0] = fed;
            }
            helper.assertTrue(fed > fedAtLeak[0], "The lectern got nothing after the shrieker leaked");
            LeakyHandlers.off(helper.absolutePos(BAD));
        });
    }

    /**
     * The same, but another mod's block pushes energy into the pull side inside its own transaction. The push must
     * return normally, take nothing (the shrieker keeps nothing), and hand the pushing block back a transaction it can
     * commit, with nothing left open after. Before P55 the push threw into the pushing block's code.
     */
    @GameTest(template = EMPTY, timeoutTicks = 60)
    public static void leakyEnergyDestinationOfAPushNeverJams(GameTestHelper helper) {
        int leaksBefore = LeakyHandlers.LEAKS.get();
        long heldBefore = LeakyHandlers.leakyEnergyHeld();
        helper.setBlock(SOURCE, Blocks.STONE.defaultBlockState()); // pushes only, no pulls
        line(helper, ModBlocks.energyPipes()[0], Blocks.SCULK_SHRIEKER);
        helper.runAfterDelay(10, () -> {
            EnergyHandler input = helper.getLevel().getCapability(Capabilities.Energy.BLOCK,
                    helper.absolutePos(new BlockPos(2, 1, 2)), Direction.WEST);
            helper.assertTrue(input != null, "Setup: the pull side offers no energy input");
            for (int push = 0; push < 2; push++) {
                int took;
                try (Transaction transaction = Transaction.openRoot()) {
                    took = input.insert(4_000, transaction);
                    transaction.commit();
                }
                assertNoOpenTransaction(helper);
                helper.assertTrue(took == 0, "The pipe took " + took + " FE with only the leaky shrieker to give it to");
            }
            helper.assertTrue(LeakyHandlers.LEAKS.get() > leaksBefore, "The leaky destination was never tried");
            helper.assertTrue(LeakyHandlers.leakyEnergyHeld() == heldBefore, "The shrieker kept "
                    + (LeakyHandlers.leakyEnergyHeld() - heldBefore) + " FE");
            LeakyHandlers.off(helper.absolutePos(BAD));
            helper.succeed();
        });
    }

    /**
     * The same skull, taking only 8 items per call, so the rest of the stack goes on to the normal chest in the same
     * transfer: the pipe opens its next move while the skull's transaction is still open. Nothing may be lost or left
     * open, and the normal chest gets all 64.
     */
    @GameTest(template = EMPTY, timeoutTicks = 200)
    public static void partlyTakingLeakyDestinationNeverJams(GameTestHelper helper) {
        int leaksBefore = LeakyHandlers.LEAKS.get();
        int heldBefore = LeakyHandlers.leakyPartialItemsHeld();
        LeakyHandlers.partial(helper.absolutePos(BAD));
        chestWithCobble(helper, SOURCE);
        helper.setBlock(NORMAL, Blocks.CHEST.defaultBlockState());
        line(helper, ModBlocks.ITEM_PIPE.get(), Blocks.SKELETON_SKULL);
        helper.onEachTick(() -> {
            assertNoOpenTransaction(helper);
            int total = count(helper, SOURCE) + count(helper, NORMAL) + LeakyHandlers.leakyPartialItemsHeld() - heldBefore;
            if (total != 64) {
                helper.fail("Cobblestone in the chests and the skull: " + total + " (should be 64)");
            }
        });
        helper.succeedWhen(() -> {
            helper.assertTrue(LeakyHandlers.LEAKS.get() > leaksBefore, "The leaky destination was never tried");
            helper.assertTrue(LeakyHandlers.leakyPartialItemsHeld() == heldBefore, "The skull kept "
                    + (LeakyHandlers.leakyPartialItemsHeld() - heldBefore) + " items");
            helper.assertTrue(count(helper, NORMAL) == 64, "The normal chest has " + count(helper, NORMAL));
            LeakyHandlers.off(helper.absolutePos(BAD));
        });
    }

    /**
     * An item source (beehive) that gives inside a transaction it never closes. Nothing may move or be left open while
     * it leaks; the destination must not be blamed for it: once the leak stops (tick 60), items reach the normal chest
     * well before a destination's 200-tick hold would have ended.
     */
    @GameTest(template = EMPTY, timeoutTicks = 200)
    public static void leakyItemSourceNeverJamsOrBlamesTheDestination(GameTestHelper helper) {
        int leaksBefore = LeakyHandlers.LEAKS.get();
        LeakyHandlers.resetItemSource();
        LeakyHandlers.on(helper.absolutePos(SOURCE));
        helper.setBlock(SOURCE, Blocks.BEEHIVE.defaultBlockState());
        helper.setBlock(NORMAL, Blocks.CHEST.defaultBlockState());
        line(helper, ModBlocks.ITEM_PIPE.get(), null);
        helper.onEachTick(() -> {
            assertNoOpenTransaction(helper);
            int total = LeakyHandlers.itemSourceLeft() + count(helper, NORMAL);
            if (total != 64) {
                helper.fail("Cobblestone in the source and the chest: " + total + " (should be 64)");
            }
        });
        helper.runAfterDelay(60, () -> {
            helper.assertTrue(LeakyHandlers.LEAKS.get() > leaksBefore, "The leaky source was never tried");
            helper.assertTrue(count(helper, NORMAL) == 0, "Items moved from a leaking source: " + count(helper, NORMAL));
            LeakyHandlers.stopItemSourceLeak();
        });
        helper.succeedWhen(() -> {
            helper.assertTrue(count(helper, NORMAL) > 0, "Nothing reached the chest after the leak stopped");
            LeakyHandlers.off(helper.absolutePos(SOURCE));
        });
    }

    /**
     * The same for energy (calibrated sculk sensor), with two lecterns, so the pipe also asks the source with a take it
     * rolls back (the trial) before splitting.
     */
    @GameTest(template = EMPTY, timeoutTicks = 200)
    public static void leakyEnergySourceNeverJamsOrBlamesTheDestination(GameTestHelper helper) {
        int leaksBefore = LeakyHandlers.LEAKS.get();
        long stock = 10_000_000L;
        LeakyHandlers.resetEnergySource(stock);
        LeakyHandlers.on(helper.absolutePos(SOURCE));
        helper.setBlock(SOURCE, Blocks.CALIBRATED_SCULK_SENSOR.defaultBlockState());
        helper.setBlock(NORMAL, Blocks.LECTERN.defaultBlockState());
        helper.setBlock(BAD, Blocks.LECTERN.defaultBlockState());
        line(helper, ModBlocks.energyPipes()[0], null);
        long[] before = {fed(helper)};
        helper.onEachTick(() -> {
            assertNoOpenTransaction(helper);
            long total = LeakyHandlers.energySourceLeft() + fed(helper) - before[0];
            if (total != stock) {
                helper.fail("FE in the source and the lecterns: " + total + " (should be " + stock + ")");
            }
        });
        helper.runAfterDelay(60, () -> {
            helper.assertTrue(LeakyHandlers.LEAKS.get() > leaksBefore, "The leaky source was never tried");
            helper.assertTrue(fed(helper) == before[0], "FE moved from a leaking source: " + (fed(helper) - before[0]));
            LeakyHandlers.stopEnergySourceLeak();
        });
        helper.succeedWhen(() -> {
            helper.assertTrue(fed(helper) > before[0], "No FE reached the lecterns after the leak stopped");
            LeakyHandlers.off(helper.absolutePos(SOURCE));
        });
    }

    private static long fed(GameTestHelper helper) {
        return StressTestEnergy.received(helper.getLevel().getBlockEntity(helper.absolutePos(NORMAL)))
                + StressTestEnergy.received(helper.getLevel().getBlockEntity(helper.absolutePos(BAD)));
    }

    /**
     * An item destination that says it took 10 more than it was offered. A handler that breaks the contract like that
     * gets nothing (the move is rolled back) and is left alone; the normal chest gets the stack.
     */
    @GameTest(template = EMPTY, timeoutTicks = 200)
    public static void overReportingItemDestinationGetsNothing(GameTestHelper helper) {
        int reportsBefore = LeakyHandlers.OVER_REPORTS.get();
        int heldBefore = LeakyHandlers.overItemsHeld();
        chestWithCobble(helper, SOURCE);
        helper.setBlock(NORMAL, Blocks.CHEST.defaultBlockState());
        line(helper, ModBlocks.ITEM_PIPE.get(), Blocks.SCULK_SENSOR);
        helper.succeedWhen(() -> {
            helper.assertTrue(LeakyHandlers.OVER_REPORTS.get() > reportsBefore, "The bad destination was never tried");
            helper.assertTrue(LeakyHandlers.overItemsHeld() == heldBefore, "The sensor kept "
                    + (LeakyHandlers.overItemsHeld() - heldBefore) + " items after saying it took more");
            helper.assertTrue(count(helper, NORMAL) == 64, "The normal chest has " + count(helper, NORMAL));
            LeakyHandlers.off(helper.absolutePos(BAD));
        });
    }

    /** The same for energy: the decorated pot gets nothing, the lectern is fed. */
    @GameTest(template = EMPTY, timeoutTicks = 200)
    public static void overReportingEnergyDestinationGetsNothing(GameTestHelper helper) {
        int reportsBefore = LeakyHandlers.OVER_REPORTS.get();
        long heldBefore = LeakyHandlers.overEnergyHeld();
        helper.setBlock(SOURCE, Blocks.DAYLIGHT_DETECTOR.defaultBlockState()); // endless dev source
        helper.setBlock(NORMAL, Blocks.LECTERN.defaultBlockState()); // counting dev sink
        line(helper, ModBlocks.energyPipes()[0], Blocks.DECORATED_POT);
        helper.succeedWhen(() -> {
            helper.assertTrue(LeakyHandlers.OVER_REPORTS.get() > reportsBefore, "The bad destination was never tried");
            helper.assertTrue(LeakyHandlers.overEnergyHeld() == heldBefore, "The pot kept "
                    + (LeakyHandlers.overEnergyHeld() - heldBefore) + " FE after saying it took more");
            helper.assertTrue(StressTestEnergy.received(helper.getLevel().getBlockEntity(helper.absolutePos(NORMAL))) > 0,
                    "The lectern got nothing");
            LeakyHandlers.off(helper.absolutePos(BAD));
        });
    }

    /** The same for fluid: the catalyst gets nothing, the bucket of water reaches the normal cauldron. */
    @GameTest(template = EMPTY, timeoutTicks = 200)
    public static void overReportingFluidDestinationGetsNothing(GameTestHelper helper) {
        int reportsBefore = LeakyHandlers.OVER_REPORTS.get();
        int heldBefore = LeakyHandlers.overFluidHeld();
        helper.setBlock(SOURCE, Blocks.WATER_CAULDRON.defaultBlockState().setValue(LayeredCauldronBlock.LEVEL, 3));
        helper.setBlock(NORMAL, Blocks.CAULDRON.defaultBlockState());
        line(helper, ModBlocks.FLUID_PIPE.get(), Blocks.SCULK_CATALYST);
        helper.succeedWhen(() -> {
            helper.assertTrue(LeakyHandlers.OVER_REPORTS.get() > reportsBefore, "The bad destination was never tried");
            helper.assertTrue(LeakyHandlers.overFluidHeld() == heldBefore, "The catalyst kept "
                    + (LeakyHandlers.overFluidHeld() - heldBefore) + " mB after saying it took more");
            helper.assertBlockPresent(Blocks.WATER_CAULDRON, NORMAL);
            LeakyHandlers.off(helper.absolutePos(BAD));
        });
    }
}
