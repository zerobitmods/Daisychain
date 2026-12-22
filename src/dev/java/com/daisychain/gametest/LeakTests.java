package com.daisychain.gametest;

import com.daisychain.block.BasePipeBlock;
import com.daisychain.block.PipeDataBlockEntity;
import com.daisychain.block.PipeKind;
import com.daisychain.command.StressTestEnergy;
import com.daisychain.network.NetworkManager;
import com.daisychain.network.NetworkTestAccess;
import com.daisychain.registry.ModBlocks;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.Container;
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

    /** Cobblestone in a container block (chest, hopper). */
    private static int cobble(GameTestHelper helper, BlockPos pos) {
        int total = 0;
        if (helper.getLevel().getBlockEntity(helper.absolutePos(pos)) instanceof Container box) {
            for (int i = 0; i < box.getContainerSize(); i++) {
                if (box.getItem(i).is(Items.COBBLESTONE)) {
                    total += box.getItem(i).getCount();
                }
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

    /**
     * No transaction may be left open on the server thread between ticks (a leftover one blocks every transfer). Step
     * P56: and the tick's backstop must never have had to close one: every leak is handled in the transfer it happens in.
     */
    private static void assertNoOpenTransaction(GameTestHelper helper) {
        if (Transaction.getLifecycle() != Transaction.Lifecycle.NONE) {
            helper.fail("A transaction was left open on the server thread: " + Transaction.getLifecycle());
        }
        if (NetworkTestAccess.closedAfterTick() != 0) {
            helper.fail("The pipes' tick backstop closed " + NetworkTestAccess.closedAfterTick()
                    + " transaction(s) a transfer didn't");
        }
    }

    /**
     * An item destination that keeps what it takes in a transaction it never closes. The pipe must close what it left
     * open, roll its own move back (the skull keeps nothing), leave the skull alone, and fill the normal chest; the
     * server thread must be left with no open transaction. Before P55 the pipe's own close threw out of the level tick.
     */
    @GameTest(template = EMPTY, timeoutTicks = 200)
    public static void leakyItemDestinationNeverJams(GameTestHelper helper) {
        int leaksBefore = LeakyHandlers.LEAKY_ITEMS.bugs;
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
            helper.assertTrue(LeakyHandlers.LEAKY_ITEMS.bugs > leaksBefore, "The leaky destination was never tried");
            helper.assertTrue(LeakyHandlers.leakyItemsHeld() == heldBefore, "The skull kept "
                    + (LeakyHandlers.leakyItemsHeld() - heldBefore) + " items");
            helper.assertTrue(count(helper, NORMAL) == 64, "The normal chest has " + count(helper, NORMAL));
            LeakyHandlers.off(helper.absolutePos(BAD));
        });
    }

    /** The same for energy: the shrieker keeps nothing, the lectern is fed, nothing is left open. */
    @GameTest(template = EMPTY, timeoutTicks = 200)
    public static void leakyEnergyDestinationNeverJams(GameTestHelper helper) {
        LeakyHandlers.LeakyEnergy shrieker = LeakyHandlers.leakyEnergy(helper.absolutePos(BAD));
        helper.setBlock(SOURCE, Blocks.DAYLIGHT_DETECTOR.defaultBlockState()); // endless dev source
        helper.setBlock(NORMAL, Blocks.LECTERN.defaultBlockState()); // counting dev sink
        line(helper, ModBlocks.energyPipes()[0], Blocks.SCULK_SHRIEKER);
        long[] fedAtLeak = {-1};
        helper.onEachTick(() -> assertNoOpenTransaction(helper));
        helper.succeedWhen(() -> {
            helper.assertTrue(shrieker.bugs > 0, "The leaky destination was never tried");
            helper.assertTrue(shrieker.held == 0, "The shrieker kept " + shrieker.held + " FE");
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
        LeakyHandlers.LeakyEnergy shrieker = LeakyHandlers.leakyEnergy(helper.absolutePos(BAD));
        helper.setBlock(SOURCE, Blocks.STONE.defaultBlockState()); // pushes only, no pulls
        line(helper, ModBlocks.energyPipes()[0], Blocks.SCULK_SHRIEKER);
        helper.runAfterDelay(10, () -> {
            EnergyHandler input = helper.getLevel().getCapability(Capabilities.Energy.BLOCK,
                    helper.absolutePos(new BlockPos(2, 1, 2)), Direction.WEST);
            helper.assertTrue(input != null, "Setup: the pull side offers no energy input");
            int bugsAtStart = shrieker.bugs; // step P57: read here, nothing else runs meanwhile
            int bugsAfterFirst = -1;
            for (int push = 0; push < 2; push++) {
                if (push == 1) {
                    bugsAfterFirst = shrieker.bugs;
                }
                int took;
                try (Transaction transaction = Transaction.openRoot()) {
                    took = input.insert(4_000, transaction);
                    transaction.commit();
                }
                assertNoOpenTransaction(helper);
                helper.assertTrue(took == 0, "The pipe took " + took + " FE with only the leaky shrieker to give it to");
            }
            helper.assertTrue(bugsAfterFirst > bugsAtStart, "The first push never reached the shrieker");
            // Step P56: nothing else runs during this lambda, so the shrieker's own count tells: it was left alone.
            helper.assertTrue(shrieker.bugs == bugsAfterFirst,
                    "The shrieker was asked again on the second push (it should be left alone a while)");
            helper.assertTrue(shrieker.held == 0, "The shrieker kept " + shrieker.held + " FE");
            LeakyHandlers.off(helper.absolutePos(BAD));
            helper.succeed();
        });
    }

    /**
     * An item source (beehive) that gives inside a transaction it never closes. Nothing may be taken from it or left
     * open; the side pulling from it stops for a long while (step P58), and the destination isn't blamed: a clean chest
     * beside the last pipe keeps filling the normal chest.
     */
    @GameTest(template = EMPTY, timeoutTicks = 200)
    public static void leakyItemSourceIsHeldOffAndNeverBlamesTheDestination(GameTestHelper helper) {
        int bugsBefore = LeakyHandlers.ITEM_SOURCE.bugs;
        LeakyHandlers.resetItemSource();
        LeakyHandlers.on(helper.absolutePos(SOURCE));
        helper.setBlock(SOURCE, Blocks.BEEHIVE.defaultBlockState());
        chestWithCobble(helper, CLEAN);
        helper.setBlock(NORMAL, Blocks.CHEST.defaultBlockState());
        line(helper, ModBlocks.ITEM_PIPE.get(), null);
        pullAlsoFromClean(helper);
        helper.onEachTick(() -> {
            assertNoOpenTransaction(helper);
            if (LeakyHandlers.itemSourceLeft() != 64) {
                helper.fail("The leaky source has " + LeakyHandlers.itemSourceLeft() + " (should keep 64)");
            }
            int total = count(helper, CLEAN) + count(helper, NORMAL);
            if (total != 64) {
                helper.fail("Cobblestone in the clean and the normal chest: " + total + " (should be 64)");
            }
        });
        helper.succeedWhen(() -> {
            int bugs = LeakyHandlers.ITEM_SOURCE.bugs - bugsBefore;
            helper.assertTrue(bugs > 0, "The leaky source was never tried");
            helper.assertTrue(bugs <= 2, "The leaky source was asked " + bugs + " times (it should be left alone)");
            helper.assertTrue(count(helper, NORMAL) == 64, "The normal chest has " + count(helper, NORMAL));
            LeakyHandlers.off(helper.absolutePos(SOURCE));
        });
    }

    /**
     * The same for energy (calibrated sculk sensor), with two lecterns, so the pipe also asks the source with a take it
     * rolls back (the trial) before splitting; an endless source beside the last pipe keeps feeding them.
     */
    @GameTest(template = EMPTY, timeoutTicks = 200)
    public static void leakyEnergySourceIsHeldOffAndNeverBlamesTheDestination(GameTestHelper helper) {
        long stock = 10_000_000L;
        LeakyHandlers.EnergySource source = LeakyHandlers.energySource(helper.absolutePos(SOURCE), stock, true);
        helper.setBlock(SOURCE, Blocks.CALIBRATED_SCULK_SENSOR.defaultBlockState());
        LeakyHandlers.energySource(helper.absolutePos(CLEAN), stock, false); // a clean one, same kind of block
        helper.setBlock(CLEAN, Blocks.CALIBRATED_SCULK_SENSOR.defaultBlockState());
        helper.setBlock(NORMAL, Blocks.LECTERN.defaultBlockState());
        helper.setBlock(BAD, Blocks.LECTERN.defaultBlockState());
        line(helper, ModBlocks.energyPipes()[0], null);
        pullAlsoFromClean(helper);
        long[] fedAt = {-1};
        helper.onEachTick(() -> {
            assertNoOpenTransaction(helper);
            if (source.left != stock) {
                helper.fail("The leaky source has " + source.left + " FE (should keep " + stock + ")");
            }
        });
        helper.runAfterDelay(40, () -> fedAt[0] = fed(helper));
        helper.succeedWhen(() -> {
            helper.assertTrue(source.bugs > 0, "The leaky source was never tried");
            helper.assertTrue(source.bugs <= 3, "The leaky source was asked " + source.bugs + " times (it should be "
                    + "left alone)");
            helper.assertTrue(fedAt[0] >= 0 && fed(helper) > fedAt[0], "The lecterns stopped getting FE");
        });
    }

    /**
     * Step P58: a leaking source holds its pull side off for an hour, but only while that block is there: replaced by a
     * working one, the side runs again at once.
     */
    @GameTest(template = EMPTY, timeoutTicks = 200)
    public static void replacedLeakySourceIsPulledFromAgain(GameTestHelper helper) {
        LeakyHandlers.EnergySource source = LeakyHandlers.energySource(helper.absolutePos(SOURCE), 10_000_000L, true);
        helper.setBlock(SOURCE, Blocks.CALIBRATED_SCULK_SENSOR.defaultBlockState());
        helper.setBlock(NORMAL, Blocks.LECTERN.defaultBlockState()); // counting dev sink
        line(helper, ModBlocks.energyPipes()[0], null);
        long[] replacedAt = {-1};
        helper.onEachTick(() -> {
            assertNoOpenTransaction(helper);
            if (replacedAt[0] < 0 && source.bugs > 0) {
                replacedAt[0] = helper.getTick();
                helper.setBlock(SOURCE, Blocks.DAYLIGHT_DETECTOR.defaultBlockState()); // endless dev source
            }
        });
        helper.succeedWhen(() -> {
            helper.assertTrue(replacedAt[0] >= 0, "The leaky source was never tried");
            helper.assertTrue(StressTestEnergy.received(helper.getLevel().getBlockEntity(helper.absolutePos(NORMAL))) > 0,
                    "The lectern got nothing from the new source");
        });
    }

    /** The same for a side with numbered channels: the hold it kept for the old block must not outlive that block. */
    @GameTest(template = EMPTY, timeoutTicks = 200)
    public static void replacedLeakySourceOfAChannelIsPulledFromAgain(GameTestHelper helper) {
        LeakyHandlers.EnergySource source = LeakyHandlers.energySource(helper.absolutePos(SOURCE), 10_000_000L, true);
        helper.setBlock(SOURCE, Blocks.CALIBRATED_SCULK_SENSOR.defaultBlockState());
        helper.setBlock(NORMAL, Blocks.LECTERN.defaultBlockState()); // counting dev sink
        line(helper, ModBlocks.energyPipes()[0], null);
        ((PipeDataBlockEntity) helper.getLevel().getBlockEntity(helper.absolutePos(SOURCE.east())))
                .configureChannel(Direction.WEST, 7, false, true, false); // channel 1 stays on, so the face has two
        long[] heldAt = {-1};
        helper.onEachTick(() -> {
            assertNoOpenTransaction(helper);
            if (heldAt[0] < 0 && source.bugs > 0) {
                heldAt[0] = helper.getTick();
            }
            // Not a daylight detector: its redstone signal alone would wake the side.
            if (heldAt[0] >= 0 && helper.getTick() == heldAt[0] + 15) {
                helper.setBlock(SOURCE, Blocks.AIR.defaultBlockState());
                LeakyHandlers.energySource(helper.absolutePos(SOURCE), 10_000_000L, false);
                helper.setBlock(SOURCE, Blocks.CALIBRATED_SCULK_SENSOR.defaultBlockState());
            }
        });
        helper.succeedWhen(() -> {
            helper.assertTrue(heldAt[0] >= 0, "The leaky source was never tried");
            helper.assertTrue(StressTestEnergy.received(helper.getLevel().getBlockEntity(helper.absolutePos(NORMAL))) > 0,
                    "The lectern got nothing from the new source");
        });
    }

    /**
     * Step P58 (fourth review): a held source stays held while it is the same block, whatever signals a change: its
     * capability invalidated (a mod reconfiguring it) or a block update next to the pipe.
     */
    @GameTest(template = EMPTY, timeoutTicks = 200)
    public static void heldSourceStaysHeldWhileItIsTheSameBlock(GameTestHelper helper) {
        LeakyHandlers.EnergySource source = LeakyHandlers.energySource(helper.absolutePos(SOURCE), 10_000_000L, true);
        helper.setBlock(SOURCE, Blocks.CALIBRATED_SCULK_SENSOR.defaultBlockState());
        helper.setBlock(NORMAL, Blocks.LECTERN.defaultBlockState());
        line(helper, ModBlocks.energyPipes()[0], null);
        long[] heldAt = {-1};
        int[] bugsHeld = {-1};
        helper.onEachTick(() -> {
            assertNoOpenTransaction(helper);
            long tick = helper.getTick();
            if (heldAt[0] < 0 && source.bugs > 0) {
                heldAt[0] = tick;
            }
            if (heldAt[0] < 0 || tick < heldAt[0] + 5) {
                return;
            }
            if (bugsHeld[0] < 0) {
                bugsHeld[0] = source.bugs; // its first transfer is over
            } else if (source.bugs > bugsHeld[0]) {
                helper.fail("The leaky source was asked again after a change that didn't replace it");
            }
            if (tick % 10 == 0) {
                helper.getLevel().invalidateCapabilities(helper.absolutePos(SOURCE));
                helper.getLevel().updateNeighborsAt(helper.absolutePos(SOURCE), Blocks.CALIBRATED_SCULK_SENSOR);
            }
        });
        helper.succeedWhen(() -> helper.assertTrue(heldAt[0] >= 0 && helper.getTick() >= heldAt[0] + 100,
                "Waiting"));
    }

    /** A held source whose capability lookup throws when it signals a change: the server must live, the hold stays. */
    @GameTest(template = EMPTY, timeoutTicks = 200)
    public static void heldSourceMayThrowWhenLookedUp(GameTestHelper helper) {
        LeakyHandlers.EnergySource source = LeakyHandlers.energySource(helper.absolutePos(SOURCE), 10_000_000L, true);
        helper.setBlock(SOURCE, Blocks.CALIBRATED_SCULK_SENSOR.defaultBlockState());
        helper.setBlock(NORMAL, Blocks.LECTERN.defaultBlockState());
        line(helper, ModBlocks.energyPipes()[0], null);
        long[] heldAt = {-1};
        helper.onEachTick(() -> {
            if (heldAt[0] < 0 && source.bugs > 0) {
                heldAt[0] = helper.getTick();
            }
            if (heldAt[0] >= 0 && helper.getTick() == heldAt[0] + 5) {
                source.lookupThrows = true;
                helper.getLevel().invalidateCapabilities(helper.absolutePos(SOURCE));
            }
        });
        helper.succeedWhen(() -> {
            helper.assertTrue(heldAt[0] >= 0 && helper.getTick() >= heldAt[0] + 60, "Waiting");
            source.lookupThrows = false;
        });
    }

    /**
     * Step P58 (re-check): a held source whose capability was invalidated once (same block) is still noticed when it is
     * later replaced without a block update (a mod's setBlock without neighbour updates).
     */
    @GameTest(template = EMPTY, timeoutTicks = 200)
    public static void heldSourceReplacedWithoutABlockUpdateIsPulledFromAgain(GameTestHelper helper) {
        LeakyHandlers.EnergySource source = LeakyHandlers.energySource(helper.absolutePos(SOURCE), 10_000_000L, true);
        helper.setBlock(SOURCE, Blocks.CALIBRATED_SCULK_SENSOR.defaultBlockState());
        helper.setBlock(NORMAL, Blocks.LECTERN.defaultBlockState());
        line(helper, ModBlocks.energyPipes()[0], null);
        long[] heldAt = {-1};
        helper.onEachTick(() -> {
            assertNoOpenTransaction(helper);
            long tick = helper.getTick();
            if (heldAt[0] < 0 && source.bugs > 0) {
                heldAt[0] = tick;
            }
            if (heldAt[0] >= 0 && tick == heldAt[0] + 5) {
                helper.getLevel().invalidateCapabilities(helper.absolutePos(SOURCE)); // same block: stays held
            }
            // Replaced by a working source of the same kind without telling the neighbours (a daylight detector would
            // send its own block update when its output changes).
            int quiet = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE;
            if (heldAt[0] >= 0 && tick == heldAt[0] + 15) {
                helper.getLevel().setBlock(helper.absolutePos(SOURCE), Blocks.AIR.defaultBlockState(), quiet);
            }
            if (heldAt[0] >= 0 && tick == heldAt[0] + 16) {
                LeakyHandlers.energySource(helper.absolutePos(SOURCE), 10_000_000L, false);
                helper.getLevel().setBlock(helper.absolutePos(SOURCE), Blocks.CALIBRATED_SCULK_SENSOR.defaultBlockState(),
                        quiet);
            }
        });
        helper.succeedWhen(() -> {
            helper.assertTrue(heldAt[0] >= 0, "The leaky source was never tried");
            helper.assertTrue(StressTestEnergy.received(helper.getLevel().getBlockEntity(helper.absolutePos(NORMAL))) > 0,
                    "The lectern got nothing from the new source");
        });
    }

    /** Step P58 (fourth review): a held destination stays held when its network is rebuilt (a pipe placed). */
    @GameTest(template = EMPTY, timeoutTicks = 200)
    public static void heldDestinationStaysHeldAfterARebuild(GameTestHelper helper) {
        LeakyHandlers.LeakyEnergy shrieker = LeakyHandlers.leakyEnergy(helper.absolutePos(BAD));
        helper.setBlock(SOURCE, Blocks.DAYLIGHT_DETECTOR.defaultBlockState()); // endless dev source
        helper.setBlock(NORMAL, Blocks.LECTERN.defaultBlockState());
        line(helper, ModBlocks.energyPipes()[0], Blocks.SCULK_SHRIEKER);
        long[] heldAt = {-1};
        int[] bugsHeld = {-1};
        long[] fedAtRebuild = {-1};
        helper.onEachTick(() -> {
            assertNoOpenTransaction(helper);
            long tick = helper.getTick();
            if (heldAt[0] < 0 && shrieker.bugs > 0) {
                heldAt[0] = tick;
            }
            if (heldAt[0] < 0 || tick < heldAt[0] + 5) {
                return;
            }
            if (bugsHeld[0] < 0) {
                bugsHeld[0] = shrieker.bugs;
                BlockPos extra = new BlockPos(2, 1, 1);
                helper.setBlock(extra, ModBlocks.energyPipes()[0].defaultBlockState());
                BasePipeBlock.refreshArms(helper.getLevel(), helper.absolutePos(extra));
                BasePipeBlock.refreshArms(helper.getLevel(), helper.absolutePos(new BlockPos(2, 1, 2)));
                fedAtRebuild[0] = StressTestEnergy.received(helper.getLevel().getBlockEntity(helper.absolutePos(NORMAL)));
            } else if (shrieker.bugs > bugsHeld[0]) {
                helper.fail("The leaky destination was asked again after its network was rebuilt");
            }
        });
        helper.succeedWhen(() -> {
            helper.assertTrue(heldAt[0] >= 0 && helper.getTick() >= heldAt[0] + 100, "Waiting");
            helper.assertTrue(StressTestEnergy.received(helper.getLevel().getBlockEntity(helper.absolutePos(NORMAL)))
                    > fedAtRebuild[0], "The lectern got nothing after the rebuild");
            LeakyHandlers.off(helper.absolutePos(BAD));
        });
    }

    /**
     * Step P58 (fourth review): a universal pipe pulling items, fluids and energy from one block stops asking it for
     * the rest as soon as it leaks giving items.
     */
    @GameTest(template = EMPTY, timeoutTicks = 200)
    public static void universalPipeAsksALeakingSourceNothingMore(GameTestHelper helper) {
        checkLeakingSource(helper, false);
    }

    @GameTest(template = EMPTY, timeoutTicks = 200)
    public static void channelsShareTheLeakingSourceHold(GameTestHelper helper) {
        checkLeakingSource(helper, true);
    }

    private static void checkLeakingSource(GameTestHelper helper, boolean numbered) {
        LeakyHandlers.ItemSource items = LeakyHandlers.itemSource(helper.absolutePos(SOURCE), 64, true);
        LeakyHandlers.EnergySource energy = LeakyHandlers.energySource(helper.absolutePos(SOURCE), 10_000_000L, false);
        helper.setBlock(SOURCE, Blocks.CALIBRATED_SCULK_SENSOR.defaultBlockState());
        helper.setBlock(NORMAL, Blocks.CHEST.defaultBlockState());
        helper.setBlock(BAD, Blocks.LECTERN.defaultBlockState());
        line(helper, ModBlocks.UNIVERSAL_PIPE.get(), null);
        if (numbered) {
            var pipe = (PipeDataBlockEntity) helper.getLevel().getBlockEntity(helper.absolutePos(SOURCE.east()));
            pipe.configureChannel(Direction.WEST, 7, false, true, false);
        }
        helper.onEachTick(() -> {
            assertNoOpenTransaction(helper);
            if (energy.asks > 0) {
                helper.fail("The leaking block was asked for energy " + energy.asks + " times");
            }
        });
        helper.succeedWhen(() -> {
            helper.assertTrue(items.bugs > 0, "The leaky items were never tried");
            helper.assertTrue(helper.getTick() >= 100, "Waiting");
        });
    }

    /** Step P58: the same for a leaking destination: replaced by a working one, it is filled again at once. */
    @GameTest(template = EMPTY, timeoutTicks = 200)
    public static void replacedLeakyDestinationIsFilledAgain(GameTestHelper helper) {
        LeakyHandlers.LeakyEnergy shrieker = LeakyHandlers.leakyEnergy(helper.absolutePos(BAD));
        helper.setBlock(SOURCE, Blocks.DAYLIGHT_DETECTOR.defaultBlockState()); // endless dev source
        line(helper, ModBlocks.energyPipes()[0], Blocks.SCULK_SHRIEKER);
        long[] replacedAt = {-1};
        helper.onEachTick(() -> {
            assertNoOpenTransaction(helper);
            if (replacedAt[0] < 0 && shrieker.bugs > 0) {
                replacedAt[0] = helper.getTick();
                helper.setBlock(BAD, Blocks.LECTERN.defaultBlockState()); // counting dev sink
            }
        });
        helper.succeedWhen(() -> {
            helper.assertTrue(replacedAt[0] >= 0, "The leaky destination was never tried");
            helper.assertTrue(StressTestEnergy.received(helper.getLevel().getBlockEntity(helper.absolutePos(BAD))) > 0,
                    "The lectern that replaced the leaky block got nothing");
            LeakyHandlers.off(helper.absolutePos(BAD));
        });
    }

    /** Step P58: a clean source north of the last pipe, a second pull side on the same network. */
    private static final BlockPos CLEAN = new BlockPos(4, 1, 1);

    private static void pullAlsoFromClean(GameTestHelper helper) {
        BasePipeBlock.refreshArms(helper.getLevel(), helper.absolutePos(new BlockPos(4, 1, 2)));
        BasePipeBlock.setPullSidesForTest(helper.getLevel(), helper.absolutePos(new BlockPos(4, 1, 2)),
                1 << Direction.NORTH.get3DDataValue());
    }

    private static long fed(GameTestHelper helper) {
        return StressTestEnergy.received(helper.getLevel().getBlockEntity(helper.absolutePos(NORMAL)))
                + StressTestEnergy.received(helper.getLevel().getBlockEntity(helper.absolutePos(BAD)));
    }

    /**
     * Step P56: the source and the leaky destination are two faces of one store (a command block gives, a trial spawner
     * takes and leaks). Nothing may ever be made out of nothing: the store and the normal chest always hold 64. Before
     * P56 the store's undo record for the take sat under the leaked transaction, and the rollback left 128.
     */
    @GameTest(template = EMPTY, timeoutTicks = 200)
    public static void leakIntoSharedStoreNeverDuplicates(GameTestHelper helper) {
        LeakyHandlers.SharedStore store = LeakyHandlers.sharedStore(helper.absolutePos(SOURCE), helper.absolutePos(BAD), 64);
        helper.setBlock(SOURCE, Blocks.COMMAND_BLOCK.defaultBlockState());
        helper.setBlock(NORMAL, Blocks.CHEST.defaultBlockState());
        line(helper, ModBlocks.ITEM_PIPE.get(), Blocks.TRIAL_SPAWNER);
        helper.onEachTick(() -> {
            assertNoOpenTransaction(helper);
            int total = store.left + count(helper, NORMAL);
            if (total != 64) {
                helper.fail("Cobblestone in the store and the chest: " + total + " (should be 64)");
            }
        });
        helper.succeedWhen(() -> {
            helper.assertTrue(store.bugs > 0, "The leaky face was never tried");
            helper.assertTrue(count(helper, NORMAL) == 64, "The normal chest has " + count(helper, NORMAL));
        });
    }

    /**
     * Step P57: the same store, but a hopper beside the first pipe (nearer) takes 3 of the 8 first (step P58: was 8,
     * which never left a remainder), so the leaky face is tried in a move nested in the batch. The store, the hopper and the chest always hold 64 between them.
     */
    @GameTest(template = EMPTY, timeoutTicks = 200)
    public static void nestedLeakIntoSharedStoreNeverDuplicates(GameTestHelper helper) {
        int nestedBefore = NetworkTestAccess.nestedDestinationLeaks();
        LeakyHandlers.SharedStore store = LeakyHandlers.sharedStore(helper.absolutePos(SOURCE), helper.absolutePos(BAD), 64);
        BlockPos hopper = new BlockPos(2, 1, 3);
        helper.setBlock(SOURCE, Blocks.COMMAND_BLOCK.defaultBlockState());
        helper.setBlock(hopper, Blocks.HOPPER.defaultBlockState());
        if (helper.getLevel().getBlockEntity(helper.absolutePos(hopper)) instanceof Container box) {
            for (int i = 0; i < 4; i++) {
                box.setItem(i, new ItemStack(Items.STONE, 64));
            }
            box.setItem(4, new ItemStack(Items.COBBLESTONE, 61)); // room for 3 of the 8 a transfer offers
        }
        helper.setBlock(NORMAL, Blocks.CHEST.defaultBlockState());
        line(helper, ModBlocks.ITEM_PIPE.get(), Blocks.TRIAL_SPAWNER);
        helper.onEachTick(() -> {
            assertNoOpenTransaction(helper);
            int total = store.left + cobble(helper, hopper) - 61 + cobble(helper, NORMAL);
            if (total != 64) {
                helper.fail("Cobblestone in the store, the hopper and the chest: " + total + " (should be 64)");
            }
        });
        helper.succeedWhen(() -> {
            helper.assertTrue(store.bugs > 0, "The leaky face was never tried");
            helper.assertTrue(NetworkTestAccess.nestedDestinationLeaks() > nestedBefore,
                    "The leaky face was never tried in a move nested in the batch");
            helper.assertTrue(cobble(helper, hopper) == 64, "The hopper has " + cobble(helper, hopper) + " cobblestone");
            helper.assertTrue(cobble(helper, NORMAL) == 61, "The normal chest has " + cobble(helper, NORMAL));
        });
    }

    /**
     * Step P57: an energy destination (ender chest, past a nearer lectern) whose amount getter leaks a transaction; a
     * Fill limit makes the pipe read it between moves. Inside a batch that sits on top of the batch (which is then rolled back whole, counted as
     * nothing moved); between moves (move by move, once armed) it is a root the next move finds open. Energy is never
     * made or lost, nothing is left for the tick's backstop, and the lectern is fed.
     */
    @GameTest(template = EMPTY, timeoutTicks = 200)
    public static void getterLeakBetweenMovesNeverJams(GameTestHelper helper) {
        long stock = 10_000_000L;
        LeakyHandlers.EnergySource source = LeakyHandlers.energySource(helper.absolutePos(SOURCE), stock, false);
        LeakyHandlers.GetterLeaker leaker = LeakyHandlers.getterLeaker(helper.absolutePos(NORMAL));
        int beforeMoveBefore = NetworkTestAccess.closedBeforeMove();
        helper.setBlock(SOURCE, Blocks.CALIBRATED_SCULK_SENSOR.defaultBlockState());
        helper.setBlock(NORMAL, Blocks.ENDER_CHEST.defaultBlockState()); // farther: read after the lectern's move
        line(helper, ModBlocks.energyPipes()[0], Blocks.LECTERN);
        if (!(helper.getLevel().getBlockEntity(helper.absolutePos(new BlockPos(2, 1, 2))) instanceof PipeDataBlockEntity data)) {
            throw new IllegalStateException("Setup: no pipe data at the first pipe");
        }
        data.applySetting(Direction.WEST, PipeDataBlockEntity.SETTING_FILL, 1_000_000, PipeKind.ENERGY_RES);
        long[] fedBefore = {-1};
        helper.runAfterDelay(1, () -> {
            leaker.armed = true;
            fedBefore[0] = StressTestEnergy.received(helper.getLevel().getBlockEntity(helper.absolutePos(BAD)));
        });
        helper.onEachTick(() -> {
            assertNoOpenTransaction(helper);
            long fed = StressTestEnergy.received(helper.getLevel().getBlockEntity(helper.absolutePos(BAD)));
            long total = source.left + fed + leaker.held;
            if (total != stock) {
                helper.fail("FE in the source, the lectern and the chest: " + total + " (should be " + stock + ")");
            }
        });
        helper.succeedWhen(() -> {
            helper.assertTrue(leaker.bugs > 0, "The leaky getter was never read");
            helper.assertTrue(NetworkTestAccess.undoneBatches(NetworkManager.get(helper.getLevel()),
                    helper.absolutePos(new BlockPos(2, 1, 2))) > 0,
                    "This pipe's batch was never rolled back whole");
            helper.assertTrue(NetworkTestAccess.closedBeforeMove() > beforeMoveBefore,
                    "No leaked root was found and closed before a move");
            helper.assertTrue(fedBefore[0] >= 0 && StressTestEnergy.received(helper.getLevel().getBlockEntity(
                    helper.absolutePos(BAD))) > fedBefore[0], "The lectern got nothing");
            leaker.armed = false;
        });
    }

    /**
     * Step P58: the same getter, reporting full, past a nearer bell that one move fills: the getter is the last thing the
     * transfer reads, so the leak sits on the batch when it is committed. The batch is rolled back whole (nothing moved,
     * counted as nothing), and FE is never made or lost.
     */
    @GameTest(template = EMPTY, timeoutTicks = 200)
    public static void getterLeakAfterLastMoveUndoesTheBatch(GameTestHelper helper) {
        long stock = 10_000_000L;
        LeakyHandlers.EnergySource source = LeakyHandlers.energySource(helper.absolutePos(SOURCE), stock, false);
        LeakyHandlers.GetterLeaker leaker = LeakyHandlers.getterLeaker(helper.absolutePos(NORMAL));
        leaker.full = true;
        helper.setBlock(SOURCE, Blocks.CALIBRATED_SCULK_SENSOR.defaultBlockState());
        helper.setBlock(NORMAL, Blocks.ENDER_CHEST.defaultBlockState());
        line(helper, ModBlocks.energyPipes()[0], Blocks.BELL);
        if (!(helper.getLevel().getBlockEntity(helper.absolutePos(new BlockPos(2, 1, 2))) instanceof PipeDataBlockEntity data)) {
            throw new IllegalStateException("Setup: no pipe data at the first pipe");
        }
        data.applySetting(Direction.WEST, PipeDataBlockEntity.SETTING_FILL, DrainingSink.CAPACITY, PipeKind.ENERGY_RES);
        helper.onEachTick(() -> {
            assertNoOpenTransaction(helper);
            long fed = DrainingSink.of(helper.getLevel().getBlockEntity(helper.absolutePos(BAD))).received;
            if (source.left + fed + leaker.held != stock) {
                helper.fail("FE in the source, the bell and the chest: " + (source.left + fed + leaker.held)
                        + " (should be " + stock + ")");
            }
        });
        long[] fedAt = {-1};
        helper.runAfterDelay(60, () -> fedAt[0] = DrainingSink.of(helper.getLevel().getBlockEntity(helper.absolutePos(BAD))).received);
        helper.succeedWhen(() -> {
            helper.assertTrue(leaker.bugs > 0, "The leaky getter was never read inside a batch");
            helper.assertTrue(NetworkTestAccess.undoneBatches(NetworkManager.get(helper.getLevel()),
                    helper.absolutePos(new BlockPos(2, 1, 2))) > 0,
                    "This pipe's batch was never rolled back whole");
            long fed = DrainingSink.of(helper.getLevel().getBlockEntity(helper.absolutePos(BAD))).received;
            helper.assertTrue(fedAt[0] >= 0 && fed > fedAt[0], "The bell stopped getting FE");
        });
    }

    /**
     * Step P56: a destination (vault) that opens a root transaction after each commit it is part of and never closes
     * it. The items it takes are really moved; the leftover transaction must be closed by the transfer itself (not by
     * the tick's backstop), so pipes later in the same tick aren't jammed.
     */
    @GameTest(template = EMPTY, timeoutTicks = 200)
    public static void commitCallbackLeakNeverJams(GameTestHelper helper) {
        int bugsBefore = LeakyHandlers.COMMIT_LEAKER.bugs;
        int heldBefore = LeakyHandlers.COMMIT_LEAKER.held;
        int closedBefore = NetworkTestAccess.closedAfterTransfer();
        chestWithCobble(helper, SOURCE);
        line(helper, ModBlocks.ITEM_PIPE.get(), Blocks.VAULT);
        helper.onEachTick(() -> {
            assertNoOpenTransaction(helper);
            int total = count(helper, SOURCE) + LeakyHandlers.COMMIT_LEAKER.held - heldBefore;
            if (total != 64) {
                helper.fail("Cobblestone in the chest and the vault: " + total + " (should be 64)");
            }
        });
        helper.succeedWhen(() -> {
            helper.assertTrue(LeakyHandlers.COMMIT_LEAKER.bugs > bugsBefore, "The vault's commit callback never ran");
            helper.assertTrue(NetworkTestAccess.closedAfterTransfer() > closedBefore,
                    "No transfer closed what the vault left open");
            helper.assertTrue(count(helper, SOURCE) == 0, "The source still has " + count(helper, SOURCE));
            LeakyHandlers.off(helper.absolutePos(BAD));
        });
    }

    /** Step P56: the leaky destination for fluid (chiseled bookshelf): it keeps nothing, the normal cauldron fills. */
    @GameTest(template = EMPTY, timeoutTicks = 200)
    public static void leakyFluidDestinationNeverJams(GameTestHelper helper) {
        int bugsBefore = LeakyHandlers.LEAKY_FLUID.bugs;
        int heldBefore = LeakyHandlers.LEAKY_FLUID.held;
        helper.setBlock(SOURCE, Blocks.WATER_CAULDRON.defaultBlockState().setValue(LayeredCauldronBlock.LEVEL, 3));
        helper.setBlock(NORMAL, Blocks.CAULDRON.defaultBlockState());
        line(helper, ModBlocks.FLUID_PIPE.get(), Blocks.CHISELED_BOOKSHELF);
        helper.onEachTick(() -> assertNoOpenTransaction(helper));
        helper.succeedWhen(() -> {
            helper.assertTrue(LeakyHandlers.LEAKY_FLUID.bugs > bugsBefore, "The leaky destination was never tried");
            helper.assertTrue(LeakyHandlers.LEAKY_FLUID.held == heldBefore, "The bookshelf kept "
                    + (LeakyHandlers.LEAKY_FLUID.held - heldBefore) + " mB");
            helper.assertBlockPresent(Blocks.WATER_CAULDRON, NORMAL);
            LeakyHandlers.off(helper.absolutePos(BAD));
        });
    }

    /**
     * An item destination that says it took 10 more than it was offered. A handler that breaks the contract like that
     * gets nothing (the move is rolled back) and is left alone; the normal chest gets the stack.
     */
    @GameTest(template = EMPTY, timeoutTicks = 200)
    public static void overReportingItemDestinationGetsNothing(GameTestHelper helper) {
        int reportsBefore = LeakyHandlers.OVER_ITEMS.bugs;
        int heldBefore = LeakyHandlers.overItemsHeld();
        chestWithCobble(helper, SOURCE);
        helper.setBlock(NORMAL, Blocks.CHEST.defaultBlockState());
        line(helper, ModBlocks.ITEM_PIPE.get(), Blocks.SCULK_SENSOR);
        helper.succeedWhen(() -> {
            helper.assertTrue(LeakyHandlers.OVER_ITEMS.bugs > reportsBefore, "The bad destination was never tried");
            helper.assertTrue(LeakyHandlers.overItemsHeld() == heldBefore, "The sensor kept "
                    + (LeakyHandlers.overItemsHeld() - heldBefore) + " items after saying it took more");
            helper.assertTrue(count(helper, NORMAL) == 64, "The normal chest has " + count(helper, NORMAL));
            LeakyHandlers.off(helper.absolutePos(BAD));
        });
    }

    /** The same for energy: the decorated pot gets nothing, the lectern is fed. */
    @GameTest(template = EMPTY, timeoutTicks = 200)
    public static void overReportingEnergyDestinationGetsNothing(GameTestHelper helper) {
        int reportsBefore = LeakyHandlers.OVER_ENERGY.bugs;
        long heldBefore = LeakyHandlers.overEnergyHeld();
        helper.setBlock(SOURCE, Blocks.DAYLIGHT_DETECTOR.defaultBlockState()); // endless dev source
        helper.setBlock(NORMAL, Blocks.LECTERN.defaultBlockState()); // counting dev sink
        line(helper, ModBlocks.energyPipes()[0], Blocks.DECORATED_POT);
        helper.succeedWhen(() -> {
            helper.assertTrue(LeakyHandlers.OVER_ENERGY.bugs > reportsBefore, "The bad destination was never tried");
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
        int reportsBefore = LeakyHandlers.OVER_FLUID.bugs;
        int heldBefore = LeakyHandlers.overFluidHeld();
        helper.setBlock(SOURCE, Blocks.WATER_CAULDRON.defaultBlockState().setValue(LayeredCauldronBlock.LEVEL, 3));
        helper.setBlock(NORMAL, Blocks.CAULDRON.defaultBlockState());
        line(helper, ModBlocks.FLUID_PIPE.get(), Blocks.SCULK_CATALYST);
        helper.succeedWhen(() -> {
            helper.assertTrue(LeakyHandlers.OVER_FLUID.bugs > reportsBefore, "The bad destination was never tried");
            helper.assertTrue(LeakyHandlers.overFluidHeld() == heldBefore, "The catalyst kept "
                    + (LeakyHandlers.overFluidHeld() - heldBefore) + " mB after saying it took more");
            helper.assertBlockPresent(Blocks.WATER_CAULDRON, NORMAL);
            LeakyHandlers.off(helper.absolutePos(BAD));
        });
    }
}
