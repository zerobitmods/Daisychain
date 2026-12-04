package com.daisychain.gametest;

import com.daisychain.Daisychain;
import com.daisychain.block.EnergyPipeBlock;
import com.daisychain.block.BasePipeBlock;
import com.daisychain.block.PipeDataBlockEntity;
import com.daisychain.block.PipeKind;
import com.daisychain.block.RedstoneMode;
import com.daisychain.block.SideState;
import com.daisychain.network.NetworkManager;
import com.daisychain.network.SideStatus;
import com.daisychain.registry.ModBlocks;
import net.minecraft.core.BlockPos;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LayeredCauldronBlock;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.transfer.ResourceHandler;
import net.neoforged.neoforge.transfer.item.ItemResource;

/**
 * Step 97 (zerobit): automatic tests. Each one builds its own setup in an empty 9x4x5 space (structure
 * daisychain:empty), does something, and checks the result. They run with ./gradlew runGameTestServer (no game window;
 * the exit code is the number of failed tests) and on every GitHub build. Only loaded when game tests are enabled, never
 * in a normal game. Positions are relative to the test space; y 1 is the floor row.
 * <p>
 * They check rules and counts (nothing lost or doubled, settings kept); looks are checked by hand with
 * /daisychain testbench.
 */
public final class DaisychainGameTests {
    private static final String EMPTY = "empty";
    private static final BlockPos A = new BlockPos(1, 1, 2);
    private static final BlockPos B = new BlockPos(5, 1, 2);
    private static final int TOTAL = 192;

    private DaisychainGameTests() {
    }

    // ---------------------------------------------------------------- items

    /** Chest -> 3 pipes -> chest: everything arrives, and there is never more than there was. */
    @GameTest(template = EMPTY, timeoutTicks = 200)
    public static void itemsMoveWithoutLoss(GameTestHelper helper) {
        itemLine(helper, 3);
        helper.onEachTick(() -> {
            int total = count(helper, A) + count(helper, B);
            if (total > TOTAL) {
                helper.fail("Items doubled: " + total + " (should be " + TOTAL + ")");
            }
        });
        helper.succeedWhen(() -> {
            helper.assertTrue(count(helper, A) == 0, "Source still has " + count(helper, A));
            helper.assertTrue(count(helper, B) == TOTAL, "Destination has " + count(helper, B));
        });
    }

    /** The destination is full: nothing leaves the source, and nothing is lost. */
    @GameTest(template = EMPTY, timeoutTicks = 100)
    public static void fullDestinationKeepsItems(GameTestHelper helper) {
        chest(helper, A, new ItemStack(Items.DIRT, 64));
        ItemStack[] stone = new ItemStack[27];
        for (int i = 0; i < stone.length; i++) {
            stone[i] = new ItemStack(Items.STONE, 64);
        }
        chest(helper, B, stone);
        line(helper, A.east(), 3, ModBlocks.ITEM_PIPE.get());
        pull(helper, A.east(), Direction.WEST, 3);
        helper.runAfterDelay(60, () -> {
            helper.assertTrue(count(helper, A) == 64, "Source has " + count(helper, A) + " dirt (should be 64)");
            helper.assertTrue(count(helper, B) == 27 * 64, "Destination changed: " + count(helper, B));
            helper.succeed();
        });
    }

    /** A pipe in the middle is broken while items move: the two chests still hold every item. */
    @GameTest(template = EMPTY, timeoutTicks = 200)
    public static void breakPipeMidTransferLosesNothing(GameTestHelper helper) {
        itemLine(helper, 1); // Iron: 16 items every 10 ticks, so the break lands mid-way
        helper.runAfterDelay(25, () -> helper.destroyBlock(A.east(2)));
        helper.runAfterDelay(80, () -> {
            int total = count(helper, A) + count(helper, B);
            helper.assertTrue(total == TOTAL, "Chests hold " + total + " items (should be " + TOTAL + ")");
            helper.assertTrue(count(helper, B) > 0, "Nothing moved before the break");
            helper.assertTrue(count(helper, A) > 0, "Everything moved before the break; the test proved nothing");
            helper.succeed();
        });
    }

    // ---------------------------------------------------------------- fluids

    /** A full water cauldron empties into the empty one through fluid pipes (whole buckets, Iron upgrade). */
    @GameTest(template = EMPTY, timeoutTicks = 200)
    public static void waterMovesBetweenCauldrons(GameTestHelper helper) {
        helper.setBlock(A, Blocks.WATER_CAULDRON.defaultBlockState().setValue(LayeredCauldronBlock.LEVEL, 3));
        helper.setBlock(B, Blocks.CAULDRON.defaultBlockState());
        line(helper, A.east(), 3, ModBlocks.FLUID_PIPE.get());
        pull(helper, A.east(), Direction.WEST, 1);
        helper.succeedWhen(() -> {
            helper.assertBlockPresent(Blocks.CAULDRON, A);
            helper.assertBlockPresent(Blocks.WATER_CAULDRON, B);
        });
    }

    // ---------------------------------------------------------------- energy tier swap (step 93)

