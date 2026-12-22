package com.daisychain.gametest;

import com.daisychain.Daisychain;
import com.daisychain.block.BasePipeBlock;
import com.daisychain.block.PipeDataBlockEntity;
import com.daisychain.block.PipeKind;
import com.daisychain.block.RedstoneMode;
import com.daisychain.command.StressTestEnergy;
import com.daisychain.config.UpgradeSpeeds;
import com.daisychain.network.NetworkManager;
import com.daisychain.network.NetworkTestAccess;
import com.daisychain.network.SideStatus;
import com.daisychain.registry.ModBlocks;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;
import net.minecraftforge.items.IItemHandler;
import net.minecraftforge.items.ItemStackHandler;

import java.util.Set;
import java.util.TreeSet;

/**
 * Numbered channels must work like ordinary sides: pushed energy, redstone changes, the screens' notices, sleeping next
 * to nothing, and when they run. Channel numbers here count from 0, so 1 is the screen's channel 2.
 * Layout: the source west of the pipe at (2,1,2), the destination east of it.
 */
@GameTestHolder(Daisychain.MOD_ID)
@PrefixGameTestTemplate(false)
public final class ChannelMoveTests {
    private static final String EMPTY = "empty";
    private static final Direction WEST = Direction.WEST;
    private static final Direction EAST = Direction.EAST;
    private static final BlockPos PIPE = new BlockPos(2, 1, 2);

    private ChannelMoveTests() {
    }

    /** One pipe pulling west. Place the blocks next to it first. */
    private static PipeDataBlockEntity pipe(GameTestHelper helper, Block block) {
        helper.setBlock(PIPE, block.defaultBlockState());
        BlockPos at = helper.absolutePos(PIPE);
        BasePipeBlock.refreshArms(helper.getLevel(), at);
        BasePipeBlock.setPullSidesForTest(helper.getLevel(), at, 1 << WEST.get3DDataValue());
        BasePipeBlock.ensureData(helper.getLevel(), at);
        return (PipeDataBlockEntity) helper.getLevel().getBlockEntity(at);
    }

    /** The west side pulls on channel 1 only, and the east side takes on it only. */
    private static void onlyChannelOne(PipeDataBlockEntity pipe) {
        pipe.configureChannel(WEST, 1, false, true, false);
        pipe.configureChannel(WEST, 0, false, false, false);
        pipe.configureChannel(EAST, 1, true, true, false);
        pipe.configureChannel(EAST, 0, true, false, false);
    }

    private static Container barrel(GameTestHelper helper, BlockPos pos) {
        helper.setBlock(pos, Blocks.BARREL.defaultBlockState());
        return (Container) helper.getLevel().getBlockEntity(helper.absolutePos(pos));
    }

    private static void fill(Container container) {
        for (int i = 0; i < container.getContainerSize(); i++) {
            container.setItem(i, new ItemStack(Items.COAL, 64));
        }
    }

    private static void table(GameTestHelper helper, BlockPos pos, IItemHandler handler) {
        SwitchableInventory.setHandler(helper.absolutePos(pos), handler);
        helper.setBlock(pos, Blocks.ENCHANTING_TABLE.defaultBlockState());
    }

    private static NetworkManager manager(GameTestHelper helper) {
        return NetworkManager.get(helper.getLevel());
    }

    private static boolean stuck(GameTestHelper helper, long minTicks) {
        BlockPos at = helper.absolutePos(PIPE);
        return manager(helper).stuckSides(minTicks).stream().anyMatch(s -> s.pos().equals(at) && s.side() == WEST);
    }

    // ---------------------------------------------------------------- energy pushed into a channel

    private static PipeDataBlockEntity energyChannel(GameTestHelper helper) {
        helper.setBlock(PIPE.west(), Blocks.STONE.defaultBlockState());
        helper.setBlock(PIPE.east(), Blocks.LECTERN.defaultBlockState()); // counting dev sink
        PipeDataBlockEntity pipe = pipe(helper, ModBlocks.energyPipes()[0]);
        onlyChannelOne(pipe);
        return pipe;
    }

