package com.daisychain.gametest;

import com.daisychain.Daisychain;
import com.daisychain.block.BasePipeBlock;
import com.daisychain.block.PipeDataBlockEntity;
import com.daisychain.block.PipeKind;
import com.daisychain.block.SideState;
import com.daisychain.network.NetworkManager;
import com.daisychain.registry.ModBlocks;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

import static com.daisychain.gametest.SideTestKit.EAST;
import static com.daisychain.gametest.SideTestKit.PIPE;
import static com.daisychain.gametest.SideTestKit.WEST;

/** A side with numbered channels: its channels alone decide what it does, whatever stands next to it. */
@GameTestHolder(Daisychain.MOD_ID)
@PrefixGameTestTemplate(false)
public final class ChannelSideTests {
    private static final String EMPTY = "empty";

    private ChannelSideTests() {
    }

    /** The source is swapped for a pipe and put back: the Extract channel pulls again (its pull mark used to be lost). */
    @GameTest(template = EMPTY, timeoutTicks = 100)
    public static void channelPullsAgainAfterPipeCameAndWent(GameTestHelper h) {
        pipeComesAndGoes(h, true);
    }

    /** The same with Extract channels only: the side used to be dead in both directions. */
    @GameTest(template = EMPTY, timeoutTicks = 100)
    public static void extractOnlyChannelsSurvivePipe(GameTestHelper h) {
        pipeComesAndGoes(h, false);
    }

    private static void pipeComesAndGoes(GameTestHelper h, boolean mixed) {
        SideTestKit.line(h).configureChannel(WEST, 1, mixed, true, false);
        h.setBlock(PIPE.west(), ModBlocks.ITEM_PIPE.get().defaultBlockState());
        h.runAfterDelay(2, () -> {
            h.assertTrue(SideTestKit.side(h, PIPE, WEST) == SideState.CONNECTED, "Setup: the pipes didn't link");
            h.setBlock(PIPE.west(), Blocks.BARREL.defaultBlockState());
            SideTestKit.inventory(h, PIPE.west()).setItem(0, new ItemStack(Items.STONE, 64));
        });
        h.runAfterDelay(70, () -> {
            h.assertTrue(SideTestKit.side(h, PIPE, WEST) == SideState.EXTRACT, "The side is drawn as "
                    + SideTestKit.side(h, PIPE, WEST));
            int moved = SideTestKit.inventory(h, PIPE.east()).countItem(Items.STONE);
            h.assertTrue(moved > 0, "The Extract channel never pulled again");
            h.succeed();
        });
    }

