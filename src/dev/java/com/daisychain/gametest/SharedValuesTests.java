package com.daisychain.gametest;

import com.daisychain.Daisychain;
import com.daisychain.block.PipeDataBlockEntity;
import com.daisychain.block.PipeKind;
import com.daisychain.filter.FluidGhost;
import com.daisychain.filter.ItemFilter;
import com.daisychain.registry.ModBlocks;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.material.Fluids;
import net.neoforged.neoforge.fluids.FluidStack;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;

import static com.daisychain.gametest.SideTestKit.PIPE;
import static com.daisychain.gametest.SideTestKit.WEST;

/**
 * Pipes and channels without numbers or filters all read the same empty values. Whatever is set, pasted or loaded on
 * one of them must stay there.
 */
@GameTestHolder(Daisychain.MOD_ID)
@PrefixGameTestTemplate(false)
public final class SharedValuesTests {
    private static final String EMPTY = "empty";

    private SharedValuesTests() {
    }

    /** Every setting on every side of one pipe, by hand and by pasting: pipes placed before and after it stay plain. */
    @GameTest(template = EMPTY)
    public static void settingsStayOnTheirPipe(GameTestHelper h) {
        List<Block> kinds = List.of(ModBlocks.ITEM_PIPE.get(), ModBlocks.FLUID_PIPE.get(), ModBlocks.ENERGY_PIPE.get(),
                ModBlocks.UNIVERSAL_PIPE.get());
        for (int k = 0; k < kinds.size(); k++) {
            Block block = kinds.get(k);
            BlockPos row = new BlockPos(0, 1 + 2 * (k / 2), 2 * (k % 2));
            PipeDataBlockEntity before = SideTestKit.pipe(h, row, block, 0);
            PipeDataBlockEntity changed = SideTestKit.pipe(h, row.east(2), block, 0);
            List<CompoundTag> plain = settings(h, before);
            fill(h, changed);
            List<CompoundTag> full = settings(h, changed);
            for (int i = 0; i < full.size(); i++) {
                h.assertTrue(!full.get(i).equals(plain.get(i)), "Setup: nothing was set on " + block);
            }
            PipeDataBlockEntity after = SideTestKit.pipe(h, row.east(4), block, 0);
            isPlain(h, before, plain, block + " placed before");
            isPlain(h, after, plain, block + " placed after");
            // The same by pasting, and pasting nothing makes it plain again.
            for (Direction side : Direction.values()) {
                after.pasteSide(side, false, changed.copySide(side, false, h.getLevel().registryAccess()),
                        h.getLevel().registryAccess());
                after.pasteSide(side, true, changed.copySide(side, true, h.getLevel().registryAccess()),
                        h.getLevel().registryAccess());
            }
            h.assertTrue(settings(h, after).equals(full), "Pasting every side of " + block + " didn't copy everything");
            isPlain(h, before, plain, block + " after a paste elsewhere");
            for (Direction side : Direction.values()) {
                after.pasteSide(side, false, new CompoundTag(), h.getLevel().registryAccess());
                after.pasteSide(side, true, new CompoundTag(), h.getLevel().registryAccess());
            }
            isPlain(h, after, plain, block + " with nothing pasted on it");
            h.assertTrue(settings(h, changed).equals(full), "Clearing one " + block + " changed another");
        }
        emptyIsEmpty(h);
        h.succeed();
    }