    private static int push(GameTestHelper helper, int amount) {
        return manager(helper).receivePushedEnergy(helper.absolutePos(PIPE), WEST, amount, false);
    }

    private static long received(GameTestHelper helper) {
        return StressTestEnergy.received(helper.getLevel().getBlockEntity(helper.absolutePos(PIPE.east())));
    }

    /**
     * Several generators pushing through one cable push several times in one tick. A channel takes them all, up to the
     * side's speed. Before, only the first push of a tick went through.
     */
    @GameTest(template = EMPTY, timeoutTicks = 60)
    public static void channelTakesEveryPushOfATick(GameTestHelper helper) {
        energyChannel(helper);
        helper.runAfterDelay(10, () -> {
            int first = push(helper, 100);
            int second = push(helper, 100);
            helper.assertTrue(first == 100 && second == 100 && received(helper) == 200,
                    "Two pushes of 100 FE took " + first + " and " + second + ", the sink got " + received(helper));
            int speed = UpgradeSpeeds.energyFe(0);
            int rest = push(helper, speed);
            helper.assertTrue(rest == speed - 200 && push(helper, 100) == 0, "The side took " + (200 + rest)
                    + " FE in one tick (its speed is " + speed + ")");
            helper.succeed();
        });
    }

    /** With a slower Send every, or a Batch, a channel still sends once per interval. */
    @GameTest(template = EMPTY, timeoutTicks = 60)
    public static void channelPushesKeepSendEveryAndBatch(GameTestHelper helper) {
        PipeDataBlockEntity rule = energyChannel(helper).channels(WEST).rule(1);
        rule.applySetting(WEST, PipeDataBlockEntity.SETTING_INTERVAL, 40, PipeKind.ENERGY_RES);
        helper.runAfterDelay(10, () -> {
            helper.assertTrue(push(helper, 100) == 100 && push(helper, 100) == 0,
                    "Send every 40 let two pushes through");
            rule.applySetting(WEST, PipeDataBlockEntity.SETTING_INTERVAL, 0, PipeKind.ENERGY_RES);
            rule.applySetting(WEST, PipeDataBlockEntity.SETTING_BATCH, 50, PipeKind.ENERGY_RES);
        });
        helper.runAfterDelay(15, () -> {
            helper.assertTrue(push(helper, 100) == 50 && push(helper, 100) == 0,
                    "A Batch of 50 was passed in one tick");
            helper.succeed();
        });
    }

    /** With no battery next to it the face sleeps; its channel says "Moving" only while energy is pushed in. */
    @GameTest(template = EMPTY, timeoutTicks = 100)
    public static void sleepingEnergyChannelStopsSayingMoving(GameTestHelper helper) {
        energyChannel(helper);
        BlockPos at = helper.absolutePos(PIPE);
        helper.runAfterDelay(45, () -> {
            int taken = push(helper, 100);
            int status = manager(helper).sideStatus(at, WEST, PipeKind.ENERGY_RES, 1);
            helper.assertTrue(taken == 100 && status == SideStatus.MOVING, "Pushed " + taken + " FE, status " + status);
        });
        helper.runAfterDelay(75, () -> {
            int status = manager(helper).sideStatus(at, WEST, PipeKind.ENERGY_RES, 1);
            helper.assertTrue(status == SideStatus.NO_SOURCE, "Status 30 ticks after the last push: " + status);
            helper.succeed();
        });
    }

    // ---------------------------------------------------------------- redstone changes

    private static final BlockPos SIGNAL = new BlockPos(2, 2, 2);

