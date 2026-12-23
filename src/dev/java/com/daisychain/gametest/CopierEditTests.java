package com.daisychain.gametest;

import com.daisychain.Daisychain;
import com.daisychain.block.PipeDataBlockEntity;
import com.daisychain.block.PipeKind;
import com.daisychain.item.CopiedSettings;
import com.daisychain.item.CopierSessions;
import com.daisychain.item.SettingsCopierItem;
import com.daisychain.net.UndoPastePayload;
import com.daisychain.registry.ModBlocks;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

import static com.daisychain.gametest.SideTestKit.PIPE;
import static com.daisychain.gametest.SideTestKit.WEST;

/** The Settings Copier with numbered channels: undo, and copies that hold a lot. */
@GameTestHolder(Daisychain.MOD_ID)
@PrefixGameTestTemplate(false)
public final class CopierEditTests {
    private static final String EMPTY = "empty";

    private CopierEditTests() {
    }

    private static CopiedSettings copyOf(GameTestHelper h, PipeDataBlockEntity pipe, Direction side, Block block) {
        return new CopiedSettings(false, BuiltInRegistries.BLOCK.getKey(block).toString(),
                pipe.copySide(side, false, h.getLevel().registryAccess()));
    }

    /**
     * An Extract side keeps the Insert settings it had before, for when it is switched back. Pasting channels writes both
     * directions; undo must bring both back, also after undo, redo, undo.
     */
    @GameTest(template = EMPTY)
    public static void undoChannelPasteKeepsOtherDirection(GameTestHelper h) {
        PipeDataBlockEntity from = SideTestKit.pipe(h, new BlockPos(6, 1, 2), ModBlocks.ITEM_PIPE.get(),
                1 << WEST.get3DDataValue());
        from.configureChannel(WEST, 1, true, true, false);
        from.setFilterEntry(WEST, 0, new ItemStack(Items.STONE), true, PipeKind.ITEMS);
        PipeDataBlockEntity pipe = SideTestKit.line(h);
        pipe.setFilterEntry(WEST, 0, new ItemStack(Items.DIRT), true, PipeKind.ITEMS);
        pipe.applySetting(WEST, PipeDataBlockEntity.SETTING_PRIORITY, 5, PipeKind.ITEMS);
        pipe.setFilterEntry(WEST, 0, new ItemStack(Items.COAL), false, PipeKind.ITEMS);

        var player = SideTestKit.clicker(h, true);
        ItemStack copier = SideTestKit.copier(copyOf(h, from, WEST, ModBlocks.ITEM_PIPE.get()));
        SideTestKit.useCopier(h, player, copier, PIPE, WEST);
        SideTestKit.useCopier(h, player, copier, PIPE, WEST);
        h.assertTrue(pipe.channels(WEST) != null, "Setup: the channels weren't pasted; told: " + player.told);
        SettingsCopierItem.undo(player, 0);
        checkUndone(h, pipe, "undo");
        SettingsCopierItem.redo(player);
        h.assertTrue(pipe.channels(WEST) != null, "Redo didn't paste the channels again");
        SettingsCopierItem.undo(player, 0);
        CopierSessions.remove(player.getUUID());
        checkUndone(h, pipe, "undo, redo, undo");
        h.succeed();
    }

    private static void checkUndone(GameTestHelper h, PipeDataBlockEntity pipe, String after) {
        h.assertTrue(pipe.channels(WEST) == null && pipe.filterEntry(WEST, 0, false, PipeKind.ITEMS).is(Items.COAL),
                "The Extract settings aren't back after " + after);
        h.assertTrue(pipe.filterEntry(WEST, 0, true, PipeKind.ITEMS).is(Items.DIRT) && pipe.priority(WEST) == 5,
                "The side's own Insert settings are gone after " + after + ": filter "
                        + pipe.filterEntry(WEST, 0, true, PipeKind.ITEMS) + ", priority " + pipe.priority(WEST));
    }

