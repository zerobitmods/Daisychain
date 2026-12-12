package com.daisychain.gametest;

import com.daisychain.block.BasePipeBlock;
import com.daisychain.block.PipeDataBlockEntity;
import com.daisychain.block.PipeKind;
import com.daisychain.command.StressTestEnergy;
import com.daisychain.registry.ModBlocks;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.level.block.Blocks;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.transfer.energy.EnergyHandler;
import net.neoforged.neoforge.transfer.transaction.Transaction;

/**
 * 26.1 port (step P6): energy pushed into a pull side inside another mod's transaction. Under P5 the pipe took the
 * energy in that transaction but sent it on only when the transaction committed; if the same transaction also filled
 * the target, the room the pipe counted on was gone by then and the energy was lost. Now it moves inside the
 * transaction, and a rolled-back push leaves nothing behind (not even used-up speed).
 */
public final class TransactionPushTests {
    private static final String EMPTY = "empty";

    private TransactionPushTests() {
    }

    /**
     * Step P12: a generator next to a pull side, four lecterns (counting sinks) as destinations. The generator first
     * gives whatever it is asked, so the pipe stops asking it first (one transaction fewer per transfer) and offers what
     * it holds (if it skips asking). Then it starts giving at most 1,000 FE per call: from then on no tick may take more
     * than that from it, as when the pipe asks first (one call's worth per transfer, as on 1.21.1), and energy still
     * moves.
     */
    @GameTest(template = EMPTY, timeoutTicks = 120)
    public static void cappedGeneratorNeverGivesMoreThanOneCall(GameTestHelper helper) {
        cappedGenerator(helper, 1_000);
    }

    /**
     * The same with a per-call cap above each destination's share (four sinks share 20,000 FE, 5,000 each), so no
     * single move comes back short: the transfer must still take no more than 6,000 FE.
     */
    @GameTest(template = EMPTY, timeoutTicks = 120)
    public static void cappedGeneratorAboveShareNeverGivesMoreThanOneCall(GameTestHelper helper) {
        cappedGenerator(helper, 6_000, 4);
    }

    /**
     * Step P52: one destination, which takes the generator's whole 6,000 FE call and has room for more. The pipe skips
     * the rolled-back take there; a 6,000 FE move must still end the transfer (no second ask in the same tick).
     */
    @GameTest(template = EMPTY, timeoutTicks = 120)
    public static void cappedGeneratorOneDestinationNeverGivesMoreThanOneCall(GameTestHelper helper) {
        cappedGenerator(helper, 6_000, 1);
    }

    /**
     * Step P54: one destination, and a generator that says it holds 1,000 FE but gives whatever it is asked (like a
     * creative source reporting less than it gives). Each transfer must still move the pipe's full amount, as with the
     * rolled-back take before P52, not just the 1,000 FE it reports.
     */
    @GameTest(template = EMPTY, timeoutTicks = 120)
    public static void oneDestinationSourceReportingLessStillGivesFullAmount(GameTestHelper helper) {
        BlockPos generatorPos = new BlockPos(1, 1, 2);
        helper.setBlock(generatorPos, Blocks.STRUCTURE_BLOCK.defaultBlockState());
        helper.setBlock(FIRST, ModBlocks.energyPipes()[0].defaultBlockState());
        helper.setBlock(FIRST.north(), Blocks.LECTERN.defaultBlockState());
        BasePipeBlock.refreshArms(helper.getLevel(), helper.absolutePos(FIRST));
        BasePipeBlock.setPullSidesForTest(helper.getLevel(), helper.absolutePos(FIRST), 1 << Direction.WEST.get3DDataValue());
        CappedGenerator generator = CappedGenerator.of(helper.getLevel().getBlockEntity(helper.absolutePos(generatorPos)));
        generator.reported = 1_000;
        long full = com.daisychain.config.UpgradeSpeeds.energyFe(0);
        long[] last = {0};
        long[] best = {0};
        helper.onEachTick(() -> {
            best[0] = Math.max(best[0], generator.taken - last[0]);
            last[0] = generator.taken;
        });
        helper.runAfterDelay(80, () -> {
            helper.assertTrue(full > 1_000, "Setup: the pipe's amount (" + full + " FE) isn't above what it reports");
            helper.assertTrue(best[0] == full, "Most FE one tick took: " + best[0] + ", expected the pipe's full "
                    + full + " FE");
            helper.succeed();
        });
    }

