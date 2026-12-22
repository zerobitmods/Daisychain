package com.daisychain.gametest;

import com.daisychain.Daisychain;
import com.daisychain.block.Distribution;
import com.daisychain.block.BasePipeBlock;
import com.daisychain.block.PipeDataBlockEntity;
import com.daisychain.block.PipeKind;
import com.daisychain.block.SideState;
import com.daisychain.network.NetworkManager;
import com.daisychain.network.NetworkTestAccess;
import com.daisychain.network.PipeNetwork;
import com.daisychain.menu.PullSideMenu;
import com.daisychain.net.PipeAccess;
import com.daisychain.registry.ModBlocks;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.GameType;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.level.BlockEvent;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.transfer.energy.EnergyHandler;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.neoforged.neoforge.transfer.ResourceHandler;
import net.neoforged.neoforge.transfer.item.ItemResource;
import org.slf4j.Logger;
import com.mojang.logging.LogUtils;

import javax.annotation.Nullable;

/**
 * Steps 117+ (zerobit, 2026-11-13): tests for the review leftovers (R13 second half, R12, R10) and the energy split.
 * Same rules as DaisychainGameTests: each test builds its own setup in the empty 9x4x5 space; y 1 is the floor row.
 */
public final class ReviewLeftoverTests {
    private static final String EMPTY = "empty";
    private static final BlockPos A = new BlockPos(1, 1, 2);

    private ReviewLeftoverTests() {
    }

    // ---------------------------------------------------------------- step 117 (review R13, second half)

    /**
     * Chest A -> pipes x 2..4 -> chest B (east end). Chest C sits north of the first pipe, so Nearest sends there
     * first. Raising B's insert priority must switch the items to B without rebuilding the network (same object).
     */
    @GameTest(template = EMPTY, timeoutTicks = 200)
    public static void insertPriorityUpdatesInPlace(GameTestHelper helper) {
        BlockPos b = A.east(4);
        BlockPos c = A.east().north();
        BlockPos last = A.east(3);
        chest(helper, A, new ItemStack(Items.COBBLESTONE, 64), new ItemStack(Items.DIRT, 64),
                new ItemStack(Items.SAND, 64));
        chest(helper, b);
        chest(helper, c);
        for (int i = 1; i <= 3; i++) {
            helper.setBlock(A.east(i), ModBlocks.ITEM_PIPE.get().defaultBlockState());
        }
        for (int i = 1; i <= 3; i++) {
            BasePipeBlock.refreshArms(helper.getLevel(), helper.absolutePos(A.east(i)));
        }
        BasePipeBlock.setPullSidesForTest(helper.getLevel(), helper.absolutePos(A.east()), 1 << Direction.WEST.get3DDataValue());
        data(helper, A.east()).setUpgradeLevel(Direction.WEST, 1); // iron: 16 every 10 ticks
        BasePipeBlock.ensureData(helper.getLevel(), helper.absolutePos(last)); // B's insert side gets settings storage
        PipeNetwork[] before = new PipeNetwork[1];
        int[] cBefore = new int[1];
        helper.runAfterDelay(40, () -> {
            helper.assertTrue(count(helper, c) > 0, "Nearest chest C got nothing before the change");
            helper.assertTrue(count(helper, b) == 0, "Far chest B got " + count(helper, b) + " before the change");
            before[0] = network(helper, last);
            cBefore[0] = count(helper, c);
            data(helper, last).applySetting(Direction.EAST, PipeDataBlockEntity.SETTING_PRIORITY, 5, PipeKind.ITEMS);
        });
        helper.runAfterDelay(90, () -> {
            helper.assertTrue(network(helper, last) == before[0], "The priority change rebuilt the network");
            helper.assertTrue(count(helper, b) > 0, "Chest B (priority 5) got nothing after the change");
            helper.assertTrue(count(helper, c) <= cBefore[0] + 16,
                    "Chest C kept filling: " + cBefore[0] + " -> " + count(helper, c));
            int total = count(helper, A) + count(helper, b) + count(helper, c);
            helper.assertTrue(total == 192, "Chests hold " + total + " items (should be 192)");
            helper.succeed();
        });
    }

    // ---------------------------------------------------------------- step P45