    /**
     * Eight channels with every filter slot full of items with long names: more than an item may hold (clients drop the
     * connection above 2 MB). The copier says so and keeps what it had.
     */
    @GameTest(template = EMPTY, timeoutTicks = 200)
    public static void copierRefusesHugeCopy(GameTestHelper h) {
        PipeDataBlockEntity pipe = SideTestKit.line(h);
        var items = BuiltInRegistries.ITEM.iterator();
        ItemStack[] named = new ItemStack[54];
        for (int i = 0; i < named.length; ) {
            Item item = items.next();
            if (item != Items.AIR) {
                named[i++] = SideTestKit.named(item, "x".repeat(150));
            }
        }
        for (int channel = 0; channel < 8; channel++) {
            pipe.configureChannel(WEST, channel, false, true, false);
            PipeDataBlockEntity rule = pipe.channels(WEST) == null ? pipe : pipe.channels(WEST).rule(channel);
            for (int i = 0; i < named.length; i++) {
                rule.setFilterEntry(WEST, i, named[i], false, PipeKind.ITEMS);
                rule.setFilterEntry(WEST, i, named[i], true, PipeKind.ITEMS);
            }
        }
        CopiedSettings earlier = new CopiedSettings(false, "daisychain:item_pipe", new CompoundTag());
        ItemStack copier = SideTestKit.copier(earlier);
        var player = SideTestKit.clicker(h, false);
        SideTestKit.useCopier(h, player, copier, PIPE, WEST);
        CopierSessions.remove(player.getUUID());
        int size = SideTestKit.held(copier).settings().sizeInBytes();
        h.assertTrue(size < 512 * 1024, "The copier holds " + size + " bytes");
        h.assertTrue(earlier.equals(SideTestKit.held(copier)) && player.wasTold("message.daisychain.copier.too_big"),
                "Told: " + player.told);
        // The biggest ordinary copy still fits: eight channels, each with a full filter of plain items.
        for (int channel = 0; channel < 8; channel++) {
            PipeDataBlockEntity rule = pipe.channels(WEST).rule(channel);
            rule.clearFilter(WEST, true, PipeKind.ITEMS);
            for (int i = 0; i < named.length; i++) {
                rule.setFilterEntry(WEST, i, new ItemStack(named[i].getItem()), false, PipeKind.ITEMS);
            }
        }
        SideTestKit.useCopier(h, player, copier, PIPE, WEST);
        CopierSessions.remove(player.getUUID());
        h.assertTrue(!earlier.equals(SideTestKit.held(copier)), "Eight channels of plain filters were refused");
        h.succeed();
    }

    /** Six pull sides on one network; a paste onto all of them. */
    private static SideTestKit.Clicker pasteOnNetwork(GameTestHelper h, CompoundTag settings) {
        for (int x = 1; x <= 6; x++) {
            h.setBlock(new BlockPos(x, 1, 1), Blocks.BARREL.defaultBlockState());
            SideTestKit.pipe(h, new BlockPos(x, 1, 2), ModBlocks.ITEM_PIPE.get(), 1 << Direction.NORTH.get3DDataValue());
        }
        var player = SideTestKit.clicker(h, true);
        ItemStack copier = SideTestKit.copier(new CopiedSettings(false, "daisychain:item_pipe", settings));
        SideTestKit.useCopier(h, player, copier, PIPE, null);
        SideTestKit.useCopier(h, player, copier, PIPE, null);
        return player;
    }