    /** Swapping a basic energy pipe to Gold keeps its arms, settings and old upgrade; one pipe out, the old one back. */
    @GameTest(template = EMPTY)
    public static void tierSwapKeepsSettings(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        BlockPos pipe = A.east();
        line(helper, pipe, 2, ModBlocks.energyPipes()[0]);
        pull(helper, pipe, Direction.WEST, 0);
        PipeDataBlockEntity data = data(helper, pipe);
        data.applySetting(Direction.WEST, PipeDataBlockEntity.SETTING_BATCH, 1234, PipeKind.ENERGY_RES);
        data.setUpgradeLevel(Direction.WEST, 2);

        Player player = helper.makeMockPlayer(GameType.SURVIVAL);
        ItemStack gold = new ItemStack(ModBlocks.energyPipes()[2], 2);
        player.setItemInHand(InteractionHand.MAIN_HAND, gold);
        BlockPos at = helper.absolutePos(pipe);
        EnergyPipeBlock.swapInPlace(level, at, level.getBlockState(at), player, gold);

        BlockState after = level.getBlockState(at);
        helper.assertTrue(after.getBlock() == ModBlocks.energyPipes()[2], "Pipe is " + after.getBlock() + ", not Gold");
        helper.assertTrue(after.getValue(BasePipeBlock.propertyFor(Direction.WEST)) == SideState.EXTRACT,
                "The pull side was lost");
        helper.assertTrue(after.getValue(BasePipeBlock.propertyFor(Direction.EAST)) != SideState.NONE,
                "The link to the next pipe was lost");
        PipeDataBlockEntity moved = data(helper, pipe);
        helper.assertTrue(moved.batch(Direction.WEST, PipeKind.ENERGY_RES) == 1234,
                "Batch is " + moved.batch(Direction.WEST, PipeKind.ENERGY_RES) + " (should be 1234)");
        helper.assertTrue(moved.upgradeLevel(Direction.WEST) == 2, "The old upgrade was not kept");
        helper.assertTrue(gold.getCount() == 1, "Gold pipes left: " + gold.getCount() + " (should be 1)");
        helper.assertTrue(player.getInventory().countItem(ModBlocks.energyPipes()[0].asItem()) == 1,
                "The old pipe was not given back");
        helper.assertTrue(itemsOnGround(helper) == 0, "Something was dropped on the ground");
        helper.succeed();
    }

    /**
     * Step 98 (Ultimine's swap of a whole selection): three basic pipes, two Gold in hand: two swap, the third stays basic,
     * the hand is empty, two basic pipes come back. A non-pipe block in the list is skipped.
     */
    @GameTest(template = EMPTY)
    public static void swapManyStopsWhenOut(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        BlockPos first = A.east();
        line(helper, first, 3, ModBlocks.energyPipes()[0]);
        helper.setBlock(A, Blocks.STONE.defaultBlockState());
        Player player = helper.makeMockPlayer(GameType.SURVIVAL);
        ItemStack gold = new ItemStack(ModBlocks.energyPipes()[2], 2);
        player.setItemInHand(InteractionHand.MAIN_HAND, gold);
        java.util.List<BlockPos> positions = java.util.List.of(helper.absolutePos(A), helper.absolutePos(first),
                helper.absolutePos(first.east()), helper.absolutePos(first.east(2)));
        int swapped = EnergyPipeBlock.swapMany(level, player, gold, positions);
        helper.assertTrue(swapped == 2, "Swapped " + swapped + " (should be 2)");
        helper.assertBlockPresent(ModBlocks.energyPipes()[2], first);
        helper.assertBlockPresent(ModBlocks.energyPipes()[2], first.east());
        helper.assertBlockPresent(ModBlocks.energyPipes()[0], first.east(2));
        helper.assertBlockPresent(Blocks.STONE, A);
        helper.assertTrue(gold.isEmpty(), "Gold pipes left: " + gold.getCount());
        helper.assertTrue(player.getInventory().countItem(ModBlocks.energyPipes()[0].asItem()) == 2,
                "Old pipes given back: " + player.getInventory().countItem(ModBlocks.energyPipes()[0].asItem()));
        helper.succeed();
    }

    /** Only a higher tier swaps. */
    @GameTest(template = EMPTY)
    public static void tierSwapOnlyGoesUp(GameTestHelper helper) {
        Block[] tiers = ModBlocks.energyPipes();
        BlockState gold = tiers[2].defaultBlockState();
        helper.assertTrue(EnergyPipeBlock.canSwap(tiers[0].defaultBlockState(), new ItemStack(tiers[2])), "Up refused");
        helper.assertTrue(!EnergyPipeBlock.canSwap(gold, new ItemStack(tiers[2])), "Same tier swapped");
        helper.assertTrue(!EnergyPipeBlock.canSwap(gold, new ItemStack(tiers[0])), "Down swapped");
        helper.assertTrue(!EnergyPipeBlock.canSwap(ModBlocks.ITEM_PIPE.get().defaultBlockState(), new ItemStack(tiers[2])),
                "An item pipe swapped");
        helper.succeed();
    }

    // ---------------------------------------------------------------- pull caps (step 95)

    /** A plain click on a pull cap with a pipe opens the settings (no placing); a sneak-click lets vanilla place. */
    @GameTest(template = EMPTY)
    public static void pullCapClick(GameTestHelper helper) {
        BlockPos pipe = new BlockPos(4, 1, 2);
        line(helper, pipe, 1, ModBlocks.ITEM_PIPE.get());
        pull(helper, pipe, Direction.SOUTH, 0);
        Player player = helper.makeMockPlayer(GameType.SURVIVAL);
        ItemStack pipes = new ItemStack(ModBlocks.ITEM_PIPE.get(), 8);
        player.setItemInHand(InteractionHand.MAIN_HAND, pipes);

        helper.assertTrue(click(helper, pipe, capHit(helper, pipe, Direction.SOUTH), player, pipes)
                == InteractionResult.SUCCESS, "Plain click on the pull cap didn't open the settings");
        player.setShiftKeyDown(true);
        helper.assertTrue(click(helper, pipe, capHit(helper, pipe, Direction.SOUTH), player, pipes)
                == InteractionResult.TRY_WITH_EMPTY_HAND, "Sneak click on the pull cap didn't place");
        helper.assertTrue(pipes.getCount() == 8, "The pipe click used up items");
        helper.succeed();
    }

    /** Sneak-clicking a pull cap with a higher tier places (no swap); sneak-clicking the middle swaps. */
    @GameTest(template = EMPTY)
    public static void swapNotOnPullCap(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        BlockPos pipe = new BlockPos(4, 1, 2);
        line(helper, pipe, 1, ModBlocks.energyPipes()[0]);
        pull(helper, pipe, Direction.SOUTH, 0);
        Player player = helper.makeMockPlayer(GameType.SURVIVAL);
        ItemStack gold = new ItemStack(ModBlocks.energyPipes()[2], 4);
        player.setItemInHand(InteractionHand.MAIN_HAND, gold);
        player.setShiftKeyDown(true);
        BlockPos at = helper.absolutePos(pipe);

        click(helper, pipe, capHit(helper, pipe, Direction.SOUTH), player, gold);
        helper.assertTrue(level.getBlockState(at).getBlock() == ModBlocks.energyPipes()[0], "Swapped on the pull cap");
        BlockHitResult middle = new BlockHitResult(Vec3.atCenterOf(at).add(0, 0.18, 0), Direction.UP, at, false);
        click(helper, pipe, middle, player, gold);
        helper.assertTrue(level.getBlockState(at).getBlock() == ModBlocks.energyPipes()[2], "Middle didn't swap");
        helper.succeed();
    }