    /**
     * Chest A -> pipes x 1..3 -> chest B. The middle pipe has settings (a cover) and is removed with no neighbor or
     * shape updates (flags 2 | 16, as another mod or /setblock strict can do). 26.1 runs no removal hook for that, so
     * the network kept routing across the gap. The pipe's settings going away now drops the network: B stops filling.
     */
    @GameTest(template = EMPTY, timeoutTicks = 200)
    public static void silentlyRemovedPipeWithSettingsSplitsNetwork(GameTestHelper helper) {
        BlockPos b = A.east(4);
        BlockPos middle = A.east(2);
        chest(helper, A, new ItemStack(Items.COBBLESTONE, 64), new ItemStack(Items.DIRT, 64));
        chest(helper, b);
        for (int i = 1; i <= 3; i++) {
            helper.setBlock(A.east(i), ModBlocks.ITEM_PIPE.get().defaultBlockState());
        }
        for (int i = 1; i <= 3; i++) {
            BasePipeBlock.refreshArms(helper.getLevel(), helper.absolutePos(A.east(i)));
        }
        BasePipeBlock.setPullSidesForTest(helper.getLevel(), helper.absolutePos(A.east()), 1 << Direction.WEST.get3DDataValue());
        BasePipeBlock.ensureData(helper.getLevel(), helper.absolutePos(middle));
        data(helper, middle).setCover(Blocks.STONE.defaultBlockState());
        int[] bBefore = new int[1];
        helper.runAfterDelay(40, () -> {
            helper.assertTrue(count(helper, b) > 0, "Setup: chest B got nothing before the removal");
            helper.getLevel().setBlock(helper.absolutePos(middle), Blocks.AIR.defaultBlockState(),
                    Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
            bBefore[0] = count(helper, b);
        });
        helper.runAfterDelay(120, () -> {
            helper.assertBlockPresent(Blocks.AIR, middle);
            helper.assertTrue(count(helper, b) == bBefore[0],
                    "Chest B kept filling across the removed pipe: " + bBefore[0] + " -> " + count(helper, b));
            helper.succeed();
        });
    }

    /**
     * Step P50 (guard): the same, but the middle pipe is plain (no settings, no block entity), so nothing tells the
     * network. It may keep moving across the gap until its next rebuild (the known 26.1 limit); no item may be lost or
     * made: the two chests always hold 128 together.
     */
    @GameTest(template = EMPTY, timeoutTicks = 200)
    public static void silentlyRemovedPlainPipeLosesNothing(GameTestHelper helper) {
        BlockPos b = A.east(4);
        BlockPos middle = A.east(2);
        chest(helper, A, new ItemStack(Items.COBBLESTONE, 64), new ItemStack(Items.DIRT, 64));
        chest(helper, b);
        for (int i = 1; i <= 3; i++) {
            helper.setBlock(A.east(i), ModBlocks.ITEM_PIPE.get().defaultBlockState());
        }
        for (int i = 1; i <= 3; i++) {
            BasePipeBlock.refreshArms(helper.getLevel(), helper.absolutePos(A.east(i)));
        }
        BasePipeBlock.setPullSidesForTest(helper.getLevel(), helper.absolutePos(A.east()), 1 << Direction.WEST.get3DDataValue());
        helper.runAfterDelay(40, () -> {
            helper.assertTrue(count(helper, b) > 0, "Setup: chest B got nothing before the removal");
            helper.assertTrue(helper.getLevel().getBlockEntity(helper.absolutePos(middle)) == null,
                    "Setup: the middle pipe has a block entity");
            helper.getLevel().setBlock(helper.absolutePos(middle), Blocks.AIR.defaultBlockState(),
                    Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
        });
        helper.runAfterDelay(120, () -> {
            int total = count(helper, A) + count(helper, b);
            helper.assertTrue(total == 128, "Chests hold " + total + " items (should be 128)");
            helper.succeed();
        });
    }

    // ---------------------------------------------------------------- step 118 (review R12)

    /**
     * A player places a pipe where a neighbor pipe's pull side points, and a protection mod cancels the place event:
     * the neighbor keeps its pull side and its upgrade, and nothing drops.
     */
    @GameTest(template = EMPTY, timeoutTicks = 40)
    public static void cancelledPlacementLeavesNeighbor(GameTestHelper helper) {
        placeNextToPullSide(helper, true, false);
    }

    /** The same placement, not cancelled: the neighbor stops pulling from the new pipe and its upgrade drops. */
    @GameTest(template = EMPTY, timeoutTicks = 40)
    public static void placementTakesNeighborPull(GameTestHelper helper) {
        placeNextToPullSide(helper, false, false);
    }

    // ---------------------------------------------------------------- step 124

    /** /setblock (no player, no place event) where a pull side points: the neighbor stops pulling, one upgrade drops. */
    @GameTest(template = EMPTY, timeoutTicks = 40)
    public static void commandPlacementTakesNeighborPull(GameTestHelper helper) {
        BlockPos pipe = new BlockPos(2, 1, 2);
        BlockPos spot = pipe.east();
        helper.setBlock(pipe, ModBlocks.ITEM_PIPE.get().defaultBlockState());
        BasePipeBlock.setPullSidesForTest(helper.getLevel(), helper.absolutePos(pipe), 1 << Direction.EAST.get3DDataValue());
        data(helper, pipe).setUpgradeLevel(Direction.EAST, 2);
        helper.assertTrue(pullsEast(helper, pipe), "Setup: the pipe doesn't pull east");
        setBlockLikeCommand(helper, spot);
        helper.runAfterDelay(2, () -> {
            int upgrade = helper.getLevel().getBlockEntity(helper.absolutePos(pipe)) instanceof PipeDataBlockEntity d
                    ? d.upgradeLevel(Direction.EAST) : 0;
            int dropped = itemsOnGround(helper);
            helper.assertBlockPresent(ModBlocks.ITEM_PIPE.get(), spot);
            helper.assertTrue(!pullsEast(helper, pipe), "The neighbor still pulls from the /setblock pipe");
            helper.assertTrue(upgrade == 0, "The neighbor kept upgrade " + upgrade);
            helper.assertTrue(dropped == 1, dropped + " items dropped (should be the 1 upgrade)");
            helper.succeed();
        });
    }

    /** A pipe put down without a player (a pasted build) keeps a neighbor's Off link toward it. */
    @GameTest(template = EMPTY, timeoutTicks = 40)
    public static void commandPlacementKeepsOffLink(GameTestHelper helper) {
        BlockPos pipe = new BlockPos(2, 1, 2);
        BlockPos spot = pipe.east();
        int east = 1 << Direction.EAST.get3DDataValue();
        helper.setBlock(pipe, ModBlocks.ITEM_PIPE.get().defaultBlockState());
        BasePipeBlock.setPullSidesForTest(helper.getLevel(), helper.absolutePos(pipe), east); // creates the block entity
        data(helper, pipe).setMasks(0, east);
        BasePipeBlock.setPullSidesForTest(helper.getLevel(), helper.absolutePos(pipe), 0); // recompute arms: east is Off
        setBlockLikeCommand(helper, spot);
        helper.runAfterDelay(2, () -> {
            boolean off = helper.getLevel().getBlockEntity(helper.absolutePos(pipe)) instanceof PipeDataBlockEntity d
                    && d.isDisconnected(Direction.EAST);
            SideState side = helper.getBlockState(pipe).getValue(BasePipeBlock.propertyFor(Direction.EAST));
            helper.assertTrue(off, "The /setblock pipe cleared the neighbor's Off mark");
            helper.assertTrue(side != SideState.CONNECTED, "The Off side connected to the /setblock pipe");
            helper.assertTrue(itemsOnGround(helper) == 0, "Something dropped");
            helper.succeed();
        });
    }

    /**
     * What /setblock does: set with flag 2 (clients only), then a neighbor update. 26.1: also flag 256 (no block entity
     * side effects), then ServerLevel.updateNeighboursOnBlockSet, as SetBlockCommand does.
     */
    private static void setBlockLikeCommand(GameTestHelper helper, BlockPos relative) {
        BlockPos at = helper.absolutePos(relative);
        net.minecraft.world.level.block.state.BlockState old = helper.getLevel().getBlockState(at);
        helper.getLevel().setBlock(at, ModBlocks.ITEM_PIPE.get().defaultBlockState(),
                Block.UPDATE_CLIENTS | Block.UPDATE_SKIP_BLOCK_ENTITY_SIDEEFFECTS);
        helper.getLevel().updateNeighboursOnBlockSet(at, old);
    }

    @Nullable
    private static BlockPos cancelPlaceAt;
    private static boolean listening;

    private static void onPlaceEvent(BlockEvent.EntityPlaceEvent event) {
        if (cancelPlaceAt != null && event.getPos().equals(cancelPlaceAt)) {
            event.setCanceled(true);
        }
    }

    private static void listenForClaims() {
        if (!listening) {
            listening = true;
            NeoForge.EVENT_BUS.addListener(ReviewLeftoverTests::onPlaceEvent);
        }
    }

    @GameTest(template = EMPTY, timeoutTicks = 40, batch = "permissions")
    public static void protectNeighborUpgrade(GameTestHelper helper) {
        placeNextToPullSide(helper, false, true);
    }

    @GameTest(template = EMPTY, timeoutTicks = 40, batch = "permissions")
    public static void protectBothLinkEnds(GameTestHelper helper) {
        listenForClaims();
        var level = helper.getLevel();
        var left = new BlockPos(2, 1, 2);
        helper.setBlock(left, ModBlocks.ITEM_PIPE.get().defaultBlockState());
        helper.setBlock(left.east(), ModBlocks.ITEM_PIPE.get().defaultBlockState());
        var at = helper.absolutePos(left);
        var pipe = (BasePipeBlock) level.getBlockState(at).getBlock();
        Player player = helper.makeMockPlayer(GameType.SURVIVAL);
        player.getAbilities().mayBuild = true;
        cancelPlaceAt = at.east();
        try {
            pipe.setSideModeFromScreen(level, at, Direction.EAST, player, BasePipeBlock.MODE_DISCONNECTED);
        } finally {
            cancelPlaceAt = null;
        }
        helper.assertTrue(BasePipeBlock.offMask(level, at, level.getBlockState(at)) == 0
                && BasePipeBlock.offMask(level, at.east(), level.getBlockState(at.east())) == 0,
                "A denied edit disconnected at least one end");
        pipe.setSideModeFromScreen(level, at, Direction.EAST, player, BasePipeBlock.MODE_DISCONNECTED);
        helper.assertTrue(BasePipeBlock.offMask(level, at, level.getBlockState(at)) != 0
                && BasePipeBlock.offMask(level, at.east(), level.getBlockState(at.east())) != 0,
                "An allowed edit must still update both ends");
        helper.succeed();
    }

    @GameTest(template = EMPTY, timeoutTicks = 40, batch = "permissions")
    public static void revokePipeAccess(GameTestHelper helper) {
        listenForClaims();
        var level = helper.getLevel();
        var pos = new BlockPos(2, 1, 2);
        helper.setBlock(pos, ModBlocks.ITEM_PIPE.get().defaultBlockState());
        var at = helper.absolutePos(pos);
        var player = net.neoforged.neoforge.common.util.FakePlayerFactory.get(level,
                new com.mojang.authlib.GameProfile(java.util.UUID.randomUUID(), "daisychain_test"));
        player.getAbilities().mayBuild = true;
        try {
            PipeAccess.grant(player, at);
            helper.assertTrue(PipeAccess.allowed(player, level, at), "Initial grant rejected");
            cancelPlaceAt = at;
            helper.assertTrue(!PipeAccess.allowed(player, level, at), "A revoked claim still accepted the old grant");
            cancelPlaceAt = null;
            helper.assertTrue(PipeAccess.allowed(player, level, at),
                    "The open screen stays dead after the claim gave in");
            helper.setBlock(pos, Blocks.AIR.defaultBlockState());
            helper.setBlock(pos, ModBlocks.ITEM_PIPE.get().defaultBlockState());
            helper.assertTrue(!PipeAccess.allowed(player, level, at), "A replacement inherited the old grant");
        } finally {
            cancelPlaceAt = null;
            PipeAccess.remove(player.getUUID());
        }
        helper.succeed();
    }

    @GameTest(template = EMPTY, timeoutTicks = 40, batch = "permissions")
    public static void protectOpenMenu(GameTestHelper helper) throws ReflectiveOperationException {
        listenForClaims();
        var level = helper.getLevel();
        var pos = new BlockPos(2, 1, 2);
        helper.setBlock(pos, ModBlocks.ITEM_PIPE.get().defaultBlockState());
        var at = helper.absolutePos(pos);
        BasePipeBlock.setPullSidesForTest(level, at, 1 << Direction.WEST.get3DDataValue());
        var data = data(helper, pos);
        data.setFilterEntry(Direction.WEST, 0, new ItemStack(Items.STONE), false, PipeKind.ITEMS);
        Player player = helper.makeMockPlayer(GameType.SURVIVAL);
        player.getAbilities().mayBuild = true;
        player.setPos(at.getX(), at.getY(), at.getZ());
        // Open a server menu without needing a connected client.
        var ctor = PullSideMenu.class.getDeclaredConstructor(int.class, net.minecraft.world.entity.player.Inventory.class,
                BlockPos.class, Direction.class, boolean.class, PipeKind.class, int.class, PipeDataBlockEntity.class, int.class);
        ctor.setAccessible(true);
        var menu = ctor.newInstance(1, player.getInventory(), at, Direction.WEST, false, data.kind(), PipeKind.ITEMS, data, 0);
        helper.assertTrue(menu.stillValid(player), "Menu did not start valid");
        cancelPlaceAt = at;
        try {
            helper.assertTrue(!menu.clickMenuButton(player, PullSideMenu.BUTTON_CLEAR_FILTER)
                    && data.hasFilterEntries(Direction.WEST, false, PipeKind.ITEMS), "Denied menu edit cleared the filter");
        } finally {
            cancelPlaceAt = null;
        }
        helper.assertTrue(menu.clickMenuButton(player, PullSideMenu.BUTTON_CLEAR_FILTER)
                && !data.hasFilterEntries(Direction.WEST, false, PipeKind.ITEMS), "Allowed menu edit failed");
        helper.succeed();
    }

    /**
     * Step P67: a pipe-screen grant doesn't run out while the screen sits open. The review copy expired it after five
     * minutes of game time, and the side settings' edits didn't renew it, so the "Pipe sides" screen went dead.
     */
    @GameTest(template = EMPTY, timeoutTicks = 40, batch = "permissions")
    public static void pipeAccessOutlastsIdleScreen(GameTestHelper helper) {
        var level = helper.getLevel();
        var pos = new BlockPos(2, 1, 2);
        helper.setBlock(pos, ModBlocks.ITEM_PIPE.get().defaultBlockState());
        var at = helper.absolutePos(pos);
        var player = net.neoforged.neoforge.common.util.FakePlayerFactory.get(level,
                new com.mojang.authlib.GameProfile(java.util.UUID.randomUUID(), "daisychain_test"));
        player.getAbilities().mayBuild = true;
        var time = (net.minecraft.world.level.storage.ServerLevelData) level.getLevelData();
        long now = time.getGameTime();
        boolean allowed;
        try {
            PipeAccess.grant(player, at);
            time.setGameTime(now + 10 * 60 * 20); // ten minutes later, nothing else clicked
            allowed = PipeAccess.allowed(player, level, at);
        } finally {
            time.setGameTime(now);
            PipeAccess.remove(player.getUUID());
        }
        helper.assertTrue(allowed, "The grant ran out while the player's screen was still open");
        helper.succeed();
    }

    /**
     * Step P67: a player who may click a pipe but not build there (a claim guest) is told so when the click would open
     * a screen, and gets no grant, instead of a screen where every edit silently does nothing.
     */
    @GameTest(template = EMPTY, timeoutTicks = 40, batch = "permissions")
    public static void claimGuestGetsNoScreen(GameTestHelper helper) {
        listenForClaims();
        var level = helper.getLevel();
        var pos = new BlockPos(2, 1, 2);
        helper.setBlock(pos, ModBlocks.ITEM_PIPE.get().defaultBlockState());
        var at = helper.absolutePos(pos);
        var player = net.neoforged.neoforge.common.util.FakePlayerFactory.get(level,
                new com.mojang.authlib.GameProfile(java.util.UUID.randomUUID(), "daisychain_test"));
        player.getAbilities().mayBuild = true;
        player.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY);
        BlockHitResult hit = new BlockHitResult(Vec3.atCenterOf(at), Direction.UP, at, true);
        boolean granted;
        try {
            cancelPlaceAt = at;
            level.getBlockState(at).useWithoutItem(level, player, hit);
            cancelPlaceAt = null;
            granted = PipeAccess.allowed(player, level, at);
        } finally {
            cancelPlaceAt = null;
            PipeAccess.remove(player.getUUID());
        }
        helper.assertFalse(granted, "A player who can't build here got screen access to the pipe");
        helper.succeed();
    }

    private static void placeNextToPullSide(GameTestHelper helper, boolean cancel, boolean protectNeighbor) {
        listenForClaims();
        BlockPos pipe = new BlockPos(2, 1, 2);
        BlockPos spot = pipe.east();
        helper.setBlock(spot.below(), Blocks.STONE.defaultBlockState());
        helper.setBlock(pipe, ModBlocks.ITEM_PIPE.get().defaultBlockState());
        BasePipeBlock.setPullSidesForTest(helper.getLevel(), helper.absolutePos(pipe), 1 << Direction.EAST.get3DDataValue());
        data(helper, pipe).setUpgradeLevel(Direction.EAST, 2);
        helper.assertTrue(pullsEast(helper, pipe), "Setup: the pipe doesn't pull east");
        Player player = helper.makeMockPlayer(GameType.SURVIVAL);
        player.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(ModBlocks.ITEM_PIPE.get()));
        BlockPos floor = helper.absolutePos(spot.below());
        BlockHitResult hit = new BlockHitResult(Vec3.atCenterOf(floor).add(0, 0.5, 0), Direction.UP, floor, false);
        cancelPlaceAt = protectNeighbor ? helper.absolutePos(pipe) : cancel ? helper.absolutePos(spot) : null;
        InteractionResult result;
        try {
            result = player.getItemInHand(InteractionHand.MAIN_HAND)
                    .useOn(new UseOnContext(player, InteractionHand.MAIN_HAND, hit));
        } finally {
            cancelPlaceAt = null;
        }
        InteractionResult placed = result;
        helper.runAfterDelay(2, () -> {
            boolean pulls = pullsEast(helper, pipe);
            // With no pull side and no upgrade left, the pipe drops its (empty) settings storage: that reads as 0.
            int upgrade = helper.getLevel().getBlockEntity(helper.absolutePos(pipe)) instanceof PipeDataBlockEntity d
                    ? d.upgradeLevel(Direction.EAST) : 0;
            int dropped = itemsOnGround(helper);
            if (cancel || protectNeighbor) {
                helper.assertBlockNotPresent(ModBlocks.ITEM_PIPE.get(), spot);
                helper.assertTrue(pulls, "Cancelled placement took the neighbor's pull side (result " + placed + ")");
                helper.assertTrue(upgrade == 2, "Cancelled placement: neighbor's upgrade is " + upgrade + " (should be 2)");
                helper.assertTrue(dropped == 0, "Cancelled placement dropped " + dropped + " item(s)");
            } else {
                helper.assertBlockPresent(ModBlocks.ITEM_PIPE.get(), spot);
                helper.assertTrue(!pulls, "The neighbor still pulls from the new pipe");
                helper.assertTrue(upgrade == 0, "The neighbor kept upgrade " + upgrade);
                helper.assertTrue(dropped == 1, dropped + " items dropped (should be the 1 upgrade)");
            }
            helper.succeed();
        });
    }

