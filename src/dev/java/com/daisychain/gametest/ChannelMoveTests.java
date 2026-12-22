package com.daisychain.gametest;

import com.daisychain.block.BasePipeBlock;
import com.daisychain.block.PipeDataBlockEntity;
import com.daisychain.block.PipeKind;
import com.daisychain.block.RedstoneMode;
import com.daisychain.command.StressTestEnergy;
import com.daisychain.config.UpgradeSpeeds;
import com.daisychain.network.NetworkManager;
import com.daisychain.network.SideStatus;
import com.daisychain.registry.ModBlocks;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.neoforged.neoforge.transfer.ResourceHandler;
import net.neoforged.neoforge.transfer.item.ItemResource;
import net.neoforged.neoforge.transfer.item.ItemStacksResourceHandler;
import net.neoforged.neoforge.transfer.transaction.Transaction;
import net.neoforged.neoforge.transfer.transaction.TransactionContext;

import java.util.Set;
import java.util.TreeSet;

/**
 * Numbered channels must work like ordinary sides: pushed energy, redstone changes, the screens' notices, sleeping next
 * to nothing, and when they run. Channel numbers here count from 0, so 1 is the screen's channel 2.
 * Layout: the source west of the pipe at (2,1,2), the destination east of it.
 */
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

    private static void table(GameTestHelper helper, BlockPos pos, ResourceHandler<ItemResource> handler) {
        SwitchableInventory.setHandler(helper.absolutePos(pos), handler);
        helper.setBlock(pos, Blocks.ENCHANTING_TABLE.defaultBlockState());
    }

    /** A plain inventory with this many slots. */
    private static class Slots extends ItemStacksResourceHandler {
        Slots(int slots) {
            super(slots);
        }

        void setStackInSlot(int slot, ItemStack stack) {
            set(slot, ItemResource.of(stack), stack.getCount());
        }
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
        try (Transaction move = Transaction.openRoot()) {
            int taken = manager(helper).receivePushedEnergy(helper.absolutePos(PIPE), WEST, amount, move);
            move.commit();
            return taken;
        }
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
            helper.assertTrue(push(helper, 100) == 100 && push(helper, 100) == 0, "Send every 40 let two pushes through");
            rule.applySetting(WEST, PipeDataBlockEntity.SETTING_INTERVAL, 0, PipeKind.ENERGY_RES);
            rule.applySetting(WEST, PipeDataBlockEntity.SETTING_BATCH, 50, PipeKind.ENERGY_RES);
        });
        helper.runAfterDelay(15, () -> {
            helper.assertTrue(push(helper, 100) == 50 && push(helper, 100) == 0, "A Batch of 50 was passed in one tick");
            helper.succeed();
        });
    }
}