    /** Edits that change nothing (zeros, empty slots, clearing) on a plain pipe, and "Add from block" on one of two. */
    @GameTest(template = EMPTY)
    public static void editsOfNothingStayHarmless(GameTestHelper h) {
        PipeDataBlockEntity pipe = SideTestKit.line(h);
        PipeDataBlockEntity other = SideTestKit.pipe(h, PIPE.above(2), ModBlocks.ITEM_PIPE.get(), 0);
        List<CompoundTag> plain = settings(h, other);
        for (Direction side : Direction.values()) {
            for (int resource = 0; resource < PipeKind.RESOURCE_COUNT; resource++) {
                for (int setting = 0; setting <= PipeDataBlockEntity.SETTING_INTERVAL; setting++) {
                    pipe.applySetting(side, setting, -1000, resource);
                    pipe.applySetting(side, setting, 0, resource);
                }
                for (boolean insert : new boolean[]{false, true}) {
                    pipe.setFilterEntry(side, 0, ItemStack.EMPTY, insert, resource);
                    pipe.setFilterNumber(side, 0, ItemFilter.KEEP, 5, insert, resource);
                    pipe.clearFilter(side, insert, resource);
                }
            }
        }
        isPlain(h, pipe, plain, "edited with nothing");
        SideTestKit.inventory(h, PIPE.west()).setItem(0, new ItemStack(Items.STONE));
        int added = pipe.addFromNeighbor(h.getLevel(), pipe.getBlockPos(), WEST, false, PipeKind.ITEMS, 512);
        h.assertTrue(added == 1 && pipe.activeFilter(WEST, PipeKind.ITEMS) != null, "Setup: nothing added");
        isPlain(h, other, plain, "next to one that got a filter from a block");
        emptyIsEmpty(h);
        h.succeed();
    }

    /**
     * Saving and loading: into another pipe, into itself, and a plain save over a pipe with settings. Saved data in
     * memory can hold the pipe's own arrays, so later edits on the loaded pipe must not show in it or on the first.
     */
    @GameTest(template = EMPTY)
    public static void savingAndLoadingKeepsPipesApart(GameTestHelper h) {
        Block block = ModBlocks.UNIVERSAL_PIPE.get();
        PipeDataBlockEntity full = SideTestKit.pipe(h, PIPE.west(2), block, 0);
        PipeDataBlockEntity other = SideTestKit.pipe(h, PIPE, block, 0);
        PipeDataBlockEntity plainPipe = SideTestKit.pipe(h, PIPE.east(2), block, 0);
        List<CompoundTag> plain = settings(h, plainPipe);
        CompoundTag plainSave = SideTestKit.save(h, plainPipe).copy();
        fill(h, full);
        List<CompoundTag> all = settings(h, full);

        CompoundTag saved = SideTestKit.save(h, full);
        CompoundTag asSaved = saved.copy();
        SideTestKit.load(h, other, saved);
        h.assertTrue(settings(h, other).equals(all), "Loading into another pipe lost something");
        for (int setting : new int[]{PipeDataBlockEntity.SETTING_BATCH, PipeDataBlockEntity.SETTING_KEEP,
                PipeDataBlockEntity.SETTING_FILL, PipeDataBlockEntity.SETTING_MAX_STOCK,
                PipeDataBlockEntity.SETTING_INTERVAL}) {
            other.applySetting(WEST, setting, 1, PipeKind.ITEMS);
        }
        other.setFilterEntry(WEST, 5, new ItemStack(Items.DIRT), false, PipeKind.ITEMS);
        other.setFilterEntry(WEST, 5, new ItemStack(Items.DIRT), true, PipeKind.ITEMS);
        h.assertTrue(settings(h, full).equals(all), "Editing the loaded pipe changed the one it was saved from");
        h.assertTrue(saved.equals(asSaved), "Editing the loaded pipe changed the saved data");

        SideTestKit.load(h, full, SideTestKit.save(h, full));
        h.assertTrue(settings(h, full).equals(all), "Loading a pipe's own save lost something");
        h.assertTrue(SideTestKit.save(h, full).equals(asSaved), "Saving again gives something else");

        SideTestKit.load(h, other, plainSave);
        isPlain(h, other, plain, "after loading a plain pipe's save");
        isPlain(h, plainPipe, plain, "beside all this");
        h.assertTrue(settings(h, full).equals(all), "Loading a plain save into one pipe changed another");

        // What a client is sent holds the numbers, not the filters.
        PipeDataBlockEntity client = new PipeDataBlockEntity(full.getBlockPos(), full.getBlockState());
        SideTestKit.load(h, client, full.getUpdateTag(h.getLevel().registryAccess()));
        h.assertTrue(client.batch(WEST, PipeKind.FLUIDS) == full.batch(WEST, PipeKind.FLUIDS)
                && client.batch(WEST, PipeKind.FLUIDS) != 0
                && client.maxStock(WEST, PipeKind.ENERGY_RES) == full.maxStock(WEST, PipeKind.ENERGY_RES)
                && client.activeFilter(WEST, PipeKind.ITEMS) == null, "The client's numbers differ");
        emptyIsEmpty(h);
        h.succeed();
    }