    private static boolean pullsEast(GameTestHelper helper, BlockPos pipe) {
        return helper.getBlockState(pipe).getValue(BasePipeBlock.propertyFor(Direction.EAST)) == SideState.EXTRACT;
    }

    static int itemsOnGround(GameTestHelper helper) {
        AABB area = new AABB(Vec3.atLowerCornerOf(helper.absolutePos(BlockPos.ZERO)),
                Vec3.atLowerCornerOf(helper.absolutePos(new BlockPos(9, 4, 5))));
        return helper.getLevel().getEntitiesOfClass(ItemEntity.class, area).size();
    }

    // ---------------------------------------------------------------- step 119 (review R10)

    private static final Logger LOGGER = LogUtils.getLogger();

    /** 7 item pipes at z 2 with a barrel north, south and above each: 21 destinations. Returns the first pipe. */
    private static BlockPos barrelNetwork(GameTestHelper helper) {
        for (int x = 1; x <= 7; x++) {
            BlockPos pipe = new BlockPos(x, 1, 2);
            helper.setBlock(pipe, ModBlocks.ITEM_PIPE.get().defaultBlockState());
            helper.setBlock(pipe.north(), Blocks.BARREL.defaultBlockState());
            helper.setBlock(pipe.south(), Blocks.BARREL.defaultBlockState());
            helper.setBlock(pipe.above(), Blocks.BARREL.defaultBlockState());
        }
        for (int x = 1; x <= 7; x++) {
            BasePipeBlock.refreshArms(helper.getLevel(), helper.absolutePos(new BlockPos(x, 1, 2)));
        }
        return new BlockPos(1, 1, 2);
    }

