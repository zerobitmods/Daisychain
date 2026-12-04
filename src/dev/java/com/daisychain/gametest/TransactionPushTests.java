package com.daisychain.gametest;

import com.daisychain.block.BasePipeBlock;
import com.daisychain.block.PipeDataBlockEntity;
import com.daisychain.block.PipeKind;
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
        cappedGenerator(helper, 6_000);
    }

    private static void cappedGenerator(GameTestHelper helper, int perCall) {
        BlockPos generatorPos = new BlockPos(1, 1, 2);
        helper.setBlock(generatorPos, Blocks.STRUCTURE_BLOCK.defaultBlockState());
        helper.setBlock(FIRST, ModBlocks.energyPipes()[0].defaultBlockState());
        helper.setBlock(FIRST.east(), ModBlocks.energyPipes()[0].defaultBlockState());
        BlockPos[] sinks = {FIRST.north(), FIRST.south(), FIRST.east().north(), FIRST.east().south()};
        for (BlockPos sink : sinks) {
            helper.setBlock(sink, Blocks.LECTERN.defaultBlockState());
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
}
