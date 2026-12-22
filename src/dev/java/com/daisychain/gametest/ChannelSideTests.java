package com.daisychain.gametest;

import com.daisychain.Daisychain;
import com.daisychain.block.BasePipeBlock;
import com.daisychain.block.PipeDataBlockEntity;
import com.daisychain.block.SideState;
import com.daisychain.registry.ModBlocks;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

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
}