    /** A rebuilt network still knows its destinations' inventories: the same handler objects, no new lookups. */
    @GameTest(template = EMPTY, timeoutTicks = 40)
    public static void destinationCachesSurviveRebuild(GameTestHelper helper) {
        BlockPos first = barrelNetwork(helper);
        helper.runAfterDelay(2, () -> {
            NetworkManager manager = NetworkManager.get(helper.getLevel());
            PipeNetwork network = network(helper, first);
            helper.assertTrue(network.endpoints().size() == 21, "Expected 21 destinations, found " + network.endpoints().size());
            @SuppressWarnings("unchecked")
            ResourceHandler<ItemResource>[] before = new ResourceHandler[21];
            for (int i = 0; i < 21; i++) {
                before[i] = network.endpoints().get(i).itemHandler(helper.getLevel());
                helper.assertTrue(before[i] != null, "Destination " + i + " has no inventory");
            }
            manager.onPipeChanged(helper.absolutePos(first));
            PipeNetwork rebuilt = network(helper, first);
            helper.assertTrue(rebuilt != network, "The network wasn't rebuilt");
            int reused = 0;
            for (int i = 0; i < 21; i++) {
                PipeNetwork.Endpoint endpoint = rebuilt.endpoints().get(i);
                ResourceHandler<ItemResource> now = endpoint.itemHandler(helper.getLevel());
                for (ResourceHandler<ItemResource> old : before) {
                    if (old == now) {
                        reused++;
                        break;
                    }
                }
            }
            helper.assertTrue(reused == 21, "Only " + reused + " of 21 destinations kept their cached inventory");
            helper.succeed();
        });
    }