    private static void cappedGenerator(GameTestHelper helper, int perCall) {
        cappedGenerator(helper, perCall, 4);
    }

    private static void cappedGenerator(GameTestHelper helper, int perCall, int sinkCount) {
        BlockPos generatorPos = new BlockPos(1, 1, 2);
        helper.setBlock(generatorPos, Blocks.STRUCTURE_BLOCK.defaultBlockState());
        helper.setBlock(FIRST, ModBlocks.energyPipes()[0].defaultBlockState());
        helper.setBlock(FIRST.east(), ModBlocks.energyPipes()[0].defaultBlockState());
        BlockPos[] sinks = {FIRST.north(), FIRST.south(), FIRST.east().north(), FIRST.east().south()};
        for (int i = 0; i < sinkCount; i++) {
            helper.setBlock(sinks[i], Blocks.LECTERN.defaultBlockState());
        }
        BasePipeBlock.refreshArms(helper.getLevel(), helper.absolutePos(FIRST));
        BasePipeBlock.refreshArms(helper.getLevel(), helper.absolutePos(FIRST.east()));
        BasePipeBlock.setPullSidesForTest(helper.getLevel(), helper.absolutePos(FIRST), 1 << Direction.WEST.get3DDataValue());
        CappedGenerator generator = CappedGenerator.of(helper.getLevel().getBlockEntity(helper.absolutePos(generatorPos)));
        long[] last = {0};
        long[] takenAtCap = {-1};
        helper.onEachTick(() -> {
            long delta = generator.taken - last[0];
            last[0] = generator.taken;
            if (takenAtCap[0] >= 0 && delta > perCall) {
                helper.fail("One tick took " + delta + " FE from a generator that gives " + perCall + " FE per call");
            }
            if (takenAtCap[0] < 0 && helper.getTick() >= 40) {
                helper.assertTrue(generator.taken > 0, "Setup: nothing was taken before the cap");
                generator.perCall = perCall;
                takenAtCap[0] = generator.taken;
            }
        });
        helper.runAfterDelay(100, () -> {
            helper.assertTrue(generator.taken > takenAtCap[0], "Nothing was taken after the cap");
            helper.succeed();
        });
    }

    /**
     * Stone | pipe pulling from it | pipe | bell (DrainingSink, 4,000 FE of room). In one transaction: push 4,000 FE into
     * the pull side, put 4,000 FE straight into the bell, commit. Whatever the pipe accepted must reach the bell.
     */
    @GameTest(template = EMPTY, timeoutTicks = 40)
    public static void pushAndDirectFillInOneTransactionLosesNothing(GameTestHelper helper) {
        line(helper);
        helper.runAfterDelay(10, () -> {
            EnergyHandler input = input(helper);
            DrainingSink bell = bell(helper);
            bell.settle();
            long before = bell.received;
            int viaPipe;
            int direct;
            try (Transaction transaction = Transaction.openRoot()) {
                viaPipe = input.insert(DrainingSink.CAPACITY, transaction);
                direct = bell.insert(DrainingSink.CAPACITY, transaction);
                transaction.commit();
            }
            long arrivedViaPipe = bell.received - before - direct;
            helper.assertTrue(viaPipe > 0, "Setup: the pull side took nothing");
            helper.assertTrue(arrivedViaPipe == viaPipe, "The pipe took " + viaPipe + " FE but " + arrivedViaPipe
                    + " FE reached the bell (the rest is gone)");
            helper.succeed();
        });
    }