    // ---------------------------------------------------------------- energy speed (step 100)

    /** A basic energy line delivers the basic speed per tick (default 20,000 FE/t), no more and no less. */
    @GameTest(template = EMPTY, timeoutTicks = 120)
    public static void energyBasicSpeed(GameTestHelper helper) {
        energySpeed(helper, new int[]{0, 0, 0}, 0);
    }

    /** A Gold energy line delivers the Gold speed. */
    @GameTest(template = EMPTY, timeoutTicks = 120)
    public static void energyGoldSpeed(GameTestHelper helper) {
        energySpeed(helper, new int[]{2, 2, 2}, 2);
    }

    /** Route speed: one basic pipe in the middle of a Gold line limits the machine past it to the basic speed. */
    @GameTest(template = EMPTY, timeoutTicks = 120)
    public static void energySlowPipeLimitsRoute(GameTestHelper helper) {
        energySpeed(helper, new int[]{2, 0, 2}, 0);
    }

    /**
     * Daylight detector (endless source) -> energy pipes of these tiers -> lectern (counting sink, step 100). After a
     * warm-up, the FE arriving over 40 ticks must match the expected tier's speed (within one transfer).
     */
    private static void energySpeed(GameTestHelper helper, int[] tiers, int expectedTier) {
        helper.setBlock(A, Blocks.DAYLIGHT_DETECTOR.defaultBlockState());
        BlockPos sink = A.east(tiers.length + 1);
        helper.setBlock(sink, Blocks.LECTERN.defaultBlockState());
        for (int i = 0; i < tiers.length; i++) {
            helper.setBlock(A.east(i + 1), ModBlocks.energyPipes()[tiers[i]].defaultBlockState());
        }
        for (int i = 0; i < tiers.length; i++) {
            BasePipeBlock.refreshArms(helper.getLevel(), helper.absolutePos(A.east(i + 1)));
        }
        pull(helper, A.east(), Direction.WEST, 0);
        long[] start = new long[1];
        helper.runAfterDelay(20, () -> start[0] = received(helper, sink));
        helper.runAfterDelay(60, () -> {
            long got = received(helper, sink) - start[0];
            long perTransfer = com.daisychain.config.UpgradeSpeeds.energyFe(expectedTier);
            long transfers = 40 / Math.max(1, com.daisychain.config.UpgradeSpeeds.energyInterval(expectedTier));
            helper.assertTrue(got >= (transfers - 1) * perTransfer && got <= (transfers + 1) * perTransfer,
                    "Got " + got + " FE in 40 ticks, expected about " + transfers * perTransfer);
            helper.succeed();
        });
    }

    private static long received(GameTestHelper helper, BlockPos lectern) {
        return com.daisychain.command.StressTestEnergy.received(
                helper.getLevel().getBlockEntity(helper.absolutePos(lectern)));
    }

    // ---------------------------------------------------------------- pushed energy (step 109)

    /** A block that only pushes energy (like a Flux Point) feeds an energy pipe through its pull side. */
    @GameTest(template = EMPTY, timeoutTicks = 120)
    public static void pushedEnergyEnergyPipe(GameTestHelper helper) {
        pushedEnergy(helper, ModBlocks.energyPipes()[0]);
    }

    /** The same through a universal pipe. */
    @GameTest(template = EMPTY, timeoutTicks = 120)
    public static void pushedEnergyUniversalPipe(GameTestHelper helper) {
        pushedEnergy(helper, ModBlocks.UNIVERSAL_PIPE.get());
    }

    /**
     * Stone (stands in for the pushing block) | pipe with a pull side facing it | pipe | lectern (counting sink).
     * The pull side offers an energy input and the linked side takes nothing; a simulated push moves nothing; real pushes
     * (two per tick, as much as possible) arrive at the lectern exactly, at no more than the side's speed.
     */
    private static void pushedEnergy(GameTestHelper helper, Block pipe) {
        helper.setBlock(A, Blocks.STONE.defaultBlockState());
        BlockPos sink = A.east(3);
        helper.setBlock(sink, Blocks.LECTERN.defaultBlockState());
        helper.setBlock(A.east(1), pipe.defaultBlockState());
        helper.setBlock(A.east(2), pipe.defaultBlockState());
        BasePipeBlock.refreshArms(helper.getLevel(), helper.absolutePos(A.east(1)));
        BasePipeBlock.refreshArms(helper.getLevel(), helper.absolutePos(A.east(2)));
        pull(helper, A.east(), Direction.WEST, 0);
        BlockPos pipePos = helper.absolutePos(A.east());
        long[] pushed = new long[1];
        long[] start = new long[1];
        helper.runAfterDelay(10, () -> {
            var input = helper.getLevel().getCapability(
                    net.neoforged.neoforge.capabilities.Capabilities.Energy.BLOCK, pipePos, Direction.WEST);
            helper.assertTrue(input != null && TestEnergy.insert(input, 1, true) == 1, "Pull side has no energy input");
            // Step 141: the linked side shows a storage too (NoEnergy, so blocks can sit on pipes), but takes nothing.
            var linked = helper.getLevel().getCapability(
                    net.neoforged.neoforge.capabilities.Capabilities.Energy.BLOCK, pipePos, Direction.EAST);
            helper.assertTrue(linked != null && TestEnergy.insert(linked, 1000, true) == 0,
                    "Linked side must not take energy");
            start[0] = received(helper, sink);
            int promised = TestEnergy.insert(input, 1000, true);
            helper.assertTrue(promised == 1000, "Simulated push took " + promised + ", expected 1000");
            helper.assertTrue(received(helper, sink) == start[0], "A simulated push moved energy");
        });
        int ticks = 40;
        for (int t = 0; t < ticks; t++) {
            helper.runAfterDelay(20 + t, () -> {
                var input = helper.getLevel().getCapability(
                        net.neoforged.neoforge.capabilities.Capabilities.Energy.BLOCK, pipePos, Direction.WEST);
                if (input != null) {
                    pushed[0] += TestEnergy.insert(input, Integer.MAX_VALUE, false);
                    pushed[0] += TestEnergy.insert(input, Integer.MAX_VALUE, false);
                }
            });
        }
        helper.runAfterDelay(20 + ticks + 1, () -> {
            long got = received(helper, sink) - start[0];
            helper.assertTrue(got == pushed[0], "Pipe took " + pushed[0] + " FE but the lectern got " + got);
            long perTransfer = com.daisychain.config.UpgradeSpeeds.energyFe(0);
            long windows = (ticks + com.daisychain.config.UpgradeSpeeds.energyInterval(0) - 1)
                    / Math.max(1, com.daisychain.config.UpgradeSpeeds.energyInterval(0));
            helper.assertTrue(got > 0 && got <= (windows + 1) * perTransfer,
                    "Got " + got + " FE in " + ticks + " ticks, at most " + (windows + 1) * perTransfer + " allowed");
            int status = NetworkManager.get(helper.getLevel()).sideStatus(pipePos, Direction.WEST, PipeKind.ENERGY_RES);
            helper.assertTrue(status == SideStatus.MOVING, "Status " + status + ", expected Moving");
            helper.succeed();
        });
    }