    /** One paste onto many sides remembers one copy of the settings for undo and redo, not one per side. */
    @GameTest(template = EMPTY)
    public static void networkPasteRemembersOneCopy(GameTestHelper h) {
        CompoundTag settings = new CompoundTag();
        settings.putByte("Distribution", (byte) 1);
        var player = pasteOnNetwork(h, settings);
        var session = CopierSessions.of(player.getUUID());
        oneCopy(h, session.find(0), "the paste");
        var order = positions(session.find(0));
        SettingsCopierItem.undo(player, 0);
        oneCopy(h, session.peekRedo(), "undo");
        h.assertTrue(positions(session.peekRedo()).equals(order), "Undo changed the order of the sides");
        SettingsCopierItem.redo(player);
        oneCopy(h, session.find(0), "redo");
        h.assertTrue(positions(session.find(0)).equals(order), "Redo changed the order of the sides");
        h.assertTrue(SideTestKit.data(h, PIPE).distribution(Direction.NORTH).ordinal() == 1, "Redo changed nothing");
        CopierSessions.remove(player.getUUID());
        h.succeed();
    }

    private static void oneCopy(GameTestHelper h, CopierSessions.Batch batch, String after) {
        h.assertTrue(batch != null && batch.changes.size() == 6, "Remembered after " + after + ": "
                + (batch == null ? 0 : batch.changes.size()) + " sides (should be 6)");
        for (var change : batch.changes) {
            h.assertTrue(change.before() == batch.changes.get(0).before() && change.after() == batch.changes.get(0).after(),
                    "Each side keeps its own copy of the same settings after " + after);
        }
    }

    /** Redo hands out upgrades in this order, so undo and redo must keep it. */
    private static java.util.List<BlockPos> positions(CopierSessions.Batch batch) {
        return batch.changes.stream().map(CopierSessions.SideChange::pos).toList();
    }

    /** A copy so big that this many pipes would hold over 64 MB of it is refused, with the number that would fit. */
    @GameTest(template = EMPTY)
    public static void networkPasteHasSizeLimit(GameTestHelper h) {
        CompoundTag settings = new CompoundTag();
        settings.putByte("Distribution", (byte) 1);
        settings.putByteArray("Junk", new byte[20 * 1024 * 1024]);
        var player = pasteOnNetwork(h, settings);
        CopierSessions.remove(player.getUUID());
        h.assertTrue(player.wasTold("message.daisychain.copier.network_too_many"), "Told: " + player.told);
        h.assertTrue(SideTestKit.data(h, PIPE).distribution(Direction.NORTH).ordinal() == 0, "It was pasted anyway");
        h.succeed();
    }

    /** The undo key: one press counts per tick, so a modified client can't queue hundreds of big undos in one. */
    @GameTest(template = EMPTY)
    public static void undoKeyOncePerTick(GameTestHelper h) {
        PipeDataBlockEntity pipe = SideTestKit.line(h);
        var player = SideTestKit.clicker(h, true);
        var session = CopierSessions.of(player.getUUID());
        for (byte mode = 1; mode <= 2; mode++) {
            CompoundTag settings = new CompoundTag();
            settings.putByte("Distribution", mode);
            ItemStack copier = SideTestKit.copier(new CopiedSettings(false, "daisychain:item_pipe", settings));
            session.reset();
            SideTestKit.useCopier(h, player, copier, PIPE, WEST);
            SideTestKit.useCopier(h, player, copier, PIPE, WEST);
        }
        h.assertTrue(pipe.distribution(WEST).ordinal() == 2, "Setup: not pasted twice; told: " + player.told);
        SideTestKit.send(player, UndoPastePayload.UNDO);
        SideTestKit.send(player, UndoPastePayload.UNDO);
        int sameTick = pipe.distribution(WEST).ordinal();
        h.runAfterDelay(1, () -> {
            SideTestKit.send(player, UndoPastePayload.UNDO);
            CopierSessions.remove(player.getUUID());
            h.assertTrue(sameTick == 1, "Two undos ran in one tick");
            h.assertTrue(pipe.distribution(WEST).ordinal() == 0, "The next press did nothing");
            h.succeed();
        });
    }