    /** A channel "On with signal" (on now) with stone to send and a full barrel to send it to. */
    private static void blockedChannelWithSignal(GameTestHelper helper, int interval) {
        barrel(helper, PIPE.west()).setItem(0, new ItemStack(Items.STONE, 64));
        fill(barrel(helper, PIPE.east()));
        helper.setBlock(SIGNAL, Blocks.REDSTONE_BLOCK.defaultBlockState());
        PipeDataBlockEntity pipe = pipe(helper, ModBlocks.ITEM_PIPE.get());
        onlyChannelOne(pipe);
        PipeDataBlockEntity rule = pipe.channels(WEST).rule(1);
        rule.applySetting(WEST, PipeDataBlockEntity.SETTING_REDSTONE, RedstoneMode.ON_WITH_SIGNAL.ordinal(),
                PipeKind.ITEMS);
        rule.applySetting(WEST, PipeDataBlockEntity.SETTING_INTERVAL, interval, PipeKind.ITEMS);
    }

    /**
     * A blocked channel waits longer and longer between tries. When its signal goes off and on again it tries again one
     * interval after its last try, like an ordinary side. Before, it sat out the whole wait (four intervals here).
     */
    @GameTest(template = EMPTY, timeoutTicks = 200)
    public static void signalChangeEndsAChannelsLongWait(GameTestHelper helper) {
        blockedChannelWithSignal(helper, 40);
        Container far = (Container) helper.getLevel().getBlockEntity(helper.absolutePos(PIPE.east()));
        // Tries at about 1 and 81 (up to 20 later), then not before 241.
        helper.runAfterDelay(110, () -> {
            far.clearContent();
            helper.setBlock(SIGNAL, Blocks.AIR.defaultBlockState());
        });
        helper.runAfterDelay(114, () -> helper.setBlock(SIGNAL, Blocks.REDSTONE_BLOCK.defaultBlockState()));
        helper.runAfterDelay(150, () -> {
            helper.assertTrue(far.countItem(Items.STONE) > 0, "Still waiting 36 ticks after the signal came back");
            helper.succeed();
        });
    }

    /** A blocked channel that redstone switches off isn't trying to send, so it isn't stuck. */
    @GameTest(template = EMPTY, timeoutTicks = 100)
    public static void blockedChannelSwitchedOffIsNotStuck(GameTestHelper helper) {
        blockedChannelWithSignal(helper, 200);
        helper.runAfterDelay(20, () -> {
            helper.assertTrue(stuck(helper, 0), "Setup: the blocked channel isn't listed");
            helper.setBlock(SIGNAL, Blocks.AIR.defaultBlockState());
        });
        helper.runAfterDelay(26, () -> {
            helper.assertFalse(stuck(helper, 0), "Switched off by redstone, but still listed as stuck");
            helper.succeed();
        });
    }

    // ---------------------------------------------------------------- "can't count this" notices

    /**
     * Keep on one channel, Fill on the next, nothing on the third, with inventories too big to count on both sides:
     * each channel's screen shows its own notice. Before, all of them shared one, so whichever ran last decided.
     */
    @GameTest(template = EMPTY, timeoutTicks = 80)
    public static void keepAndFillNoticesBelongToTheirChannel(GameTestHelper helper) {
        ItemStackHandler big = new ItemStackHandler(600);
        big.setStackInSlot(0, new ItemStack(Items.STONE, 64));
        big.setStackInSlot(1, new ItemStack(Items.STONE, 64));
        table(helper, PIPE.west(), big);
        table(helper, PIPE.east(), new ItemStackHandler(600));
        PipeDataBlockEntity pipe = pipe(helper, ModBlocks.ITEM_PIPE.get());
        for (int i = 1; i < 3; i++) {
            pipe.configureChannel(WEST, i, false, true, false);
            pipe.configureChannel(EAST, i, true, true, false);
        }
        pipe.channels(WEST).rule(0).applySetting(WEST, PipeDataBlockEntity.SETTING_KEEP, 64, PipeKind.ITEMS);
        pipe.channels(WEST).rule(1).applySetting(WEST, PipeDataBlockEntity.SETTING_FILL, 64, PipeKind.ITEMS);
        BlockPos at = helper.absolutePos(PIPE);
        helper.runAfterDelay(40, () -> {
            StringBuilder shown = new StringBuilder();
            for (int i = 0; i < 3; i++) {
                shown.append(manager(helper).isKeepPaused(at, WEST, PipeKind.ITEMS, i) ? 'K' : '-')
                        .append(manager(helper).isFillPaused(at, WEST, PipeKind.ITEMS, i) ? 'F' : '-').append(' ');
            }
            SwitchableInventory.set(helper.absolutePos(PIPE.west()), false);
            SwitchableInventory.set(helper.absolutePos(PIPE.east()), false);
            helper.assertTrue(shown.toString().equals("K- -F -- "), "Keep / Fill notices per channel: " + shown);
            helper.succeed();
        });
    }