    /** A universal pipe's pull side takes pushed energy, but an energy pipe next to it still doesn't connect to it. */
    @GameTest(template = EMPTY, timeoutTicks = 60)
    public static void otherPipeTypesStayApart(GameTestHelper helper) {
        helper.setBlock(A, ModBlocks.UNIVERSAL_PIPE.get().defaultBlockState());
        pull(helper, A, Direction.EAST, 0);
        helper.setBlock(A.east(), ModBlocks.energyPipes()[0].defaultBlockState());
        BasePipeBlock.refreshArms(helper.getLevel(), helper.absolutePos(A.east()));
        helper.runAfterDelay(5, () -> {
            BlockState energy = helper.getBlockState(A.east());
            helper.assertTrue(energy.getValue(BasePipeBlock.propertyFor(Direction.WEST)) == SideState.NONE,
                    "Energy pipe connected to the universal pipe: " + energy);
            helper.succeed();
        });
    }

    // ---------------------------------------------------------------- blocks that change sides quietly (step 111)

    /**
     * A block switches its inventory off and on again with no block update, like a Mekanism Side Config change.
     * The insert arm follows each time (before step 111 it disconnected and never came back).
     */
    @GameTest(template = EMPTY, timeoutTicks = 60)
    public static void armFollowsQuietSideChanges(GameTestHelper helper) {
        BlockPos table = helper.absolutePos(A.east());
        SwitchableInventory.set(table, false);
        helper.setBlock(A, ModBlocks.ITEM_PIPE.get().defaultBlockState());
        helper.setBlock(A.east(), Blocks.ENCHANTING_TABLE.defaultBlockState());
        helper.runAfterDelay(5, () -> {
            assertEastSide(helper, SideState.NONE, "table closed at the start");
            switchTable(helper, table, true);
        });
        helper.runAfterDelay(10, () -> {
            assertEastSide(helper, SideState.CONNECTED, "table opened");
            switchTable(helper, table, false);
        });
        helper.runAfterDelay(15, () -> {
            assertEastSide(helper, SideState.NONE, "table closed");
            switchTable(helper, table, true);
        });
        helper.runAfterDelay(20, () -> {
            assertEastSide(helper, SideState.CONNECTED, "table opened again");
            SwitchableInventory.set(table, false);
            helper.succeed();
        });
    }

    /**
     * A block placed next to a pipe that only opens its sides right after it is placed (Mekanism on 1.21.1 applies a
     * machine's side config after the block is set). The pipe still connects.
     */
    @GameTest(template = EMPTY, timeoutTicks = 40)
    public static void armAfterLateSideConfig(GameTestHelper helper) {
        BlockPos table = helper.absolutePos(A.east());
        SwitchableInventory.set(table, false);
        helper.setBlock(A, ModBlocks.ITEM_PIPE.get().defaultBlockState());
        helper.setBlock(A.east(), Blocks.ENCHANTING_TABLE.defaultBlockState());
        switchTable(helper, table, true); // same tick, right after placing
        helper.runAfterDelay(5, () -> {
            assertEastSide(helper, SideState.CONNECTED, "side config arrived after placing");
            SwitchableInventory.set(table, false);
            helper.succeed();
        });
    }

    /**
     * Step P39: a pipe re-checks its arms after a neighbor update only when the block that sent it has a block entity
     * (as 1.21.1 checked the changed neighbor). Pipe beside a chest: an update from redstone dust schedules nothing, an
     * update from a chest schedules the re-check.
     */
    @GameTest(template = EMPTY, timeoutTicks = 20)
    public static void onlyBlockEntityUpdatesRecheckArms(GameTestHelper helper) {
        helper.setBlock(A, ModBlocks.ITEM_PIPE.get().defaultBlockState());
        helper.setBlock(A.east(), Blocks.CHEST.defaultBlockState());
        helper.runAfterDelay(5, () -> {
            ServerLevel level = helper.getLevel();
            BlockPos pipe = helper.absolutePos(A);
            Block pipeBlock = helper.getBlockState(A).getBlock();
            helper.assertTrue(!level.getBlockTicks().hasScheduledTick(pipe, pipeBlock), "Setup: a re-check is already due");
            level.neighborChanged(pipe, Blocks.REDSTONE_WIRE, null);
            helper.assertTrue(!level.getBlockTicks().hasScheduledTick(pipe, pipeBlock),
                    "An update from redstone dust scheduled an arm re-check (the chest beside the pipe didn't change)");
            level.neighborChanged(pipe, Blocks.CHEST, null);
            helper.assertTrue(level.getBlockTicks().hasScheduledTick(pipe, pipeBlock),
                    "An update from a chest didn't schedule an arm re-check");
            helper.succeed();
        });
    }