    /**
     * Same line, pull side limited to 1,000 FE per transfer (Batch), so its speed runs out before the bell is full. Push
     * into it in a transaction that is rolled back: the bell gets nothing. Then push again in the same tick and commit:
     * the side takes as much as the first time (the cancelled push didn't use up its speed).
     */
    @GameTest(template = EMPTY, timeoutTicks = 40)
    public static void rolledBackPushLeavesNothing(GameTestHelper helper) {
        line(helper);
        if (!(helper.getLevel().getBlockEntity(helper.absolutePos(FIRST)) instanceof PipeDataBlockEntity data)) {
            throw new IllegalStateException("Setup: no pipe data at the first pipe");
        }
        data.applySetting(Direction.WEST, PipeDataBlockEntity.SETTING_BATCH, 1_000, PipeKind.ENERGY_RES);
        helper.runAfterDelay(10, () -> {
            EnergyHandler input = input(helper);
            DrainingSink bell = bell(helper);
            bell.settle();
            long before = bell.received;
            int cancelled;
            try (Transaction transaction = Transaction.openRoot()) {
                cancelled = input.insert(DrainingSink.CAPACITY, transaction);
            }
            helper.assertTrue(cancelled == 1_000, "Setup: the pull side took " + cancelled + " FE, not its 1,000 FE batch");
            helper.assertTrue(bell.received == before, "A rolled-back push still reached the bell");
            int kept;
            try (Transaction transaction = Transaction.openRoot()) {
                kept = input.insert(DrainingSink.CAPACITY, transaction);
                transaction.commit();
            }
            helper.assertTrue(kept == cancelled, "After a rolled-back push of " + cancelled + " FE the side took only "
                    + kept + " FE in the same tick (the cancelled push used up its speed)");
            helper.assertTrue(bell.received - before == kept, "The pipe took " + kept + " FE but "
                    + (bell.received - before) + " FE reached the bell");
            helper.succeed();
        });
    }

    /**
     * Step P37: the same line with a second bell beside the second pipe, pull side limited to 1,001 FE per transfer, so
     * every push splits 501 / 500 and the extra FE takes turns between the bells. Push and commit; next time, push in a
     * transaction that is rolled back, then push and commit: the extra FE must go to the other bell, as if the
     * cancelled push never happened (1.21.1's simulated push didn't move the turn either).
     */
    @GameTest(template = EMPTY, timeoutTicks = 60)
    public static void rolledBackPushKeepsTheTurn(GameTestHelper helper) {
        line(helper);
        BlockPos secondBell = FIRST.east().north();
        helper.setBlock(secondBell, Blocks.BELL.defaultBlockState());
        BasePipeBlock.refreshArms(helper.getLevel(), helper.absolutePos(FIRST.east()));
        if (!(helper.getLevel().getBlockEntity(helper.absolutePos(FIRST)) instanceof PipeDataBlockEntity data)) {
            throw new IllegalStateException("Setup: no pipe data at the first pipe");
        }
        data.applySetting(Direction.WEST, PipeDataBlockEntity.SETTING_BATCH, 1_001, PipeKind.ENERGY_RES);
        int[] firstExtra = {-1};
        helper.runAfterDelay(10, () -> firstExtra[0] = extraGoesTo(helper, secondBell, false));
        helper.runAfterDelay(20, () -> {
            extraGoesTo(helper, secondBell, true);
            int second = extraGoesTo(helper, secondBell, false);
            helper.assertTrue(second != firstExtra[0], "The extra FE went to bell " + second + " twice in a row: the "
                    + "rolled-back push in between took a turn");
            helper.succeed();
        });
    }

    /** One push of 4,000 FE (committed or rolled back); returns which bell got the extra FE (0 = first, 1 = second). */
    private static int extraGoesTo(GameTestHelper helper, BlockPos secondBell, boolean rollBack) {
        DrainingSink first = bell(helper);
        DrainingSink second = DrainingSink.of(helper.getLevel().getBlockEntity(helper.absolutePos(secondBell)));
        first.settle();
        second.settle();
        long firstBefore = first.received;
        long secondBefore = second.received;
        int moved;
        try (Transaction transaction = Transaction.openRoot()) {
            moved = input(helper).insert(DrainingSink.CAPACITY, transaction);
            if (!rollBack) {
                transaction.commit();
            }
        }
        helper.assertTrue(moved == 1_001, "Setup: the pull side took " + moved + " FE, not its 1,001 FE batch");
        if (rollBack) {
            return -1;
        }
        long toFirst = first.received - firstBefore;
        long toSecond = second.received - secondBefore;
        helper.assertTrue(toFirst + toSecond == 1_001 && Math.abs(toFirst - toSecond) == 1,
                "Setup: the bells got " + toFirst + " and " + toSecond + " FE, not 501 and 500");
        return toFirst > toSecond ? 0 : 1;
    }

