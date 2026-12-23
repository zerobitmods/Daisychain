package com.daisychain.gametest;

import com.daisychain.Daisychain;
import com.daisychain.block.BasePipeBlock;
import com.daisychain.block.PipeDataBlockEntity;
import com.daisychain.block.PipeKind;
import com.daisychain.filter.ItemFilter;
import com.daisychain.filter.MatchMode;
import com.daisychain.menu.PullSideMenu;
import com.daisychain.net.SetFilterGhostPayload;
import com.daisychain.net.SetFilterMatchPayload;
import com.daisychain.net.SetFilterNumberPayload;
import com.daisychain.net.UpdatePullSettingPayload;
import com.daisychain.network.NetworkManager;
import com.daisychain.registry.ModBlocks;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.event.level.BlockEvent;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;

import static com.daisychain.gametest.SideTestKit.PIPE;
import static com.daisychain.gametest.SideTestKit.WEST;

/** Clicks and packets of an open settings screen, checked on the server. */
@GameTestHolder(Daisychain.MOD_ID)
@PrefixGameTestTemplate(false)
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

    /**
     * Claims are asked with a "block placed" event, which other mods see too: never for clicks that only move the
     * player's own items, and once a second at most for edits.
     */
    @GameTest(template = EMPTY, timeoutTicks = 60)
    public static void claimAskedOncePerSecond(GameTestHelper h) {
        PipeDataBlockEntity pipe = SideTestKit.line(h);
        var player = SideTestKit.clicker(h, false);
        PullSideMenu menu = SideTestKit.menu(player, pipe, WEST, false, PipeKind.ITEMS, 0);
        int[] asked = {0};
        MinecraftForge.EVENT_BUS.addListener(net.minecraftforge.eventbus.api.EventPriority.HIGHEST, false,
                BlockEvent.EntityPlaceEvent.class, event -> {
            if (event.getEntity() == player) {
                asked[0]++;
            }
        });
        menu.getSlot(OWN).set(new ItemStack(Items.STONE, 10));
        for (int i = 0; i < 10; i++) {
            menu.clicked(OWN, 0, ClickType.PICKUP, player);
        }
        menu.clicked(OWN, 1, ClickType.SWAP, player);
        h.assertTrue(asked[0] == 0, "Clicks in the player's own inventory asked the claim " + asked[0] + " times");
        menu.setCarried(new ItemStack(Items.STONE));
        menu.clicked(1, 0, ClickType.PICKUP, player);
        h.assertTrue(pipe.hasFilterEntries(WEST, false, PipeKind.ITEMS) && asked[0] == 1, "A filter click asked "
                + asked[0] + " times");
        for (int value = 1; value <= 10; value++) {
            batch(player, pipe, menu, value);
        }
        h.assertTrue(pipe.batch(WEST, PipeKind.ITEMS) == 10 && asked[0] == 1, "Ten edits at once: batch "
                + pipe.batch(WEST, PipeKind.ITEMS) + ", asked " + asked[0] + " times");
        TestClaims.refuse(pipe.getBlockPos());
        h.runAfterDelay(21, () -> {
            for (int i = 0; i < 2; i++) { // a refusal is never remembered
                batch(player, pipe, menu, 20);
            }
            TestClaims.allow(pipe.getBlockPos());
            int refused = asked[0] - 1;
            int kept = pipe.batch(WEST, PipeKind.ITEMS);
            batch(player, pipe, menu, 30);
            h.assertTrue(refused == 2 && kept == 10, "Refused edits: asked " + refused + " times, batch " + kept);
            h.assertTrue(pipe.batch(WEST, PipeKind.ITEMS) == 30, "Allowed again, but the edit did nothing");
            h.succeed();
        });
    }

    private static void batch(SideTestKit.Clicker player, PipeDataBlockEntity pipe, PullSideMenu menu, int value) {
        SideTestKit.send(player, new UpdatePullSettingPayload(pipe.getBlockPos(), (byte) WEST.get3DDataValue(),
                (byte) PipeDataBlockEntity.SETTING_BATCH, value, menu.settingTarget(), menu.containerId));
    }

    /** Every settings packet is ignored from a spectator, from 10 blocks away and for a screen that isn't open. */
    @GameTest(template = EMPTY)
    public static void menuPacketsCheckThePlayer(GameTestHelper h) {
        PipeDataBlockEntity pipe = SideTestKit.line(h);
        pipe.setFilterEntry(WEST, 0, SideTestKit.named(Items.STONE, "a stone"), false, PipeKind.ITEMS);
        var player = SideTestKit.clicker(h, false);
        PullSideMenu menu = SideTestKit.menu(player, pipe, WEST, false, PipeKind.ITEMS, 0);
        var before = SideTestKit.save(h, pipe);
        var at = pipe.getBlockPos();

        player.setPos(at.getX() + 10, at.getY(), at.getZ());
        sendAll(player, pipe, menu, menu.containerId);
        h.assertTrue(before.equals(SideTestKit.save(h, pipe)), "A packet from 10 blocks away changed the pipe");
        player.setPos(at.getX(), at.getY(), at.getZ());
        player.getAbilities().mayBuild = false;
        sendAll(player, pipe, menu, menu.containerId);
        h.assertTrue(before.equals(SideTestKit.save(h, pipe)), "A player who can't build changed the pipe");
        player.getAbilities().mayBuild = true;
        player.setGameMode(GameType.SPECTATOR);
        player.containerMenu = menu;
        sendAll(player, pipe, menu, menu.containerId);
        h.assertTrue(before.equals(SideTestKit.save(h, pipe)), "A spectator changed the pipe");
        player.setGameMode(GameType.SURVIVAL);
        player.containerMenu = menu;
        sendAll(player, pipe, menu, menu.containerId + 1);
        h.assertTrue(before.equals(SideTestKit.save(h, pipe)), "A packet for another screen changed the pipe");

        sendAll(player, pipe, menu, menu.containerId);
        h.assertTrue(pipe.batch(WEST, PipeKind.ITEMS) == 9
                && pipe.filterEntry(WEST, 1, false, PipeKind.ITEMS).is(Items.COAL)
                && SideTestKit.matchMode(pipe.filterEntry(WEST, 0, false, PipeKind.ITEMS)) == MatchMode.MOD
                && pipe.activeFilter(WEST, PipeKind.ITEMS).number(0, ItemFilter.BATCH) == 3, "An allowed packet was refused");
        h.succeed();
    }

    private static void sendAll(SideTestKit.Clicker player, PipeDataBlockEntity pipe, PullSideMenu menu, int container) {
        SideTestKit.send(player, new UpdatePullSettingPayload(pipe.getBlockPos(), (byte) WEST.get3DDataValue(),
                (byte) PipeDataBlockEntity.SETTING_BATCH, 9, menu.settingTarget(), container));
        SideTestKit.send(player, new SetFilterGhostPayload(container, (byte) 1, new ItemStack(Items.COAL)));
        SideTestKit.send(player, new SetFilterMatchPayload(container, (byte) 0, (byte) MatchMode.MOD.id(), ""));
        SideTestKit.send(player, new SetFilterNumberPayload(container, (byte) 0, (byte) ItemFilter.BATCH, 3));
    }

    /** "Add from block" reads the neighbor and asks its claim, so it runs once per tick at most. */
    @GameTest(template = EMPTY)
    public static void addFromBlockOncePerTick(GameTestHelper h) {
        PipeDataBlockEntity pipe = SideTestKit.line(h);
        SideTestKit.inventory(h, PIPE.west()).setItem(0, new ItemStack(Items.STONE, 1));
        var player = SideTestKit.clicker(h, false);
        var menu = SideTestKit.menu(player, pipe, WEST, false, PipeKind.ITEMS, 0);
        for (int i = 0; i < 10; i++) {
            menu.clickMenuButton(player, PullSideMenu.BUTTON_ADD_FROM_BLOCK);
        }
        int first = player.told.size();
        h.runAfterDelay(1, () -> {
            menu.clickMenuButton(player, PullSideMenu.BUTTON_ADD_FROM_BLOCK);
            h.assertTrue(first == 1 && player.told.size() == 2, first + " ran in one tick, "
                    + (player.told.size() - first) + " in the next");
            h.assertTrue(!pipe.filterEntry(WEST, 0, false, PipeKind.ITEMS).isEmpty(), "The stone wasn't added");
            h.succeed();
        });
    }

    /** Reopening the side settings screen on the same tick cannot bypass "Add from block"'s per-tick limit. */
    @GameTest(template = EMPTY)
    public static void addFromBlockRateLimitSurvivesMenuReopen(GameTestHelper h) {
        PipeDataBlockEntity pipe = SideTestKit.line(h);
        SideTestKit.inventory(h, PIPE.west()).setItem(0, new ItemStack(Items.STONE, 1));
        var player = SideTestKit.clicker(h, false);
        var first = SideTestKit.menu(player, pipe, WEST, false, PipeKind.ITEMS, 0);
        first.clickMenuButton(player, PullSideMenu.BUTTON_ADD_FROM_BLOCK);
        var second = SideTestKit.menu(player, pipe, WEST, false, PipeKind.ITEMS, 0);
        second.clickMenuButton(player, PullSideMenu.BUTTON_ADD_FROM_BLOCK);
        h.assertTrue(player.told.size() == 1, "Reopening the menu let Add from block run " + player.told.size()
                + " times in one tick");
        h.succeed();
    }

    /** Previously captured NBT tags must not change when the pipe is edited afterwards. */
    @GameTest(template = EMPTY)
    public static void savedSettingsDoNotAliasPipeArrays(GameTestHelper h) {
        PipeDataBlockEntity pipe = SideTestKit.line(h);
        pipe.applySetting(WEST, PipeDataBlockEntity.SETTING_BATCH, 8, PipeKind.ITEMS);
        pipe.applySetting(WEST, PipeDataBlockEntity.SETTING_REDSTONE, 1, PipeKind.ITEMS);
        var snapshot = SideTestKit.save(h, pipe);
        var copy = snapshot.copy();
        pipe.applySetting(WEST, PipeDataBlockEntity.SETTING_BATCH, 32, PipeKind.ITEMS);
        pipe.applySetting(WEST, PipeDataBlockEntity.SETTING_REDSTONE, 2, PipeKind.ITEMS);
        h.assertTrue(snapshot.equals(copy), "Editing the pipe mutated an already saved CompoundTag");
        h.succeed();
    }

    /** Switching an air-facing Pull side to Insert-only via Channels keeps the side openable instead of bricking it. */
    @GameTest(template = EMPTY)
    public static void airPullChannelSwitchedToInsertStaysOpen(GameTestHelper h) {
        PipeDataBlockEntity pipe = SideTestKit.line(h);
        h.setBlock(PIPE.west(), net.minecraft.world.level.block.Blocks.AIR);
        var player = SideTestKit.clicker(h, false);
        var menu = SideTestKit.menu(player, pipe, WEST, false, PipeKind.ITEMS, 0);
        menu.clickMenuButton(player, PullSideMenu.BUTTON_VIEW_ADVANCED);
        menu.clickMenuButton(player, PullSideMenu.MODE);
        var at = pipe.getBlockPos();
        var state = h.getLevel().getBlockState(at);
        h.assertTrue(menu.stillValid(player), "Switching an air-facing pull channel to Insert closed the menu");
        h.assertTrue(com.daisychain.block.BasePipeBlock.hasEditableChannels(h.getLevel(), at, state, WEST),
                "The air-facing Insert channel cannot be reopened");
        h.succeed();
    }
}