    private static void switchTable(GameTestHelper helper, BlockPos table, boolean open) {
        SwitchableInventory.set(table, open);
        helper.getLevel().invalidateCapabilities(table); // no block update, as Mekanism does
    }

    private static void assertEastSide(GameTestHelper helper, SideState expected, String when) {
        BlockState pipe = helper.getBlockState(A);
        helper.assertTrue(pipe.getValue(BasePipeBlock.propertyFor(Direction.EAST)) == expected,
                "Pipe side toward the table should be " + expected + " (" + when + "): " + pipe);
    }

    // ---------------------------------------------------------------- odd data (step 100)

    /**
     * Step 179: a pipe put down with its settings by /setblock (as schematic and building-tool pastes do) pulls at once.
     * Forge 1.20.1 needed a fix for this (F103); this checks NeoForge does it too. (No upgrade: 8 items per 20 ticks.)
     */
    @GameTest(template = EMPTY, timeoutTicks = 240)
    public static void pastedPipeWithSettingsPulls(GameTestHelper helper) {
        chest(helper, A, new ItemStack(Items.COBBLESTONE, 64));
        chest(helper, B);
        BlockPos at = helper.absolutePos(A.east());
        String command = "setblock " + at.getX() + " " + at.getY() + " " + at.getZ()
                + " daisychain:item_pipe[west=extract,east=connected,has_data=true]{Extract:16b}";
        var server = helper.getLevel().getServer();
        server.getCommands().performPrefixedCommand(server.createCommandSourceStack().withSuppressedOutput()
                .withPermission(net.minecraft.server.permissions.LevelBasedPermissionSet.OWNER), command);
        helper.assertTrue(helper.getLevel().getBlockState(at).is(ModBlocks.ITEM_PIPE.get()), "Setup: /setblock placed "
                + helper.getLevel().getBlockState(at));
        for (int i = 2; i <= 3; i++) {
            helper.setBlock(A.east(i), ModBlocks.ITEM_PIPE.get().defaultBlockState());
        }
        for (int i = 2; i <= 3; i++) {
            BasePipeBlock.refreshArms(helper.getLevel(), helper.absolutePos(A.east(i)));
        }
        helper.runAfterDelay(5, () -> helper.assertTrue(helper.getLevel().getBlockState(at)
                .getValue(BasePipeBlock.propertyFor(Direction.WEST)) == SideState.EXTRACT,
                "The pasted pull side isn't drawn as one: " + helper.getLevel().getBlockState(at)));
        helper.succeedWhen(() -> helper.assertTrue(count(helper, B) == 64,
                "The pasted pull side moved " + count(helper, B) + " of 64 items"));
    }

    /**
     * What a building tool's copy/paste can leave behind: pipes whose block state says "pull side" or "has settings"
     * with no settings stored. Nothing may crash, and no item may be lost or doubled.
     */
    @GameTest(template = EMPTY, timeoutTicks = 120)
    public static void pastedPipesWithoutSettings(GameTestHelper helper) {
        chest(helper, A, new ItemStack(Items.COBBLESTONE, 64), new ItemStack(Items.DIRT, 64),
                new ItemStack(Items.SAND, 64));
        chest(helper, B);
        Block pipe = ModBlocks.ITEM_PIPE.get();
        BlockState pull = pipe.defaultBlockState()
                .setValue(BasePipeBlock.propertyFor(Direction.WEST), SideState.EXTRACT)
                .setValue(BasePipeBlock.propertyFor(Direction.EAST), SideState.CONNECTED);
        BlockState middle = pipe.defaultBlockState()
                .setValue(BasePipeBlock.propertyFor(Direction.WEST), SideState.CONNECTED)
                .setValue(BasePipeBlock.propertyFor(Direction.EAST), SideState.CONNECTED)
                .setValue(BasePipeBlock.HAS_DATA, true);
        helper.setBlock(A.east(), pull);
        helper.setBlock(A.east(2), middle);
        helper.setBlock(A.east(3), pull.setValue(BasePipeBlock.HAS_DATA, true));
        helper.runAfterDelay(20, () -> helper.assertTrue(helper.getLevel().getBlockState(helper.absolutePos(A.east()))
                .getValue(BasePipeBlock.propertyFor(Direction.WEST)) != SideState.EXTRACT,
                "A pasted pull side with no settings was not cleaned up (step 101)"));
        helper.runAfterDelay(40, () -> {
            for (int i = 1; i <= 3; i++) {
                BasePipeBlock.refreshArms(helper.getLevel(), helper.absolutePos(A.east(i)));
            }
        });
        helper.runAfterDelay(100, () -> {
            int total = count(helper, A) + count(helper, B);
            helper.assertTrue(total == TOTAL, "Chests hold " + total + " items (should be " + TOTAL + ")");
            helper.succeed();
        });
    }