    /** Each channel of a side has its own numbers and filters, also after copying, deleting, saving and pasting. */
    @GameTest(template = EMPTY)
    public static void channelsKeepTheirOwnValues(GameTestHelper h) {
        Block block = ModBlocks.UNIVERSAL_PIPE.get();
        PipeDataBlockEntity pipe = SideTestKit.pipe(h, PIPE, block, 1 << WEST.get3DDataValue());
        pipe.configureChannel(WEST, 1, false, true, false);
        pipe.configureChannel(WEST, 2, true, true, false);
        List<CompoundTag> plain = rule(h, pipe, 2);
        fill(h, pipe.channels(WEST).rule(1));
        List<CompoundTag> full = rule(h, pipe, 1);
        h.assertTrue(!full.equals(plain), "Setup: nothing was set on channel 2");
        h.assertTrue(rule(h, pipe, 0).equals(plain) && rule(h, pipe, 2).equals(plain),
                "Channel 2's settings show on channel 1 or 3");

        h.assertTrue(pipe.copyChannel(WEST, 1, 3, false), "Setup: channel 2 wasn't copied");
        h.assertTrue(rule(h, pipe, 3).equals(full), "The copied channel differs");
        pipe.channels(WEST).rule(3).applySetting(WEST, PipeDataBlockEntity.SETTING_BATCH, 1, PipeKind.ITEMS);
        pipe.channels(WEST).rule(3).setFilterEntry(WEST, 5, new ItemStack(Items.DIRT), false, PipeKind.ITEMS);
        h.assertTrue(rule(h, pipe, 1).equals(full), "Editing the copied channel changed the original");

        List<CompoundTag> third = rule(h, pipe, 3);
        PipeDataBlockEntity loaded = new PipeDataBlockEntity(pipe.getBlockPos(), pipe.getBlockState());
        SideTestKit.load(h, loaded, SideTestKit.save(h, pipe));
        PipeDataBlockEntity pasted = SideTestKit.pipe(h, PIPE.above(2), block, 1 << WEST.get3DDataValue());
        var registries = h.getLevel().registryAccess();
        pasted.pasteSide(WEST, false, pipe.copySide(WEST, false, registries), registries);
        for (PipeDataBlockEntity again : List.of(loaded, pasted)) {
            h.assertTrue(rule(h, again, 0).equals(plain) && rule(h, again, 1).equals(full)
                    && rule(h, again, 2).equals(plain) && rule(h, again, 3).equals(third),
                    "The channels differ after " + (again == loaded ? "loading" : "pasting"));
        }

        pipe.configureChannel(WEST, 1, false, true, true);
        pipe.configureChannel(WEST, 1, false, true, false);
        h.assertTrue(rule(h, pipe, 1).equals(plain), "A channel made again has the deleted one's settings");
        fill(h, pipe);
        pipe.configureChannel(WEST, 0, false, true, true);
        pipe.configureChannel(WEST, 0, false, true, false);
        h.assertTrue(rule(h, pipe, 0).equals(plain), "Channel 1 made again has its old settings");
        h.assertTrue(pasted.channels(WEST).rule(1) != null && rule(h, pasted, 1).equals(full),
                "Deleting a channel changed another pipe");
        emptyIsEmpty(h);
        h.succeed();
    }