    /** A few clicks per tick count (a lag spike delivers several at once), not hundreds from a modified client. */
    @GameTest(template = EMPTY)
    public static void copierClicksPerTickAreLimited(GameTestHelper h) {
        SideTestKit.line(h);
        var network = SideTestKit.clicker(h, true);
        var side = SideTestKit.clicker(h, false);
        ItemStack copier = SideTestKit.copier(new CopiedSettings(false, "daisychain:item_pipe", new CompoundTag()));
        for (int i = 0; i < 20; i++) {
            SideTestKit.useCopier(h, network, copier, PIPE, null);
            SideTestKit.useCopier(h, side, copier, PIPE, WEST);
        }
        int networkClicks = network.told.size(), sideClicks = side.told.size();
        h.runAfterDelay(2, () -> {
            SideTestKit.useCopier(h, network, copier, PIPE, null);
            SideTestKit.useCopier(h, side, copier, PIPE, WEST);
            CopierSessions.remove(network.getUUID());
            CopierSessions.remove(side.getUUID());
            h.assertTrue(networkClicks == 3 && sideClicks == 6, networkClicks + " network and " + sideClicks
                    + " side clicks ran in one tick");
            h.assertTrue(network.told.size() == 4 && side.told.size() == 7, "Clicks don't work again two ticks later");
            h.succeed();
        });
    }

    /** Big settings pasted back and forth on one side: what undo remembers has a limit in bytes too. */
    @GameTest(template = EMPTY)
    public static void undoHistoryHasASizeLimit(GameTestHelper h) {
        CompoundTag[] copies = new CompoundTag[3];
        for (int i = 0; i < 3; i++) {
            copies[i] = new CompoundTag();
            copies[i].putByteArray("Settings", new byte[300 * 1024 + i]);
        }
        var session = new CopierSessions.Session();
        for (int i = 0; i < 400; i++) {
            session.record(new CopierSessions.SideChange(BlockPos.ZERO, WEST, false, copies[i % 3].copy(), 0,
                    copies[(i + 1) % 3].copy(), null), h.getLevel().dimension(), "daisychain:item_pipe", 1024);
        }
        java.util.Set<CompoundTag> held = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        for (int id = 1; id <= 400; id++) {
            var batch = session.find(id);
            if (batch != null) {
                for (var change : batch.changes) {
                    held.add(change.before());
                    held.add(change.after());
                }
            }
        }
        long bytes = held.size() * 300L * 1024;
        h.assertTrue(bytes <= 80L * 1024 * 1024, "One player's undo history holds " + (bytes >> 20) + " MB");
        h.assertTrue(session.find(0) != null && !session.find(0).changes.isEmpty(), "The newest paste can't be undone");
        h.succeed();
    }

    /** /daisychain undo and redo share the keybind's per-tick rate limit so alternating commands cannot bypass it. */
    @GameTest(template = EMPTY)
    public static void undoCommandSharesKeyRateLimit(GameTestHelper h) {
        PipeDataBlockEntity pipe = SideTestKit.line(h);
        var player = SideTestKit.clicker(h, true);
        var copy = pipe.copySide(WEST, false, h.getLevel().registryAccess());
        pipe.applySetting(WEST, PipeDataBlockEntity.SETTING_BATCH, 16, PipeKind.ITEMS);
        var after = pipe.copySide(WEST, false, h.getLevel().registryAccess());
        CopierSessions.of(player).record(new CopierSessions.SideChange(pipe.getBlockPos(), WEST, false, copy, 0,
                after, null), h.getLevel().dimension(), "daisychain:item_pipe", 1024);
        com.daisychain.item.SettingsCopierItem.undoByPlayer(player, 0);
        h.assertTrue(pipe.batch(WEST, PipeKind.ITEMS) == 0, "undoByPlayer did not undo the paste");
        com.daisychain.item.SettingsCopierItem.redoByPlayer(player);
        CopierSessions.remove(player.getUUID());
        h.assertTrue(pipe.batch(WEST, PipeKind.ITEMS) == 0, "redoByPlayer ran on the same tick as undoByPlayer");
        h.succeed();
    }
}