    /** Deleting a channel takes its notice along: the ordinary side that is left, with its own Fill, shows none. */
    @GameTest(template = EMPTY, timeoutTicks = 140)
    public static void deletedChannelTakesItsNoticeAlong(GameTestHelper helper) {
        Container source = barrel(helper, PIPE.west());
        source.setItem(0, new ItemStack(Items.STONE, 64));
        table(helper, PIPE.east(), new ItemStackHandler(600));
        PipeDataBlockEntity pipe = pipe(helper, ModBlocks.ITEM_PIPE.get());
        onlyChannelOne(pipe); // so it is the last one to run
        pipe.channels(WEST).rule(1).applySetting(WEST, PipeDataBlockEntity.SETTING_FILL, 64, PipeKind.ITEMS);
        BlockPos at = helper.absolutePos(PIPE);
        helper.runAfterDelay(60, () -> {
            helper.assertTrue(manager(helper).isFillPaused(at, WEST, PipeKind.ITEMS, 1),
                    "Setup: channel 2 shows no notice");
            source.setItem(0, ItemStack.EMPTY);
            pipe.configureChannel(WEST, 0, false, true, false);
            pipe.configureChannel(WEST, 1, false, false, true);
            pipe.applySetting(WEST, PipeDataBlockEntity.SETTING_FILL, 64, PipeKind.ITEMS);
            helper.assertTrue(pipe.channels(WEST) == null, "Setup: the side still has channels");
            helper.assertFalse(manager(helper).isFillPaused(at, WEST, PipeKind.ITEMS, 0), "The notice stayed behind");
            pipe.configureChannel(WEST, 1, false, true, false);
            helper.assertFalse(manager(helper).isFillPaused(at, WEST, PipeKind.ITEMS, 1),
                    "A new channel 2 got the old notice");
            SwitchableInventory.set(helper.absolutePos(PIPE.east()), false);
            helper.succeed();
        });
    }

    /**
     * Max stock on the second insert channel of a face that also pulls: only that channel's screen shows the notice.
     */
    @GameTest(template = EMPTY, timeoutTicks = 100)
    public static void maxStockNoticeBelongsToItsChannel(GameTestHelper helper) {
        barrel(helper, PIPE.west()).setItem(0, new ItemStack(Items.STONE, 64));
        table(helper, PIPE.east(), new ItemStackHandler(600));
        PipeDataBlockEntity pipe = pipe(helper, ModBlocks.ITEM_PIPE.get());
        pipe.configureChannel(WEST, 1, false, true, false);
        pipe.configureChannel(EAST, 1, true, true, false);
        pipe.configureChannel(EAST, 2, false, true, false);
        pipe.channels(EAST).rule(1).applySetting(EAST, PipeDataBlockEntity.SETTING_MAX_STOCK, 10, PipeKind.ITEMS);
        BlockPos at = helper.absolutePos(PIPE);
        // The first send comes up to 20 ticks after the start, the second channel's turn an interval (20) later.
        helper.runAfterDelay(65, () -> {
            boolean first = manager(helper).isStockPaused(at, EAST, PipeKind.ITEMS, 0);
            boolean second = manager(helper).isStockPaused(at, EAST, PipeKind.ITEMS, 1);
            SwitchableInventory.set(helper.absolutePos(PIPE.east()), false);
            helper.assertTrue(!first && second,
                    "Max stock notice: " + first + " without a limit, " + second + " with one");
            helper.succeed();
        });
    }