    /** Pipes without numbers and filters really share the empty values, also after loading; one setting ends that. */
    @GameTest(template = EMPTY)
    public static void plainPipesShareEmptyValues(GameTestHelper h) {
        PipeDataBlockEntity pipe = SideTestKit.line(h);
        pipe.configureChannel(WEST, 1, true, true, false);
        PipeDataBlockEntity loaded = new PipeDataBlockEntity(pipe.getBlockPos(), pipe.getBlockState());
        SideTestKit.load(h, loaded, SideTestKit.save(h, pipe));
        Object none = values(null);
        h.assertTrue(values(pipe) == none && values(pipe.channels(WEST).rule(1)) == none, "A plain pipe has its own");
        h.assertTrue(values(loaded) == none && values(loaded.channels(WEST).rule(1)) == none,
                "A plain pipe has its own after loading");
        loaded.applySetting(WEST, PipeDataBlockEntity.SETTING_BATCH, 5, PipeKind.ITEMS);
        h.assertTrue(values(loaded) != none && values(loaded.channels(WEST).rule(1)) == none && values(pipe) == none,
                "A batch on one pipe");
        SideTestKit.load(h, loaded, SideTestKit.save(h, pipe));
        h.assertTrue(values(loaded) == none, "Loading a plain save keeps the old values");
        emptyIsEmpty(h);
        h.succeed();
    }

    /** Whatever is set first on a plain pipe, on its own, goes into that pipe's own values. */
    @GameTest(template = EMPTY)
    public static void everyFirstWriteIsItsOwn(GameTestHelper h) {
        PipeDataBlockEntity placed = SideTestKit.pipe(h, PIPE, ModBlocks.UNIVERSAL_PIPE.get(), 0);
        for (int setting = 0; setting <= PipeDataBlockEntity.SETTING_INTERVAL; setting++) {
            PipeDataBlockEntity fresh = new PipeDataBlockEntity(placed.getBlockPos(), placed.getBlockState());
            fresh.applySetting(WEST, setting, 1, PipeKind.ITEMS);
            h.assertTrue(fresh.getSetting(WEST, setting, PipeKind.ITEMS) == 1, "Setting " + setting + " wasn't stored");
            h.assertTrue(placed.getSetting(WEST, setting, PipeKind.ITEMS) == 0, "Setting " + setting + " shows on another "
                    + "pipe");
            emptyIsEmpty(h);
        }
        for (boolean insert : new boolean[]{false, true}) {
            PipeDataBlockEntity fresh = SideTestKit.pipe(h, insert ? PIPE.above(2) : PIPE.below(),
                    ModBlocks.ITEM_PIPE.get(), 0);
            fresh.setFilterEntry(WEST, 0, new ItemStack(Items.STONE), insert, PipeKind.ITEMS);
            h.assertTrue(fresh.hasFilterEntries(WEST, insert, PipeKind.ITEMS)
                    && !placed.hasFilterEntries(WEST, insert, PipeKind.ITEMS), "A filter isn't on its own pipe");
            emptyIsEmpty(h);
        }
        h.succeed();
    }