    /** A pipe saved with the pull mark already lost is repaired when its chunk loads. */
    @GameTest(template = EMPTY, timeoutTicks = 60)
    public static void lostChannelPullRepairedOnLoad(GameTestHelper h) {
        PipeDataBlockEntity pipe = SideTestKit.line(h);
        pipe.configureChannel(WEST, 1, true, true, false);
        var broken = SideTestKit.save(h, pipe);
        broken.putByte("Extract", (byte) 0);
        var level = h.getLevel();
        var at = pipe.getBlockPos();
        level.setBlock(at, level.getBlockState(at).setValue(BasePipeBlock.propertyFor(WEST), SideState.CONNECTED),
                Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
        // A block entity read from disk gets its settings before it has a level.
        PipeDataBlockEntity loaded = new PipeDataBlockEntity(at, level.getBlockState(at));
        SideTestKit.load(h, loaded, broken);
        level.setBlockEntity(loaded);
        h.runAfterDelay(5, () -> {
            h.assertTrue(SideTestKit.data(h, PIPE) == loaded, "Setup: the loaded settings aren't in the world");
            h.assertTrue((loaded.extractMask() & 1 << WEST.get3DDataValue()) != 0, "The pull mark is still missing");
            h.assertTrue(SideTestKit.side(h, PIPE, WEST) == SideState.EXTRACT, "The side is still drawn as "
                    + SideTestKit.side(h, PIPE, WEST));
            h.succeed();
        });
    }

    /**
     * The Pipe sides screen greys its keys out on a side its channels decide (they used to look usable and do nothing),
     * and a wrench click pauses and resumes the channels even while the machine is gone.
     */
    @GameTest(template = EMPTY)
    public static void channelSideKeysAndWrench(GameTestHelper h) {
        PipeDataBlockEntity pipe = SideTestKit.line(h);
        pipe.configureChannel(WEST, 1, true, true, false);
        int allowed = SideTestKit.block(h, PIPE).allowedModes(h.getLevel(), pipe.getBlockPos(), WEST);
        h.assertTrue(allowed == 0, "Mode keys that do nothing are offered: " + allowed);
        h.setBlock(PIPE.west(), Blocks.AIR.defaultBlockState());
        var player = SideTestKit.clicker(h, true);
        SideTestKit.click(h, player, SideTestKit.wrench(), PIPE, WEST);
        h.assertTrue(pipe.channels(WEST).paused(), "The wrench did nothing with the machine gone");
        h.assertTrue(player.wasTold("message.daisychain.channels_paused"), "Told: " + player.told);
        SideTestKit.click(h, player, SideTestKit.wrench(), PIPE, WEST);
        h.assertTrue(!pipe.channels(WEST).paused() && player.wasTold("message.daisychain.channels_resumed"),
                "The second click didn't resume; told: " + player.told);
        h.succeed();
    }

    /** A link switched Off, then the pipe is swapped for a barrel: the wrench turns the channel side back on. */
    @GameTest(template = EMPTY, timeoutTicks = 100)
    public static void offChannelLinkComesBackByWrench(GameTestHelper h) {
        offLinkComesBack(h, true);
    }

    /** The same from the Pipe sides screen, with Insert channels only (no settings screen opened there either). */
    @GameTest(template = EMPTY, timeoutTicks = 100)
    public static void offChannelLinkComesBackByScreen(GameTestHelper h) {
        offLinkComesBack(h, false);
    }

    private static void offLinkComesBack(GameTestHelper h, boolean wrench) {
        PipeDataBlockEntity pipe = SideTestKit.line(h);
        var level = h.getLevel();
        var at = pipe.getBlockPos();
        pipe.configureChannel(WEST, 1, true, true, false);
        if (!wrench) {
            pipe.configureChannel(WEST, 0, true, true, false);
        }
        h.setBlock(PIPE.west(), ModBlocks.ITEM_PIPE.get().defaultBlockState());
        var player = SideTestKit.clicker(h, true);
        SideTestKit.block(h, PIPE).setSideModeFromScreen(level, at, WEST, player, BasePipeBlock.MODE_DISCONNECTED);
        h.assertTrue(pipe.isDisconnected(WEST), "Setup: the link wasn't switched off");
        h.assertTrue(!BasePipeBlock.isPullSide(level, at, level.getBlockState(at), WEST),
                "A link switched off counts as a pull side");
        h.setBlock(PIPE.west(), Blocks.BARREL.defaultBlockState());
        SideTestKit.inventory(h, PIPE.west()).setItem(0, new ItemStack(Items.STONE, 64));
        int allowed = SideTestKit.block(h, PIPE).allowedModes(level, at, WEST);
        if (wrench) {
            SideTestKit.click(h, player, SideTestKit.wrench(), PIPE, WEST);
        } else {
            SideTestKit.block(h, PIPE).setSideModeFromScreen(level, at, WEST, player, BasePipeBlock.MODE_NORMAL);
        }
        h.assertTrue(!pipe.isDisconnected(WEST), "The channel side can't be switched on again");
        h.assertTrue(allowed == 1 << BasePipeBlock.MODE_NORMAL, "Offered modes while off: " + allowed);
        h.assertTrue(!pipe.channels(WEST).paused(), "Switching the side on paused its channels");
        SideState wanted = wrench ? SideState.EXTRACT : SideState.CONNECTED;
        h.assertTrue(SideTestKit.side(h, PIPE, WEST) == wanted, "Drawn as " + SideTestKit.side(h, PIPE, WEST));
        if (!wrench) {
            h.succeed();
            return;
        }
        h.runAfterDelay(60, () -> {
            h.assertTrue(SideTestKit.inventory(h, PIPE.east()).countItem(Items.STONE) > 0, "Nothing moved after it");
            h.succeed();
        });
    }

    /** Pull settings of channels 2-8 are read as they are used: editing one doesn't rebuild the whole network. */
    @GameTest(template = EMPTY, timeoutTicks = 100)
    public static void channelPullEditKeepsNetwork(GameTestHelper h) {
        PipeDataBlockEntity pipe = SideTestKit.line(h);
        pipe.configureChannel(WEST, 1, false, true, false);
        pipe.configureChannel(WEST, 0, false, false, false);
        pipe.configureChannel(EAST, 1, true, true, false);
        var manager = NetworkManager.get(h.getLevel());
        var before = manager.getOrBuild(pipe.getBlockPos());
        var pull = pipe.channels(WEST).rule(1);
        pull.applySetting(WEST, PipeDataBlockEntity.SETTING_BATCH, 5, PipeKind.ITEMS);
        pull.applySetting(WEST, PipeDataBlockEntity.SETTING_INTERVAL, 200, PipeKind.ITEMS); // one send in this test
        pull.setFilterEntry(WEST, 0, new ItemStack(Items.STONE), false, PipeKind.ITEMS);
        pipe.setFilterEntry(WEST, 0, new ItemStack(Items.COAL), false, PipeKind.ITEMS); // channel 1 of the same face
        h.assertTrue(manager.getOrBuild(pipe.getBlockPos()) == before, "A pull edit on a channel rebuilt the network");
        SideTestKit.inventory(h, PIPE.west()).setItem(0, new ItemStack(Items.DIRT, 64));
        SideTestKit.inventory(h, PIPE.west()).setItem(1, new ItemStack(Items.STONE, 64));
        h.runAfterDelay(50, () -> {
            var east = SideTestKit.inventory(h, PIPE.east());
            h.assertTrue(east.countItem(Items.STONE) == 5 && east.countItem(Items.DIRT) == 0, "Batch and filter not used: "
                    + east.countItem(Items.STONE) + " stone, " + east.countItem(Items.DIRT) + " dirt");
            var now = manager.getOrBuild(pipe.getBlockPos());
            pipe.channels(EAST).rule(1).applySetting(EAST, PipeDataBlockEntity.SETTING_PRIORITY, 5, PipeKind.ITEMS);
            h.assertTrue(manager.getOrBuild(pipe.getBlockPos()) != now, "An insert edit must reach the destinations");
            h.succeed();
        });
    }
}