    /** Broken saved settings (out-of-range numbers, wrong array sizes, junk filters) load without crashing. */
    @GameTest(template = EMPTY)
    public static void brokenSettingsLoadSafely(GameTestHelper helper) {
        BlockPos pos = A.east();
        line(helper, pos, 1, ModBlocks.ITEM_PIPE.get());
        pull(helper, pos, Direction.WEST, 0);
        PipeDataBlockEntity data = data(helper, pos);
        net.minecraft.nbt.CompoundTag junk = new net.minecraft.nbt.CompoundTag();
        junk.putByte("Extract", (byte) 127);
        junk.putByte("Disconnect", (byte) -1);
        junk.putByteArray("Upgrades", new byte[]{99, -5, 7});
        junk.putByteArray("Redstone", new byte[]{120, 120, 120, 120, 120, 120, 120, 120, 120});
        junk.putByteArray("Distribution", new byte[]{-1});
        junk.putIntArray("Batch", new int[100]);
        junk.putIntArray("Priority", new int[]{Integer.MAX_VALUE, Integer.MIN_VALUE});
        junk.putIntArray("Keep", new int[]{-1, -1, -1});
        junk.putByte("View", (byte) 77);
        net.minecraft.nbt.ListTag filters = new net.minecraft.nbt.ListTag();
        net.minecraft.nbt.CompoundTag badFilter = new net.minecraft.nbt.CompoundTag();
        badFilter.putByte("Side", (byte) 42);
        badFilter.putByte("Resource", (byte) 9);
        badFilter.putString("Entries", "not a list");
        filters.add(badFilter);
        junk.put("Filters", filters);
        data.loadWithComponents(TagValueInput.create(ProblemReporter.DISCARDING, helper.getLevel().registryAccess(), junk));
        for (Direction side : Direction.values()) {
            int level = data.upgradeLevel(side);
            helper.assertTrue(level >= 0 && level <= 5, "Upgrade level " + level + " on " + side);
        }
        helper.succeed();
    }

    // ---------------------------------------------------------------- pull side status (step 108)

    /** Items leaving a full chest for an empty one: the pull side says Moving. */
    @GameTest(template = EMPTY, timeoutTicks = 100)
    public static void statusMoving(GameTestHelper helper) {
        itemLine(helper, 0);
        helper.succeedWhen(() -> assertStatus(helper, SideStatus.MOVING));
    }

    /** The only destination is full: Waiting, never Moving. */
    @GameTest(template = EMPTY, timeoutTicks = 100)
    public static void statusWaiting(GameTestHelper helper) {
        chest(helper, A, new ItemStack(Items.DIRT, 64));
        ItemStack[] stone = new ItemStack[27];
        for (int i = 0; i < stone.length; i++) {
            stone[i] = new ItemStack(Items.STONE, 64);
        }
        chest(helper, B, stone);
        line(helper, A.east(), 3, ModBlocks.ITEM_PIPE.get());
        pull(helper, A.east(), Direction.WEST, 0);
        helper.succeedWhen(() -> assertStatus(helper, SideStatus.WAITING));
    }

    /** An empty source: Nothing to pull. */
    @GameTest(template = EMPTY, timeoutTicks = 100)
    public static void statusNothingToPull(GameTestHelper helper) {
        chest(helper, A);
        chest(helper, B);
        line(helper, A.east(), 3, ModBlocks.ITEM_PIPE.get());
        pull(helper, A.east(), Direction.WEST, 0);
        helper.succeedWhen(() -> assertStatus(helper, SideStatus.NOTHING_TO_PULL));
    }

    /**
     * Step P10: a source whose only items are in a slot that never gives them, with room at the destination: Nothing to
     * pull (as on 1.21.1), not Waiting. The pipe no longer asks a slot whether it gives before moving, so it has to
     * find out once nothing moved.
     */
    @GameTest(template = EMPTY, timeoutTicks = 100)
    public static void statusNothingToPullFromLockedSlot(GameTestHelper helper) {
        TestInventories.Locked source = new TestInventories.Locked(1, new ItemStack(Items.STONE, 64));
        table(helper, A, source);
        chest(helper, B);
        line(helper, A.east(), 3, ModBlocks.ITEM_PIPE.get());
        pull(helper, A.east(), Direction.WEST, 0);
        helper.succeedWhen(() -> {
            assertStatus(helper, SideStatus.NOTHING_TO_PULL);
            SwitchableInventory.set(helper.absolutePos(A), false);
        });
    }

    /** Pipes that lead nowhere: Nowhere to send, and the items stay put. */
    @GameTest(template = EMPTY, timeoutTicks = 100)
    public static void statusNoDestination(GameTestHelper helper) {
        chest(helper, A, new ItemStack(Items.DIRT, 64));
        line(helper, A.east(), 3, ModBlocks.ITEM_PIPE.get());
        pull(helper, A.east(), Direction.WEST, 0);
        helper.succeedWhen(() -> {
            assertStatus(helper, SideStatus.NO_DESTINATION);
            helper.assertTrue(count(helper, A) == 64, "Source has " + count(helper, A) + " dirt (should be 64)");
        });
    }

    /** Redstone setting "on with signal" and no signal: Off by redstone, and nothing moves. */
    @GameTest(template = EMPTY, timeoutTicks = 100)
    public static void statusRedstoneOff(GameTestHelper helper) {
        itemLine(helper, 0);
        data(helper, A.east()).applySetting(Direction.WEST, PipeDataBlockEntity.SETTING_REDSTONE,
                RedstoneMode.ON_WITH_SIGNAL.ordinal(), PipeKind.ITEMS);
        helper.succeedWhen(() -> {
            assertStatus(helper, SideStatus.REDSTONE_OFF);
            helper.assertTrue(count(helper, B) == 0, "Destination got " + count(helper, B) + " items");
        });
    }

    /**
     * 2026-12-03: the stress test's tanks (StressTestTanks) really move water: a full test tank, three fluid pipes
     * pulling from it, an empty test tank. Guards the "tanks" / "mixedtanks" stress setups.
     */
    @GameTest(template = EMPTY, timeoutTicks = 200)
    public static void stressTanksMoveWater(GameTestHelper helper) {
        helper.setBlock(A, Blocks.JIGSAW.defaultBlockState());
        helper.setBlock(B, Blocks.JIGSAW.defaultBlockState());
        com.daisychain.command.StressTestTanks.make(helper.getLevel(), helper.absolutePos(A), true);
        com.daisychain.command.StressTestTanks.make(helper.getLevel(), helper.absolutePos(B), false);
        line(helper, A.east(), 3, ModBlocks.FLUID_PIPE.get());
        pull(helper, A.east(), Direction.WEST, 3);
        helper.succeedWhen(() -> {
            int a = com.daisychain.command.StressTestTanks.amount(helper.getLevel(), helper.absolutePos(A));
            int b = com.daisychain.command.StressTestTanks.amount(helper.getLevel(), helper.absolutePos(B));
            helper.assertTrue(a + b == 16_000, "Water in the tanks: " + (a + b) + " mB (should be 16000)");
            helper.assertTrue(b > 0, "Nothing arrived in the empty tank");
        });
    }