    // ---------------------------------------------------------------- nothing next to the face

    /**
     * A channel face with no block next to it says so and sleeps; a chest placed there is used at once, however long
     * Send every is. Before, the face kept looking on its own schedule, so the chest waited up to a whole Send every.
     */
    @GameTest(template = EMPTY, timeoutTicks = 120)
    public static void channelFaceWakesWhenABlockIsPlaced(GameTestHelper helper) {
        barrel(helper, PIPE.east());
        PipeDataBlockEntity pipe = pipe(helper, ModBlocks.ITEM_PIPE.get());
        onlyChannelOne(pipe);
        pipe.channels(WEST).rule(1).applySetting(WEST, PipeDataBlockEntity.SETTING_INTERVAL, 1_200, PipeKind.ITEMS);
        helper.runAfterDelay(40, () -> {
            BlockPos at = helper.absolutePos(PIPE);
            int channel = manager(helper).sideStatus(at, WEST, PipeKind.ITEMS, 1);
            int side = manager(helper).sideStatus(at, WEST, -1);
            helper.assertTrue(channel == SideStatus.NO_SOURCE && side == SideStatus.NO_SOURCE,
                    "Status with nothing there: channel " + channel + ", side " + side);
            helper.assertFalse(stuck(helper, 0), "A face with nothing to pull from is listed as stuck");
            barrel(helper, PIPE.west()).setItem(0, new ItemStack(Items.STONE, 64));
        });
        helper.runAfterDelay(70, () -> {
            Container far = (Container) helper.getLevel().getBlockEntity(helper.absolutePos(PIPE.east()));
            helper.assertTrue(far.countItem(Items.STONE) > 0, "Nothing arrived 30 ticks after the barrel was placed");
            helper.succeed();
        });
    }

    /**
     * Out of time in the middle of a face's turn: it has noted "nothing here" but doesn't sleep yet, so a chest placed
     * now wakes nobody. Its next turn must really look again, or it would sleep beside the chest for good.
     */
    @GameTest(template = EMPTY, timeoutTicks = 150)
    public static void channelFaceNeverSleepsBesideANewBlock(GameTestHelper helper) {
        barrel(helper, PIPE.east());
        onlyChannelOne(pipe(helper, ModBlocks.ITEM_PIPE.get()));
        BlockPos at = helper.absolutePos(PIPE);
        long[] placedAt = {-1};
        helper.onEachTick(() -> {
            if (placedAt[0] < 0 && NetworkTestAccess.sleeps(manager(helper), at, WEST)) {
                NetworkTestAccess.wakeWithMemory(manager(helper), at, WEST, helper.getLevel().getGameTime() + 3);
                barrel(helper, PIPE.west()).setItem(0, new ItemStack(Items.STONE, 64));
                placedAt[0] = helper.getTick();
            }
        });
        helper.succeedWhen(() -> {
            Container far = (Container) helper.getLevel().getBlockEntity(helper.absolutePos(PIPE.east()));
            helper.assertTrue(placedAt[0] >= 0 && far.countItem(Items.STONE) > 0, "Barrel placed at " + placedAt[0]
                    + ", nothing arrived by tick " + helper.getTick());
        });
    }

    // ---------------------------------------------------------------- a pipe removed by its own transfer

