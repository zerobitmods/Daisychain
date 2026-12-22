package com.daisychain.gametest;

import com.daisychain.Daisychain;
import com.daisychain.block.BasePipeBlock;
import com.daisychain.block.PipeDataBlockEntity;
import com.daisychain.block.PipeKind;
import com.daisychain.block.SideState;
import com.daisychain.network.NetworkManager;
import com.daisychain.registry.ModBlocks;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

import static com.daisychain.gametest.SideTestKit.EAST;
import static com.daisychain.gametest.SideTestKit.PIPE;
import static com.daisychain.gametest.SideTestKit.WEST;

/** Settings of pipes in the world, also when written there by /setblock, /data or building tools. */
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

    /** The same pipe put down without its settings (/setblock, a building tool): its insert filter is gone at once. */
    @GameTest(template = EMPTY, timeoutTicks = 150)
    public static void plainPipeOverInsertFilterTakesEverything(GameTestHelper h) {
        BlockPos second = PIPE.east(), chest = second.east();
        h.setBlock(PIPE.west(), Blocks.BARREL.defaultBlockState());
        h.setBlock(chest, Blocks.BARREL.defaultBlockState());
        SideTestKit.pipe(h, second, ModBlocks.ITEM_PIPE.get(), 0)
                .setFilterEntry(EAST, 0, new ItemStack(Items.COAL), true, PipeKind.ITEMS);
        SideTestKit.pipe(h, PIPE, ModBlocks.ITEM_PIPE.get(), 1 << WEST.get3DDataValue());
        SideTestKit.inventory(h, PIPE.west()).setItem(0, new ItemStack(Items.STONE, 4));
        h.runAfterDelay(45, () -> {
            h.assertTrue(SideTestKit.inventory(h, chest).countItem(Items.STONE) == 0, "Setup: the filter isn't used");
            BlockPos at = h.absolutePos(second);
            h.getLevel().setBlock(at, h.getLevel().getBlockState(at).setValue(BasePipeBlock.HAS_DATA, false), 3);
        });
        h.runAfterDelay(130, () -> {
            int stone = SideTestKit.inventory(h, chest).countItem(Items.STONE);
            h.assertTrue(stone == 4, "The filter of the replaced pipe still counts: " + stone + " of 4 stone arrived");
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

    /**
     * A pull side with nothing next to it keeps its arm and stays a pull side, with settings or without. (Clients used
     * to get a mask of the sides with settings for this; only the pull mark counts.)
     */
    @GameTest(template = EMPTY)
    public static void pullSettingsKeepArmAndData(GameTestHelper h) {
        PipeDataBlockEntity pipe = SideTestKit.pipe(h, PIPE, ModBlocks.ITEM_PIPE.get(), 1 << WEST.get3DDataValue());
        stillPulls(h, "new");
        pipe.setFilterEntry(WEST, 0, new ItemStack(Items.STONE), false, PipeKind.ITEMS);
        pipe.applySetting(WEST, PipeDataBlockEntity.SETTING_BATCH, 5, PipeKind.ITEMS);
        stillPulls(h, "with a filter and a batch");
        CompoundTag saved = SideTestKit.save(h, pipe);
        PipeDataBlockEntity loaded = new PipeDataBlockEntity(pipe.getBlockPos(), pipe.getBlockState());
        SideTestKit.load(h, loaded, saved);
        h.assertTrue(loaded.batch(WEST, PipeKind.ITEMS) == 5 && loaded.hasPullSettings()
                && loaded.activeFilter(WEST, PipeKind.ITEMS) != null
                && loaded.filterEntry(WEST, 0, false, PipeKind.ITEMS).is(Items.STONE), "Settings lost by saving");
        pipe.applySetting(WEST, PipeDataBlockEntity.SETTING_BATCH, 0, PipeKind.ITEMS);
        stillPulls(h, "with a filter");
        h.assertTrue(pipe.hasPullSettings(), "A filter alone doesn't count as a pull setting");
        pipe.clearFilter(WEST, false, PipeKind.ITEMS);
        stillPulls(h, "with everything cleared");
        h.assertTrue(!pipe.hasPullSettings(), "Cleared settings still count");
        h.succeed();
    }

    private static void stillPulls(GameTestHelper h, String when) {
        h.assertTrue(SideTestKit.side(h, PIPE, WEST) == SideState.EXTRACT, "Arm of a pull side " + when + ": "
                + SideTestKit.side(h, PIPE, WEST));
        SideTestKit.data(h, PIPE); // throws if the settings are gone
    }
}