    /** The status of the pull side every status test uses: the pipe east of A, pulling from the west. */
    private static void assertStatus(GameTestHelper helper, int expected) {
        int status = NetworkManager.get(helper.getLevel())
                .sideStatus(helper.absolutePos(A.east()), Direction.WEST, -1);
        helper.assertTrue(status == expected, "Status is " + SideStatus.name(status) + ", not "
                + SideStatus.name(expected));
    }

    // ---------------------------------------------------------------- awkward inventories (review 2026-11-09)

    /**
     * Review R1: a drawer that offers its one space through two slots (Storage Drawers does this), fed from a machine
     * output that takes nothing back. Only what fits may leave the source, and nothing may land on the ground.
     */
    @GameTest(template = EMPTY, timeoutTicks = 100)
    public static void sharedSlotsNeverOverPromise(GameTestHelper helper) {
        TestInventories.OutputOnly source = new TestInventories.OutputOnly(new ItemStack(Items.COBBLESTONE, 64));
        TestInventories.DrawerLike drawer = new TestInventories.DrawerLike(64, new ItemStack(Items.COBBLESTONE, 54));
        table(helper, A, source);
        table(helper, B, drawer);
        line(helper, A.east(), 3, ModBlocks.ITEM_PIPE.get());
        pull(helper, A.east(), Direction.WEST, 3); // Diamond: 64 items per transfer, room for only 10
        helper.runAfterDelay(40, () -> {
            int ground = itemsOnGround(helper);
            SwitchableInventory.set(helper.absolutePos(A), false);
            SwitchableInventory.set(helper.absolutePos(B), false);
            helper.assertTrue(ground == 0, ground + " stack(s) of items were dropped at the pipe");
            helper.assertTrue(drawer.count() == 64, "Drawer holds " + drawer.count() + " (should be 64)");
            helper.assertTrue(source.count() == 54, "Source holds " + source.count() + " (should be 54)");
            helper.succeed();
        });
    }

    /**
     * Step P10: a source that shows 64 but gives at most 63 (it keeps one back). The pipe offers what the slot shows, so
     * the first try takes less than it put in and is rolled back; the move is tried again with what the source really
     * gives. 63 arrive, 1 stays, nothing is lost or made.
     */
    @GameTest(template = EMPTY, timeoutTicks = 100)
    public static void sourceGivingLessThanShownStillMoves(GameTestHelper helper) {
        TestInventories.HoldsBack source = new TestInventories.HoldsBack(new ItemStack(Items.COBBLESTONE, 64));
        table(helper, A, source);
        chest(helper, B);
        line(helper, A.east(), 3, ModBlocks.ITEM_PIPE.get());
        pull(helper, A.east(), Direction.WEST, 3); // Diamond: 64 items per transfer
        helper.runAfterDelay(40, () -> {
            SwitchableInventory.set(helper.absolutePos(A), false);
            helper.assertTrue(count(helper, B) == 63, "Destination got " + count(helper, B) + " (should be 63)");
            helper.assertTrue(source.count() == 1, "Source holds " + source.count() + " (should be 1)");
            helper.assertTrue(itemsOnGround(helper) == 0, "Items were dropped at the pipe");
            helper.succeed();
        });
    }

    /**
     * Step P10: slot 0 shows stone it never gives (a machine input), slot 1 holds dirt. The dirt moves, the stone stays.
     */
    @GameTest(template = EMPTY, timeoutTicks = 100)
    public static void lockedSlotIsSkipped(GameTestHelper helper) {
        TestInventories.Locked source = new TestInventories.Locked(1, new ItemStack(Items.STONE, 64),
                new ItemStack(Items.DIRT, 64));
        table(helper, A, source);
        chest(helper, B);
        line(helper, A.east(), 3, ModBlocks.ITEM_PIPE.get());
        pull(helper, A.east(), Direction.WEST, 3);
        helper.runAfterDelay(40, () -> {
            SwitchableInventory.set(helper.absolutePos(A), false);
            helper.assertTrue(source.count(Items.DIRT) == 0, "Source still has " + source.count(Items.DIRT) + " dirt");
            helper.assertTrue(source.count(Items.STONE) == 64, "Source has " + source.count(Items.STONE) + " stone");
            helper.assertTrue(count(helper, B) == 64, "Destination got " + count(helper, B) + " (should be 64 dirt)");
            helper.succeed();
        });
    }

    /**
     * Review R7: a source whose one slot shows the next stack once the first is gone (storage networks do this). The
     * pull filter allows only dirt: when the dirt runs out in the middle of a transfer, the stone that takes its place
     * in the slot must stay where it is.
     */
    @GameTest(template = EMPTY, timeoutTicks = 100)
    public static void filterHoldsWhenSlotShifts(GameTestHelper helper) {
        TestInventories.Shifting source = new TestInventories.Shifting(new ItemStack(Items.DIRT, 10),
                new ItemStack(Items.STONE, 64));
        BlockPos near = A.east(2).north();
        table(helper, A, source);
        chest(helper, near); // nearest destination: gets the dirt
        chest(helper, B);    // next destination: got the stone before the fix
        line(helper, A.east(), 3, ModBlocks.ITEM_PIPE.get());
        pull(helper, A.east(), Direction.WEST, 3); // Diamond: up to 64 per transfer, more than the 10 dirt
        data(helper, A.east()).setFilterEntry(Direction.WEST, 0, new ItemStack(Items.DIRT), false, PipeKind.ITEMS);
        helper.runAfterDelay(40, () -> {
            SwitchableInventory.set(helper.absolutePos(A), false);
            int arrived = count(helper, near) + count(helper, B);
            helper.assertTrue(source.count(Items.STONE) == 64,
                    "Stone got past the dirt-only filter: " + source.count(Items.STONE) + " of 64 left in the source");
            helper.assertTrue(arrived == 10, arrived + " items arrived (should be the 10 dirt)");
            helper.succeed();
        });
    }