    /** Caches no network uses any more are let go after a few seconds (memory stays bounded). */
    @GameTest(template = EMPTY, timeoutTicks = 320)
    public static void unusedDestinationCachesAreDropped(GameTestHelper helper) {
        BlockPos first = barrelNetwork(helper);
        BlockPos barrel = helper.absolutePos(first.north());
        NetworkManager manager = NetworkManager.get(helper.getLevel());
        helper.runAfterDelay(2, () -> {
            PipeNetwork network = network(helper, first);
            for (int i = 0; i < network.endpoints().size(); i++) {
                network.endpoints().get(i).itemHandler(helper.getLevel());
            }
            helper.assertTrue(NetworkTestAccess.holdsTargetCaps(manager, barrel, Direction.SOUTH),
                    "No cache held while in use");
            for (int x = 1; x <= 7; x++) {
                helper.setBlock(new BlockPos(x, 1, 2), Blocks.AIR.defaultBlockState());
            }
        });
        helper.runAfterDelay(6, () -> helper.assertTrue(
                NetworkTestAccess.holdsTargetCaps(manager, barrel, Direction.SOUTH),
                "Cache dropped at once (a rebuild right after a change couldn't reuse it)"));
        helper.succeedWhen(() -> helper.assertTrue(!NetworkTestAccess.holdsTargetCaps(manager, barrel, Direction.SOUTH),
                "Cache still held after the pipes were removed"));
    }

