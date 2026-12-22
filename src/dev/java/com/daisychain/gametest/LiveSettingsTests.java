package com.daisychain.gametest;

import com.daisychain.Daisychain;
import com.daisychain.block.PipeDataBlockEntity;
import com.daisychain.block.PipeKind;
import com.daisychain.block.SideState;
import com.daisychain.network.NetworkManager;
import com.daisychain.registry.ModBlocks;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

import static com.daisychain.gametest.SideTestKit.EAST;
import static com.daisychain.gametest.SideTestKit.PIPE;
import static com.daisychain.gametest.SideTestKit.WEST;

/** Settings written into a pipe that is already in the world (/setblock and /data with data, building tools). */
@GameTestHolder(Daisychain.MOD_ID)
@PrefixGameTestTemplate(false)
public final class LiveSettingsTests {
    private static final String EMPTY = "empty";

    private LiveSettingsTests() {
    }

    /** /setblock of a pulling pipe between barrels other pipes already touch: it pulls, and is drawn so. */
    @GameTest(template = EMPTY, timeoutTicks = 120)
    public static void setblockPullNextToKnownBarrels(GameTestHelper h) {
        BlockPos barrel = PIPE.west();
        h.setBlock(barrel, Blocks.BARREL.defaultBlockState());
        h.setBlock(PIPE.east(), Blocks.BARREL.defaultBlockState());
        SideTestKit.pipe(h, barrel.above(), ModBlocks.ITEM_PIPE.get(), 0);
        SideTestKit.pipe(h, PIPE.east().above(), ModBlocks.ITEM_PIPE.get(), 0);
        SideTestKit.inventory(h, barrel).setItem(0, new ItemStack(Items.STONE, 12));
        h.runAfterDelay(5, () -> SideTestKit.command(h, "setblock", PIPE,
                "daisychain:item_pipe[has_data=true]{Extract:16b}"));
        h.runAfterDelay(80, () -> {
            h.assertTrue(SideTestKit.side(h, PIPE, WEST) == SideState.EXTRACT, "The pull side is drawn as "
                    + SideTestKit.side(h, PIPE, WEST));
            int moved = SideTestKit.inventory(h, PIPE.east()).countItem(Items.STONE);
            h.assertTrue(moved == 12, "The pasted pull side moved " + moved + " of 12");
            h.succeed();
        });
    }

    /** New settings written over a working pipe: the new side pulls, and the new insert filter counts. */
    @GameTest(template = EMPTY, timeoutTicks = 150)
    public static void newSettingsOnWorkingPipe(GameTestHelper h) {
        PipeDataBlockEntity pipe = SideTestKit.line(h);
        BlockPos up = PIPE.above();
        h.setBlock(up, Blocks.BARREL.defaultBlockState());
        pipe.applySetting(Direction.UP, PipeDataBlockEntity.SETTING_INSERT_OFF, 1, PipeKind.ITEMS);
        // What the pipe should become: pulls from above instead of from the west, and only the east side takes coal.
        PipeDataBlockEntity wanted = SideTestKit.pipe(h, new BlockPos(6, 1, 2), ModBlocks.ITEM_PIPE.get(),
                1 << Direction.UP.get3DDataValue());
        wanted.setFilterEntry(EAST, 0, new ItemStack(Items.COAL), true, PipeKind.ITEMS);
        wanted.applySetting(WEST, PipeDataBlockEntity.SETTING_INSERT_OFF, 1, PipeKind.ITEMS);
        SideTestKit.inventory(h, PIPE.west()).setItem(0, new ItemStack(Items.DIRT, 1));
        h.runAfterDelay(50, () -> {
            h.assertTrue(SideTestKit.inventory(h, PIPE.east()).countItem(Items.DIRT) == 1, "Setup: the line doesn't work");
            SideTestKit.load(h, pipe, SideTestKit.save(h, wanted));
            // Coal behind stone the east side no longer takes.
            SideTestKit.inventory(h, up).setItem(0, new ItemStack(Items.STONE, 8));
            SideTestKit.inventory(h, up).setItem(1, new ItemStack(Items.COAL, 8));
        });
        h.runAfterDelay(110, () -> {
            var east = SideTestKit.inventory(h, PIPE.east());
            h.assertTrue(SideTestKit.side(h, PIPE, Direction.UP) == SideState.EXTRACT
                    && SideTestKit.side(h, PIPE, WEST) == SideState.CONNECTED, "The arms still show the old settings");
            h.assertTrue(east.countItem(Items.STONE) == 0, "The new insert filter isn't used");
            h.assertTrue(east.countItem(Items.COAL) == 8, east.countItem(Items.COAL) + " of 8 coal pulled from above");
            h.succeed();
        });
    }

    /** The same with nothing to redraw: only an insert filter is new, and the destination must use it at once. */
    @GameTest(template = EMPTY, timeoutTicks = 120)
    public static void newInsertFilterOnWorkingPipe(GameTestHelper h) {
        PipeDataBlockEntity pipe = SideTestKit.line(h);
        SideTestKit.inventory(h, PIPE.west()).setItem(0, new ItemStack(Items.DIRT, 1));
        h.runAfterDelay(40, () -> {
            var east = SideTestKit.inventory(h, PIPE.east());
            h.assertTrue(east.countItem(Items.DIRT) == 1, "Setup: the line doesn't work");
            var before = SideTestKit.save(h, pipe);
            pipe.setFilterEntry(EAST, 0, new ItemStack(Items.COAL), true, PipeKind.ITEMS);
            var filtered = SideTestKit.save(h, pipe);
            SideTestKit.load(h, pipe, before);
            var manager = NetworkManager.get(h.getLevel());
            manager.onPipeChanged(pipe.getBlockPos());
            manager.getOrBuild(pipe.getBlockPos()); // a network that knows no filter here
            SideTestKit.load(h, pipe, filtered);
            SideTestKit.inventory(h, PIPE.west()).setItem(0, new ItemStack(Items.STONE, 4));
            SideTestKit.inventory(h, PIPE.west()).setItem(1, new ItemStack(Items.COAL, 4));
        });
        h.runAfterDelay(90, () -> {
            var east = SideTestKit.inventory(h, PIPE.east());
            h.assertTrue(east.countItem(Items.STONE) == 0 && east.countItem(Items.COAL) == 4, "The new insert filter isn't "
                    + "used: " + east.countItem(Items.STONE) + " stone, " + east.countItem(Items.COAL) + " coal arrived");
            h.succeed();
        });
    }
}
