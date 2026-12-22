package com.daisychain.gametest;

import com.daisychain.block.BasePipeBlock;
import com.daisychain.filter.ItemFilter;
import com.daisychain.menu.PullSideMenu;
import com.daisychain.network.NetworkManager;
import com.daisychain.registry.ModBlocks;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;

import static com.daisychain.gametest.SideTestKit.PIPE;

/** Clicks and packets of an open settings screen, checked on the server. */
public final class MenuEditTests {
    private static final String EMPTY = "empty";
    /** First slot of the player's own inventory in the menu (after the upgrade and the filter slots). */
    private static final int OWN = 1 + ItemFilter.SIZE + PullSideMenu.SIMPLE_SIZE;

    private MenuEditTests() {
    }

    /**
     * Opening an unused Insert screen gives the pipe its settings storage and closing it takes it away again; so does a
     * cover. Neither changes what the network connects, so it isn't rebuilt. A pipe really replaced still is.
     */
    @GameTest(template = EMPTY)
    public static void settingsComingAndGoingKeepNetwork(GameTestHelper h) {
        var level = h.getLevel();
        h.setBlock(PIPE.west(), Blocks.BARREL.defaultBlockState());
        SideTestKit.pipe(h, PIPE, ModBlocks.ITEM_PIPE.get(), 0);
        var at = h.absolutePos(PIPE);
        BasePipeBlock.dropDataIfUnused(level, at);
        var manager = NetworkManager.get(level);
        var network = manager.getOrBuild(at);
        BasePipeBlock.ensureData(level, at);
        BasePipeBlock.dropDataIfUnused(level, at);
        h.assertTrue(level.getBlockEntity(at) == null, "Setup: the settings storage stayed");
        h.assertTrue(manager.getOrBuild(at) == network, "Closing an unused screen rebuilt the network");
        BasePipeBlock.ensureData(level, at);
        SideTestKit.data(h, PIPE).setCover(Blocks.STONE.defaultBlockState());
        SideTestKit.data(h, PIPE).setCover(null);
        BasePipeBlock.dropDataIfUnused(level, at);
        h.assertTrue(manager.getOrBuild(at) == network, "Taking a cover off rebuilt the network");
        BasePipeBlock.ensureData(level, at);
        level.setBlock(at, ModBlocks.FLUID_PIPE.get().defaultBlockState(), Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
        h.assertTrue(manager.getOrBuild(at) != network, "A fluid pipe took over the item network");
        h.succeed();
    }
}