    /**
     * Not a pass/fail test: rebuilds the 21-destination network 2,000 times and logs the average time per rebuild,
     * with and without asking every destination for its inventory afterwards (what the first transfers after a
     * rebuild do). Own batch, so nothing else runs beside it. Look for "R10 bench" in the log.
     */
    @GameTest(template = EMPTY, batch = "bench", timeoutTicks = 200)
    public static void rebuildBench(GameTestHelper helper) {
        BlockPos first = barrelNetwork(helper);
        helper.runAfterDelay(2, () -> {
            NetworkManager manager = NetworkManager.get(helper.getLevel());
            BlockPos at = helper.absolutePos(first);
            int rounds = 2000;
            long[] best = {Long.MAX_VALUE, Long.MAX_VALUE};
            for (int pass = 0; pass < 6; pass++) { // first passes warm up; best of the rest
                for (int withCaps = 0; withCaps < 2; withCaps++) {
                    long start = System.nanoTime();
                    for (int r = 0; r < rounds; r++) {
                        manager.onPipeChanged(at);
                        PipeNetwork network = manager.getOrBuild(at);
                        if (withCaps == 1) {
                            for (int i = 0; i < network.endpoints().size(); i++) {
                                network.endpoints().get(i).itemHandler(helper.getLevel());
                            }
                        }
                    }
                    long perRound = (System.nanoTime() - start) / rounds;
                    if (pass >= 2) {
                        best[withCaps] = Math.min(best[withCaps], perRound);
                    }
                }
            }
            LOGGER.info("R10 bench (DEV_STEP {}): rebuild of 7 pipes / 21 destinations: {} us; rebuild + first inventory "
                    + "lookups: {} us", Daisychain.DEV_STEP, String.format("%.2f", best[0] / 1000.0),
                    String.format("%.2f", best[1] / 1000.0));
            helper.succeed();
        });
    }

    // ---------------------------------------------------------------- step 120 (dev code out of the jar)

    /** The dev-only commands (src/dev) join the mod's own /daisychain command without replacing any of it. */
    @GameTest(template = EMPTY, timeoutTicks = 20)
    public static void devCommandsMergeIntoDaisychain(GameTestHelper helper) {
        var root = helper.getLevel().getServer().getCommands().getDispatcher().getRoot().getChild("daisychain");
        helper.assertTrue(root != null, "No /daisychain command");
        for (String child : new String[]{"network", "stats", "lag", "undo", "redo", "stress", "testbench"}) {
            helper.assertTrue(root.getChild(child) != null, "/daisychain " + child + " is missing");
        }
        helper.succeed();
    }

    // ---------------------------------------------------------------- step 121 (energy shared fairly)

    /**
     * 12 machines (DrainingSink bells, 1,000 FE/t each) along a 7-pipe energy line, fed only by pushes into the first
     * pipe's pull side, like a Flux Point. Supply is half the demand: Round robin must give every machine about the
     * same share, the far ones too.
     */
    @GameTest(template = EMPTY, timeoutTicks = 200)
    public static void pushedEnergyShortSplitsEvenly(GameTestHelper helper) {
        energyShare(helper, 6_000, false, Distribution.ROUND_ROBIN, false);
    }

    /** The same, but the pusher asks first (simulate) and then pushes what was promised. */
    @GameTest(template = EMPTY, timeoutTicks = 200)
    public static void pushedEnergyShortSimulateFirst(GameTestHelper helper) {
        energyShare(helper, 6_000, true, Distribution.ROUND_ROBIN, false);
    }

    /** Plenty of supply (more than the 12,000 FE/t demand): nobody goes short after the first second. */
    @GameTest(template = EMPTY, timeoutTicks = 200)
    public static void pushedEnergyPlentyFeedsAll(GameTestHelper helper) {
        energyShare(helper, 18_000, true, Distribution.ROUND_ROBIN, true);
    }

    /** Step 122: energy has one mode. A side saved as Nearest still splits evenly (before, the far machines starved). */
    @GameTest(template = EMPTY, timeoutTicks = 200)
    public static void energyIgnoresNearest(GameTestHelper helper) {
        energyShare(helper, 6_000, false, Distribution.NEAREST, false);
    }