    /** Every setting on every side, for every resource the pipe carries, each with its own number. */
    private static void fill(GameTestHelper h, PipeDataBlockEntity pipe) {
        for (Direction side : Direction.values()) {
            for (int resource = 0; resource < PipeKind.RESOURCE_COUNT; resource++) {
                int number = 10 + side.get3DDataValue() * 4 + resource;
                pipe.applySetting(side, PipeDataBlockEntity.SETTING_BATCH, number, resource);
                pipe.applySetting(side, PipeDataBlockEntity.SETTING_KEEP, number + 100, resource);
                pipe.applySetting(side, PipeDataBlockEntity.SETTING_FILL, number + 200, resource);
                pipe.applySetting(side, PipeDataBlockEntity.SETTING_MAX_STOCK, number + 300, resource);
                pipe.applySetting(side, PipeDataBlockEntity.SETTING_INTERVAL, number + 400, resource);
                pipe.applySetting(side, PipeDataBlockEntity.SETTING_PRIORITY, 3, resource);
                for (int setting : new int[]{PipeDataBlockEntity.SETTING_REDSTONE,
                        PipeDataBlockEntity.SETTING_DISTRIBUTION, PipeDataBlockEntity.SETTING_SELF_FEED,
                        PipeDataBlockEntity.SETTING_FILTER_DENY, PipeDataBlockEntity.SETTING_INSERT_DENY,
                        PipeDataBlockEntity.SETTING_PULL_OFF, PipeDataBlockEntity.SETTING_INSERT_OFF,
                        PipeDataBlockEntity.SETTING_INSERT_REDSTONE}) {
                    pipe.applySetting(side, setting, 1, resource);
                }
            }
            var registries = h.getLevel().registryAccess();
            pipe.setFilterEntry(side, 0, new ItemStack(Items.STONE), false, PipeKind.ITEMS);
            pipe.setFilterEntry(side, 1, new ItemStack(Items.COAL), true, PipeKind.ITEMS);
            pipe.setFilterEntry(side, 0, FluidGhost.of(new FluidStack(Fluids.WATER, 1000), registries), false,
                    PipeKind.FLUIDS);
            pipe.setFilterEntry(side, 1, FluidGhost.of(new FluidStack(Fluids.LAVA, 1000), registries), true,
                    PipeKind.FLUIDS);
        }
    }

    /** All settings of all sides, in both directions. */
    private static List<CompoundTag> settings(GameTestHelper h, PipeDataBlockEntity pipe) {
        List<CompoundTag> all = new ArrayList<>();
        for (Direction side : Direction.values()) {
            all.add(pipe.copySide(side, false, h.getLevel().registryAccess()).copy());
            all.add(pipe.copySide(side, true, h.getLevel().registryAccess()).copy());
        }
        return all;
    }

    /** One channel's settings on the west side, in both directions, without the list of channels around it. */
    private static List<CompoundTag> rule(GameTestHelper h, PipeDataBlockEntity pipe, int index) {
        CompoundTag channel = pipe.copySide(WEST, false, h.getLevel().registryAccess()).getCompound("Channels")
                .getCompound(Integer.toString(index));
        h.assertTrue(channel.contains("Pull") && channel.contains("Insert"), "Setup: no channel " + (index + 1));
        return List.of(channel.getCompound("Pull").copy(), channel.getCompound("Insert").copy());
    }

    private static void isPlain(GameTestHelper h, PipeDataBlockEntity pipe, List<CompoundTag> plain, String which) {
        List<CompoundTag> now = settings(h, pipe);
        for (int i = 0; i < now.size(); i++) {
            h.assertTrue(now.get(i).equals(plain.get(i)), "Settings on a plain pipe, " + which + ": " + now.get(i));
        }
    }

    /** The values one pipe reads, or (null) the shared empty ones. */
    private static Object values(PipeDataBlockEntity pipe) {
        try {
            Field field = PipeDataBlockEntity.class.getDeclaredField(pipe == null ? "NONE" : "v");
            field.setAccessible(true);
            return field.get(pipe);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Nothing was ever written into the shared empty values. */
    private static void emptyIsEmpty(GameTestHelper h) {
        Object none = values(null);
        int arrays = 0;
        try {
            for (Field field : none.getClass().getDeclaredFields()) {
                field.setAccessible(true);
                if (field.get(none) instanceof int[] numbers) {
                    arrays++;
                    for (int number : numbers) {
                        h.assertTrue(number == 0, field.getName() + " of the shared empty values has a " + number);
                    }
                } else if (field.get(none) instanceof ItemFilter[] filters) {
                    arrays++;
                    for (ItemFilter filter : filters) {
                        h.assertTrue(filter == null, field.getName() + " of the shared empty values has a filter");
                    }
                }
            }
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
        h.assertTrue(arrays == 7, "Setup: " + arrays + " arrays checked");
    }
}