    /**
     * The first items that arrive make the destination remove the pipe (a block breaker, a multiblock that forms). The
     * pipe's other pull side must not run any more: the pipe is gone.
     */
    @GameTest(template = EMPTY, timeoutTicks = 60)
    public static void removedPipeRunsNoOtherSide(GameTestHelper helper) {
        BlockPos at = helper.absolutePos(PIPE);
        table(helper, PIPE.south(), new ItemStackHandler(9) {
            @Override
            public ItemStack insertItem(int slot, ItemStack stack, boolean simulate) {
                if (!simulate) {
                    helper.getLevel().removeBlock(at, false);
                }
                return super.insertItem(slot, stack, simulate);
            }
        });
        ItemStackHandler west = new ItemStackHandler(1);
        ItemStackHandler east = new ItemStackHandler(1);
        west.setStackInSlot(0, new ItemStack(Items.STONE, 64));
        east.setStackInSlot(0, new ItemStack(Items.COAL, 64));
        table(helper, PIPE.west(), west);
        table(helper, PIPE.east(), east);
        PipeDataBlockEntity pipe = pipe(helper, ModBlocks.ITEM_PIPE.get());
        BasePipeBlock.setPullSidesForTest(helper.getLevel(), at,
                1 << WEST.get3DDataValue() | 1 << EAST.get3DDataValue());
        pipe.configureChannel(WEST, 1, false, true, false); // west runs before east
        helper.runAfterDelay(20, () -> {
            int left = east.getStackInSlot(0).getCount();
            int sent = 64 - west.getStackInSlot(0).getCount();
            int listeners = SwitchableInventory.listenerCount(helper.absolutePos(PIPE.east()));
            for (BlockPos pos : new BlockPos[]{PIPE.south(), PIPE.west(), PIPE.east()}) {
                SwitchableInventory.set(helper.absolutePos(pos), false);
            }
            helper.assertTrue(sent > 0 && helper.getBlockState(PIPE).isAir(), "Setup: the pipe is still there");
            helper.assertTrue(left == 64, "The removed pipe still sent " + (64 - left) + " items from its other side");
            // On Forge the dropped network already answers nothing; what running the side left behind was a listener.
            helper.assertTrue(listeners == 0, "The removed pipe left " + listeners + " listeners on its other source");
            helper.succeed();
        });
    }

    // ---------------------------------------------------------------- spread over the interval

    /**
     * Nine channel faces woken together (one network, just built) don't stay on the same tick for good: they spread
     * over the interval, as ordinary sides do. Before, all nine ran on one tick in 20.
     */
    @GameTest(template = EMPTY, timeoutTicks = 120)
    public static void channelFacesSpreadOverTheInterval(GameTestHelper helper) {
        Set<Long> ticks = new TreeSet<>();
        long from = helper.getLevel().getGameTime() + 40;
        for (int x = 0; x < 9; x++) {
            ItemStackHandler source = new ItemStackHandler(1) {
                @Override
                public ItemStack extractItem(int slot, int amount, boolean simulate) {
                    long now = helper.getLevel().getGameTime();
                    if (now >= from) {
                        ticks.add(now % 20);
                    }
                    return super.extractItem(slot, amount, simulate);
                }
            };
            source.setStackInSlot(0, new ItemStack(Items.STONE, 64));
            table(helper, new BlockPos(x, 1, 1), source);
            barrel(helper, new BlockPos(x, 1, 3));
        }
        for (int x = 0; x < 9; x++) {
            helper.setBlock(new BlockPos(x, 1, 2), ModBlocks.ITEM_PIPE.get().defaultBlockState());
        }
        for (int x = 0; x < 9; x++) {
            BlockPos at = helper.absolutePos(new BlockPos(x, 1, 2));
            BasePipeBlock.refreshArms(helper.getLevel(), at);
            BasePipeBlock.setPullSidesForTest(helper.getLevel(), at, 1 << Direction.NORTH.get3DDataValue());
            BasePipeBlock.ensureData(helper.getLevel(), at);
            PipeDataBlockEntity pipe = (PipeDataBlockEntity) helper.getLevel().getBlockEntity(at);
            pipe.configureChannel(Direction.NORTH, 1, false, true, false);
            pipe.configureChannel(Direction.NORTH, 0, false, false, false);
            pipe.configureChannel(Direction.SOUTH, 1, true, true, false);
        }
        helper.runAfterDelay(100, () -> {
            for (int x = 0; x < 9; x++) {
                SwitchableInventory.set(helper.absolutePos(new BlockPos(x, 1, 1)), false);
            }
            helper.assertTrue(ticks.size() >= 3,
                    "Nine faces with a 20 tick interval ran on these ticks of 20: " + ticks);
            helper.succeed();
        });
    }
}