    /** Step 122: the same for a side saved as Farthest (before, the near machines starved). */
    @GameTest(template = EMPTY, timeoutTicks = 200)
    public static void energyIgnoresFarthest(GameTestHelper helper) {
        energyShare(helper, 6_000, true, Distribution.FARTHEST, false);
    }

    private static void energyShare(GameTestHelper helper, int pushPerTick, boolean simulateFirst,
                                    Distribution distribution, boolean plenty) {
        Block pipe = ModBlocks.energyPipes()[0];
        helper.setBlock(A, Blocks.STONE.defaultBlockState()); // stands in for the pushing block
        BlockPos[] machines = new BlockPos[12];
        int n = 0;
        for (int x = 2; x <= 8; x++) {
            helper.setBlock(new BlockPos(x, 1, 2), pipe.defaultBlockState());
        }
        for (int x = 3; x <= 8; x++) {
            machines[n++] = new BlockPos(x, 1, 1);
            machines[n++] = new BlockPos(x, 1, 3);
        }
        for (BlockPos machine : machines) {
            helper.setBlock(machine, Blocks.BELL.defaultBlockState());
        }
        for (int x = 2; x <= 8; x++) {
            BasePipeBlock.refreshArms(helper.getLevel(), helper.absolutePos(new BlockPos(x, 1, 2)));
        }
        BlockPos first = new BlockPos(2, 1, 2);
        BasePipeBlock.setPullSidesForTest(helper.getLevel(), helper.absolutePos(first), 1 << Direction.WEST.get3DDataValue());
        data(helper, first).applySetting(Direction.WEST, PipeDataBlockEntity.SETTING_DISTRIBUTION, distribution.ordinal(),
                PipeKind.ENERGY_RES);
        BlockPos pipePos = helper.absolutePos(first);
        int warmUp = 20;
        int measured = 100;
        long[] startReceived = new long[12];
        long[] startShort = new long[12];
        for (int t = 1; t <= warmUp + measured; t++) {
            int tick = t;
            helper.runAfterDelay(t, () -> {
                EnergyHandler input = helper.getLevel().getCapability(Capabilities.Energy.BLOCK, pipePos,
                        Direction.WEST);
                if (input != null) {
                    int amount = simulateFirst ? TestEnergy.insert(input, pushPerTick, true) : pushPerTick;
                    if (amount > 0) {
                        TestEnergy.insert(input, amount, false);
                    }
                }
                if (tick == warmUp) {
                    for (int i = 0; i < 12; i++) {
                        DrainingSink sink = sink(helper, machines[i]);
                        sink.settle();
                        startReceived[i] = sink.received;
                        startShort[i] = sink.shortFe;
                    }
                }
            });
        }
        helper.runAfterDelay(warmUp + measured + 1, () -> {
            long total = 0;
            long min = Long.MAX_VALUE;
            long max = 0;
            long worstShort = 0;
            StringBuilder each = new StringBuilder();
            for (int i = 0; i < 12; i++) {
                DrainingSink sink = sink(helper, machines[i]);
                sink.settle();
                long got = sink.received - startReceived[i];
                long went = sink.shortFe - startShort[i];
                total += got;
                min = Math.min(min, got);
                max = Math.max(max, got);
                worstShort = Math.max(worstShort, went);
                each.append(' ').append(got / measured);
            }
            LOGGER.info("Energy share ({} FE/t pushed{}, {}): FE/t per machine, nearest first:{}", pushPerTick,
                    simulateFirst ? ", simulate first" : "", distribution, each);
            long average = total / 12;
            if (plenty) {
                helper.assertTrue(worstShort <= DrainingSink.DRAIN, "A machine went " + worstShort
                        + " FE short with more supply than demand; per machine:" + each);
            } else {
                helper.assertTrue(total >= (long) pushPerTick * measured * 9 / 10,
                        "Only " + total / measured + " of " + pushPerTick + " FE/t arrived; per machine:" + each);
                helper.assertTrue(min * 10 >= average * 8, "Uneven: least " + min / measured + " FE/t, most "
                        + max / measured + ", average " + average / measured + "; per machine:" + each);
            }
            helper.succeed();
        });
    }

    private static DrainingSink sink(GameTestHelper helper, BlockPos pos) {
        return DrainingSink.of(helper.getLevel().getBlockEntity(helper.absolutePos(pos)));
    }

    // ---------------------------------------------------------------- step 123 (Send every)

    /**
     * Chest A (640 cobblestone) -> one pipe -> chest B. Diamond upgrade (64 per tick) with Send every = 40 ticks:
     * after 100 ticks only a few sends of 64 may have happened (without the setting all 640 move in 10 ticks).
     */
    @GameTest(template = EMPTY, timeoutTicks = 200)
    public static void sendEverySlowsSide(GameTestHelper helper) {
        BlockPos b = A.east(2);
        ItemStack[] stacks = new ItemStack[10];
        for (int i = 0; i < stacks.length; i++) {
            stacks[i] = new ItemStack(Items.COBBLESTONE, 64);
        }
        chest(helper, A, stacks);
        chest(helper, b);
        helper.setBlock(A.east(), ModBlocks.ITEM_PIPE.get().defaultBlockState());
        BasePipeBlock.refreshArms(helper.getLevel(), helper.absolutePos(A.east()));
        BasePipeBlock.setPullSidesForTest(helper.getLevel(), helper.absolutePos(A.east()), 1 << Direction.WEST.get3DDataValue());
        PipeDataBlockEntity data = data(helper, A.east());
        data.setUpgradeLevel(Direction.WEST, 3); // diamond
        data.applySetting(Direction.WEST, PipeDataBlockEntity.SETTING_INTERVAL, 40, PipeKind.ITEMS);
        helper.assertTrue(data.sendInterval(Direction.WEST, PipeKind.ITEMS) == 40, "Send every wasn't stored");
        helper.runAfterDelay(100, () -> {
            int moved = count(helper, b);
            helper.assertTrue(moved >= 64 && moved <= 64 * 4, moved + " items moved in 100 ticks (expected 64 to 256)");
            helper.assertTrue(moved + count(helper, A) == 640, "Items went missing");
            helper.succeed();
        });
    }