    private static final BlockPos FIRST = new BlockPos(2, 1, 2);
    private static final BlockPos BELL = new BlockPos(4, 1, 2);

    /** Stone | basic energy pipe pulling west from it | basic energy pipe | bell (DrainingSink). */
    private static void line(GameTestHelper helper) {
        helper.setBlock(new BlockPos(1, 1, 2), Blocks.STONE.defaultBlockState());
        helper.setBlock(FIRST, ModBlocks.energyPipes()[0].defaultBlockState());
        helper.setBlock(FIRST.east(), ModBlocks.energyPipes()[0].defaultBlockState());
        helper.setBlock(BELL, Blocks.BELL.defaultBlockState());
        BasePipeBlock.refreshArms(helper.getLevel(), helper.absolutePos(FIRST));
        BasePipeBlock.refreshArms(helper.getLevel(), helper.absolutePos(FIRST.east()));
        BasePipeBlock.setPullSidesForTest(helper.getLevel(), helper.absolutePos(FIRST), 1 << Direction.WEST.get3DDataValue());
    }

    private static EnergyHandler input(GameTestHelper helper) {
        EnergyHandler input = helper.getLevel().getCapability(Capabilities.Energy.BLOCK, helper.absolutePos(FIRST),
                Direction.WEST);
        helper.assertTrue(input != null, "Setup: the pull side offers no energy input");
        return input;
    }

    private static DrainingSink bell(GameTestHelper helper) {
        return DrainingSink.of(helper.getLevel().getBlockEntity(helper.absolutePos(BELL)));
    }

    @GameTest(template = EMPTY, timeoutTicks = 50, batch = "audit")
    public static void auditRouteLimit(GameTestHelper helper) {
        helper.setBlock(FIRST.west(), Blocks.STONE.defaultBlockState());
        helper.setBlock(FIRST, ModBlocks.energyPipes()[1].defaultBlockState());
        helper.setBlock(FIRST.east(), ModBlocks.energyPipes()[0].defaultBlockState());
        helper.setBlock(FIRST.north(), Blocks.LECTERN.defaultBlockState());
        helper.setBlock(BELL, Blocks.LECTERN.defaultBlockState());
        BasePipeBlock.refreshArms(helper.getLevel(), helper.absolutePos(FIRST));
        BasePipeBlock.refreshArms(helper.getLevel(), helper.absolutePos(FIRST.east()));
        BasePipeBlock.setPullSidesForTest(helper.getLevel(), helper.absolutePos(FIRST), 1 << Direction.WEST.get3DDataValue());
        var slowPipe = helper.absolutePos(FIRST.east());
        BasePipeBlock.ensureData(helper.getLevel(), slowPipe);
        helper.runAfterDelay(10, () -> {
            var input = input(helper);
            int simulated = TestEnergy.insert(input, 50_000, true);
            helper.assertTrue(simulated == 50_000, "Simulation predicted " + simulated);
            int first = TestEnergy.insert(input, 50_000, false);
            // Resort in the same tick. Neither the simulation nor a priority edit resets the limit.
            ((PipeDataBlockEntity) helper.getLevel().getBlockEntity(slowPipe)).applySetting(
                    Direction.EAST, PipeDataBlockEntity.SETTING_PRIORITY, 1, PipeKind.ENERGY_RES);
            int second = TestEnergy.insert(input, 50_000, false);
            long slow = StressTestEnergy.received(
                    helper.getLevel().getBlockEntity(helper.absolutePos(BELL)));
            long fast = StressTestEnergy.received(
                    helper.getLevel().getBlockEntity(helper.absolutePos(FIRST.north())));
            helper.assertTrue(first + second == 100_000 && slow == 20_000 && fast == 80_000,
                    "Two pushes " + first + " and " + second + ", slow got " + slow + ", fast got " + fast);
            helper.succeed();
        });
    }
}