    /**
     * Review R2: with the doTileDrops game rule off, a removed pipe still drops its upgrade, the way a chest still drops
     * its contents. Runs in its own batch because the game rule is for the whole world (26.1: the batch sets
     * block_drops to false, see DevGameTests).
     */
    @GameTest(template = EMPTY, batch = "noTileDrops", timeoutTicks = 40)
    public static void upgradeDropsWithoutTileDrops(GameTestHelper helper) {
        helper.assertFalse(helper.getLevel().getGameRules().get(net.minecraft.world.level.gamerules.GameRules.BLOCK_DROPS),
                "Setup: block drops are still on (the noTileDrops batch didn't set the game rule)");
        chest(helper, A);
        helper.setBlock(A.east(), ModBlocks.ITEM_PIPE.get().defaultBlockState());
        BasePipeBlock.refreshArms(helper.getLevel(), helper.absolutePos(A.east()));
        pull(helper, A.east(), Direction.WEST, 2);
        helper.runAfterDelay(2, () -> helper.setBlock(A.east(), Blocks.AIR.defaultBlockState()));
        helper.runAfterDelay(6, () -> {
            helper.assertTrue(itemsOnGround(helper) == 1, "The upgrade was deleted instead of dropped");
            helper.succeed();
        });
    }

    // ---------------------------------------------------------------- optional GuideME (decision 5, 2026-11-09)

    /**
     * GuideME is optional: the guide book recipe is there exactly when GuideME is installed. The tests normally run
     * with GuideME; ./gradlew runGameTestServer -Pwithout_guideme checks the other half.
     */
    @GameTest(template = EMPTY)
    public static void guideRecipeNeedsGuideMe(GameTestHelper helper) {
        boolean guideMe = net.neoforged.fml.ModList.get().isLoaded("guideme");
        boolean recipe = helper.getLevel().recipeAccess()
                .byKey(net.minecraft.resources.ResourceKey.create(net.minecraft.core.registries.Registries.RECIPE,
                        net.minecraft.resources.Identifier.fromNamespaceAndPath(Daisychain.MOD_ID, "guide"))).isPresent();
        helper.assertTrue(recipe == guideMe, guideMe ? "GuideME is installed but the guide book recipe is missing"
                : "The guide book recipe was loaded without GuideME");
        helper.succeed();
    }

    // ---------------------------------------------------------------- helpers

    /** An enchanting table at pos that offers this inventory (dev-only, see SwitchableInventory). */
    private static void table(GameTestHelper helper, BlockPos pos, ResourceHandler<ItemResource> inventory) {
        SwitchableInventory.setHandler(helper.absolutePos(pos), inventory);
        helper.setBlock(pos, Blocks.ENCHANTING_TABLE.defaultBlockState());
    }

    /** Chest A (64 cobble, dirt, sand) -> 3 item pipes pulling from A with this upgrade -> empty chest B. */
    private static void itemLine(GameTestHelper helper, int upgrade) {
        chest(helper, A, new ItemStack(Items.COBBLESTONE, 64), new ItemStack(Items.DIRT, 64),
                new ItemStack(Items.SAND, 64));
        chest(helper, B);
        line(helper, A.east(), 3, ModBlocks.ITEM_PIPE.get());
        pull(helper, A.east(), Direction.WEST, upgrade);
    }

    private static void line(GameTestHelper helper, BlockPos first, int length, Block pipe) {
        for (int i = 0; i < length; i++) {
            helper.setBlock(first.east(i), pipe.defaultBlockState());
        }
        for (int i = 0; i < length; i++) {
            BasePipeBlock.refreshArms(helper.getLevel(), helper.absolutePos(first.east(i)));
        }
    }

    private static void pull(GameTestHelper helper, BlockPos pipe, Direction side, int upgrade) {
        BasePipeBlock.setPullSidesForTest(helper.getLevel(), helper.absolutePos(pipe), 1 << side.get3DDataValue());
        if (upgrade > 0) {
            data(helper, pipe).setUpgradeLevel(side, upgrade);
        }
    }

    private static PipeDataBlockEntity data(GameTestHelper helper, BlockPos pipe) {
        if (helper.getLevel().getBlockEntity(helper.absolutePos(pipe)) instanceof PipeDataBlockEntity data) {
            return data;
        }
        throw new IllegalStateException("No pipe settings at " + pipe);
    }

    private static void chest(GameTestHelper helper, BlockPos pos, ItemStack... contents) {
        helper.setBlock(pos, Blocks.CHEST.defaultBlockState());
        if (helper.getLevel().getBlockEntity(helper.absolutePos(pos)) instanceof ChestBlockEntity chest) {
            for (int i = 0; i < contents.length; i++) {
                chest.setItem(i, contents[i]);
            }
        }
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

    private static int itemsOnGround(GameTestHelper helper) {
        // Only this test's own space: tests run side by side, and another test may drop something next door.
        AABB area = new AABB(Vec3.atLowerCornerOf(helper.absolutePos(BlockPos.ZERO)),
                Vec3.atLowerCornerOf(helper.absolutePos(new BlockPos(9, 4, 5))));
        return helper.getLevel().getEntitiesOfClass(ItemEntity.class, area).size();
    }

    /** A click on the far end of a side's arm (where a pull cap sits). */
    private static BlockHitResult capHit(GameTestHelper helper, BlockPos pipe, Direction side) {
        BlockPos at = helper.absolutePos(pipe);
        Vec3 location = Vec3.atCenterOf(at).add(side.getStepX() * 0.45, side.getStepY() * 0.45, side.getStepZ() * 0.45);
        return new BlockHitResult(location, side, at, false);
    }

    private static InteractionResult click(GameTestHelper helper, BlockPos pipe, BlockHitResult hit, Player player,
                                               ItemStack stack) {
        BlockPos at = helper.absolutePos(pipe);
        return helper.getLevel().getBlockState(at)
                .useItemOn(stack, helper.getLevel(), player, InteractionHand.MAIN_HAND, hit);
    }
}