    /** Send every faster than the upgrade allows changes nothing: iron (16 every 10 ticks) set to 2 ticks. */
    @GameTest(template = EMPTY, timeoutTicks = 200)
    public static void sendEveryNeverBeatsUpgrade(GameTestHelper helper) {
        BlockPos b = A.east(2);
        chest(helper, A, new ItemStack(Items.COBBLESTONE, 64), new ItemStack(Items.COBBLESTONE, 64));
        chest(helper, b);
        helper.setBlock(A.east(), ModBlocks.ITEM_PIPE.get().defaultBlockState());
        BasePipeBlock.refreshArms(helper.getLevel(), helper.absolutePos(A.east()));
        BasePipeBlock.setPullSidesForTest(helper.getLevel(), helper.absolutePos(A.east()), 1 << Direction.WEST.get3DDataValue());
        PipeDataBlockEntity data = data(helper, A.east());
        data.setUpgradeLevel(Direction.WEST, 1); // iron
        data.applySetting(Direction.WEST, PipeDataBlockEntity.SETTING_INTERVAL, 2, PipeKind.ITEMS);
        helper.runAfterDelay(50, () -> {
            int moved = count(helper, b);
            helper.assertTrue(moved <= 16 * 6, moved + " items moved in 50 ticks: faster than the iron upgrade");
            helper.succeed();
        });
    }

    /** The Settings Copier carries Send every, and a bad value in a copied tag becomes 0 (follow the upgrade). */
    @GameTest(template = EMPTY, timeoutTicks = 20)
    public static void sendEveryCopiesAndValidates(GameTestHelper helper) {
        BlockPos one = new BlockPos(2, 1, 2);
        BlockPos two = new BlockPos(5, 1, 2);
        helper.setBlock(one, ModBlocks.ITEM_PIPE.get().defaultBlockState());
        helper.setBlock(two, ModBlocks.ITEM_PIPE.get().defaultBlockState());
        BasePipeBlock.setPullSidesForTest(helper.getLevel(), helper.absolutePos(one), 1 << Direction.WEST.get3DDataValue());
        BasePipeBlock.setPullSidesForTest(helper.getLevel(), helper.absolutePos(two), 1 << Direction.WEST.get3DDataValue());
        var registries = helper.getLevel().registryAccess();
        data(helper, one).applySetting(Direction.WEST, PipeDataBlockEntity.SETTING_INTERVAL, 1234, PipeKind.ITEMS);
        var tag = data(helper, one).copySide(Direction.WEST, false, registries);
        data(helper, two).pasteSide(Direction.WEST, false, tag, registries);
        helper.assertTrue(data(helper, two).sendInterval(Direction.WEST, PipeKind.ITEMS) == 1234, "Not pasted");
        tag.getCompound("Items").orElseThrow().putInt("Interval", -5);
        data(helper, two).pasteSide(Direction.WEST, false, tag, registries);
        helper.assertTrue(data(helper, two).sendInterval(Direction.WEST, PipeKind.ITEMS) == 0, "Bad value kept");
        data(helper, two).applySetting(Direction.WEST, PipeDataBlockEntity.SETTING_INTERVAL,
                PipeDataBlockEntity.MAX_SEND_INTERVAL + 1, PipeKind.ITEMS);
        helper.assertTrue(data(helper, two).sendInterval(Direction.WEST, PipeKind.ITEMS) == 0, "Too big accepted");
        helper.succeed();
    }

    // ---------------------------------------------------------------- helpers


    static PipeNetwork network(GameTestHelper helper, BlockPos pipe) {
        return NetworkManager.get(helper.getLevel()).getOrBuild(helper.absolutePos(pipe));
    }

    static PipeDataBlockEntity data(GameTestHelper helper, BlockPos pipe) {
        if (helper.getLevel().getBlockEntity(helper.absolutePos(pipe)) instanceof PipeDataBlockEntity data) {
            return data;
        }
        throw new IllegalStateException("No pipe settings at " + pipe);
    }

    static void chest(GameTestHelper helper, BlockPos pos, ItemStack... contents) {
        helper.setBlock(pos, Blocks.CHEST.defaultBlockState());
        if (helper.getLevel().getBlockEntity(helper.absolutePos(pos)) instanceof ChestBlockEntity chest) {
            for (int i = 0; i < contents.length; i++) {
                chest.setItem(i, contents[i]);
            }
        }
    }

    static int count(GameTestHelper helper, BlockPos pos) {
        int total = 0;
        if (helper.getLevel().getBlockEntity(helper.absolutePos(pos)) instanceof ChestBlockEntity chest) {
            for (int i = 0; i < chest.getContainerSize(); i++) {
                total += chest.getItem(i).getCount();
            }
        }
        return total;
    }
}
