package com.daisychain.gametest;

import com.daisychain.block.BasePipeBlock;
import com.daisychain.block.Distribution;
import com.daisychain.block.PipeDataBlockEntity;
import com.daisychain.block.PipeKind;
import com.daisychain.config.DaisychainConfig;
import com.daisychain.network.NetworkManager;
import com.daisychain.network.NetworkTestAccess;
import com.daisychain.registry.ModBlocks;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.Container;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.level.material.Fluids;
import net.neoforged.neoforge.transfer.energy.SimpleEnergyHandler;
import net.neoforged.neoforge.transfer.fluid.FluidResource;
import net.neoforged.neoforge.transfer.item.ItemResource;
import net.neoforged.neoforge.transfer.item.ItemStacksResourceHandler;
import net.neoforged.neoforge.transfer.transaction.TransactionContext;

/**
 * Item moves between trusted handlers share one root transaction across
 * transfers instead of opening one each. Each test runs in its own batch: the counters are shared by the whole server,
 * and a failed group pauses grouping everywhere for a while.
 */
public final class GroupTests {
    private static final String EMPTY = "empty";
    private static final BlockPos SOURCE = new BlockPos(1, 1, 2);
    private static final BlockPos ONE = new BlockPos(5, 1, 2);
    private static final Item[] FILL = {Items.COBBLESTONE, Items.DIRT, Items.SAND};
    private static final int STACKS = 13;
    private static final int TOTAL = STACKS * 64;
    private static final int NETHER_STAR = 5;
    private static final int DIAMOND = 3;

    private GroupTests() {
    }

    /**
     * Two pipes pulling every tick, chest to chest: the first one's moves are in the shared root when a chest of the
     * second one throws after taking items. Both pipes' moves of that tick are undone (nothing made twice, nothing lost),
     * the pipes stop grouping for a while (the first pipe, still trusted, moves without a shared root), and nothing is
     * left open after any tick.
     */
    @GameTest(template = EMPTY, batch = "groupAbort", timeoutTicks = 200)
    public static void failedMoveUndoesTheWholeGroup(GameTestHelper helper) {
        NetworkTestAccess.removeOldPipes(helper.getLevel());
        NetworkTestAccess.endGroupPause();
        Container firstSource = chest(helper, new BlockPos(1, 1, 1));
        fill(firstSource);
        Container firstDestination = chest(helper, new BlockPos(5, 1, 1));
        line(helper, new BlockPos(2, 1, 1), 3);
        pull(helper, new BlockPos(2, 1, 1), DIAMOND); // created first, so it goes first each tick
        Container secondSource = chest(helper, new BlockPos(1, 1, 3));
        fill(secondSource);
        BlockPos failing = new BlockPos(5, 1, 3);
        Container secondDestination = chest(helper, failing);
        line(helper, new BlockPos(2, 1, 3), 3);
        pull(helper, new BlockPos(2, 1, 3), DIAMOND);
        NetworkTestAccess.failNextGroupedMoveInto(helper.absolutePos(failing));
        long[] failedAt = {-1};
        int[] openedAtFailure = {0};
        int[] firstBefore = {0};
        int[] secondBefore = {0};
        int[] firstAtFailure = {0};
        helper.onEachTick(() -> {
            helper.assertFalse(NetworkTestAccess.groupOpen(), "A shared root was left open after the tick");
            int a = total(firstSource);
            int b = total(firstDestination);
            int c = total(secondSource);
            int d = total(secondDestination);
            helper.assertTrue(a + b == TOTAL && c + d == TOTAL && itemsOnGround(helper) == 0, "The chests hold " + a
                    + " + " + b + " and " + c + " + " + d + " items, " + itemsOnGround(helper)
                    + " lie on the ground (should be " + TOTAL + " each)");
            if (failedAt[0] < 0 && !NetworkTestAccess.groupedFailPending()) {
                failedAt[0] = helper.getTick();
                openedAtFailure[0] = NetworkTestAccess.groupsOpened();
                firstAtFailure[0] = b;
                helper.assertTrue(b == firstBefore[0] && d == secondBefore[0], "In the tick of the failure the first"
                        + " pipe's destination went from " + firstBefore[0] + " to " + b + " items and the failing chest"
                        + " from " + secondBefore[0] + " to " + d + " (both pipes' moves of that tick should be undone)");
            }
            firstBefore[0] = b;
            secondBefore[0] = d;
        });
        helper.succeedWhen(() -> {
            helper.assertTrue(failedAt[0] >= 0, "The failure hasn't happened yet");
            helper.assertTrue(helper.getTick() >= failedAt[0] + 20, "Still watching the pause");
            helper.assertTrue(total(firstDestination) > firstAtFailure[0], "The first pipe stopped moving after the failure");
            helper.assertTrue(NetworkTestAccess.groupsOpened() == openedAtFailure[0],
                    "A shared root was opened during the pause after the failure");
            NetworkTestAccess.endGroupPause();
        });
    }

    /**
     * Review of P61: a transfer whose shared root was rolled back stops there. What it counted before (Keep, Fill, Max
     * stock) may include moves the rollback undid, even other pipes' moves, so going on could empty a source below its
     * Keep or fill a destination past its Fill. Here thirteen stacks go nearest first; the second stack into the near
     * chest throws. In that tick nothing may reach the far chest (before the fix the rest went there).
     */
    @GameTest(template = EMPTY, batch = "groupStop", timeoutTicks = 100)
    public static void transferStopsAfterARolledBackGroup(GameTestHelper helper) {
        NetworkTestAccess.removeOldPipes(helper.getLevel());
        NetworkTestAccess.endGroupPause();
        Container source = chest(helper, SOURCE);
        fill(source);
        BlockPos nearPos = new BlockPos(2, 1, 1); // beside the pulling pipe: first in nearest-first order
        Container near = chest(helper, nearPos);
        Container far = chest(helper, ONE);
        line(helper, SOURCE.east(), 3);
        pull(helper, SOURCE.east(), NETHER_STAR);
        NetworkTestAccess.failNextGroupedMoveInto(helper.absolutePos(nearPos));
        long[] failedAt = {-1};
        helper.onEachTick(() -> {
            int s = total(source);
            int a = total(near);
            int b = total(far);
            helper.assertTrue(s + a + b == TOTAL && itemsOnGround(helper) == 0, "Items were made or lost");
            if (failedAt[0] < 0 && !NetworkTestAccess.groupedFailPending()) {
                failedAt[0] = helper.getTick();
                helper.assertTrue(s == TOTAL, "In the tick of the failure the near chest got " + a + " and the far"
                        + " chest " + b + " (the transfer should stop when its shared root is rolled back)");
            }
        });
        helper.succeedWhen(() -> {
            helper.assertTrue(failedAt[0] >= 0, "The failure hasn't happened yet");
            helper.assertTrue(total(source) == 0, "The source still holds " + total(source));
            NetworkTestAccess.endGroupPause();
        });
    }

    /**
     * Review of P61 (second round): the same with round robin over two priorities. The near chest (top priority) has
     * room for 2 items, so a second pass sends the rest of its share to the other top-priority chest, and that move
     * throws. Everything of the tick is undone and the lower-priority chest at the end of the line gets nothing (before
     * the fix the rolled-back pass was counted as moved and the rest went on to it).
     */
    @GameTest(template = EMPTY, batch = "groupStopRoundRobin", timeoutTicks = 100)
    public static void roundRobinStopsAfterARolledBackGroup(GameTestHelper helper) {
        NetworkTestAccess.removeOldPipes(helper.getLevel());
        NetworkTestAccess.endGroupPause();
        Container source = chest(helper, SOURCE);
        source.setItem(0, new ItemStack(Items.COBBLESTONE, 64));
        source.setItem(1, new ItemStack(Items.COBBLESTONE, 64));
        Container nearlyFull = chest(helper, new BlockPos(3, 1, 1));
        for (int i = 0; i < 26; i++) {
            nearlyFull.setItem(i, new ItemStack(Items.STONE, 64));
        }
        nearlyFull.setItem(26, new ItemStack(Items.COBBLESTONE, 62));
        BlockPos failingPos = new BlockPos(3, 1, 3);
        Container failing = chest(helper, failingPos);
        Container last = chest(helper, ONE);
        line(helper, SOURCE.east(), 3);
        pull(helper, SOURCE.east(), NETHER_STAR);
        roundRobin(helper, SOURCE.east());
        BasePipeBlock.ensureData(helper.getLevel(), helper.absolutePos(new BlockPos(3, 1, 2)));
        PipeDataBlockEntity middle = data(helper, new BlockPos(3, 1, 2));
        middle.applySetting(Direction.NORTH, PipeDataBlockEntity.SETTING_PRIORITY, 1, PipeKind.ITEMS);
        middle.applySetting(Direction.SOUTH, PipeDataBlockEntity.SETTING_PRIORITY, 1, PipeKind.ITEMS);
        NetworkTestAccess.failGroupedMoveInto(helper.absolutePos(failingPos), 1); // its first move goes through
        int start = total(nearlyFull);
        long[] failedAt = {-1};
        helper.onEachTick(() -> {
            int s = total(source);
            helper.assertTrue(s + total(nearlyFull) - start + total(failing) + total(last) == 128
                    && itemsOnGround(helper) == 0, "Items were made or lost");
            if (failedAt[0] < 0 && !NetworkTestAccess.groupedFailPending()) {
                failedAt[0] = helper.getTick();
                // (The near chest's 2 may stay: the failing chest's first capability read committed the root.)
                helper.assertTrue(total(failing) == 0 && total(last) == 0, "In the tick of the failure the chests got " + (total(nearlyFull) - start)
                        + ", " + total(failing) + " and " + total(last) + " (the transfer should stop when its shared"
                        + " root is rolled back)");
            }
        });
        helper.succeedWhen(() -> {
            helper.assertTrue(failedAt[0] >= 0, "The failure hasn't happened yet");
            helper.assertTrue(helper.getTick() >= failedAt[0] + 5, "Still watching");
            NetworkTestAccess.endGroupPause();
        });
    }

    /**
     * Two identical networks, one grouping and one not: a mixed source (full and part stacks, tools that don't stack)
     * shared by round robin between a chest and a barrel that fill up part way. Both must end slot for slot the same.
     */
    @GameTest(template = EMPTY, batch = "groupSame", timeoutTicks = 200)
    public static void groupedMovesEndLikeUngrouped(GameTestHelper helper) {
        NetworkTestAccess.removeOldPipes(helper.getLevel());
        NetworkTestAccess.endGroupPause();
        int opened = NetworkTestAccess.groupsOpened();
        Container[] grouped = mixedNetwork(helper, 1);
        Container[] plain = mixedNetwork(helper, 3);
        NetworkTestAccess.setGroupingOff(NetworkManager.get(helper.getLevel()),
                helper.absolutePos(new BlockPos(2, 1, 3)), true);
        int start = sum(grouped);
        int sourceStart = total(grouped[0]);
        helper.runAfterDelay(120, () -> {
            helper.assertTrue(itemsOnGround(helper) == 0, "Items were dropped at the pipes");
            helper.assertTrue(sum(grouped) == start && sum(plain) == start,
                    "The networks hold " + sum(grouped) + " and " + sum(plain) + " items (should be " + start + ")");
            helper.assertTrue(NetworkTestAccess.groupsOpened() > opened, "No shared root was opened");
            helper.assertTrue(total(grouped[0]) < sourceStart, "Nothing moved");
            String[] names = {"source", "chest", "barrel"};
            for (int c = 0; c < 3; c++) {
                for (int i = 0; i < grouped[c].getContainerSize(); i++) {
                    ItemStack a = grouped[c].getItem(i);
                    ItemStack b = plain[c].getItem(i);
                    helper.assertTrue(ItemStack.matches(a, b), "Slot " + i + " of the " + names[c] + " holds " + a
                            + " with grouping and " + b + " without");
                }
            }
            helper.succeed();
        });
    }

    /**
     * Step P63: with the server config's group_vanilla_moves off, the same chest-to-chest line moves everything with
     * no shared root at all. The config is put back before the checks, so a failure can't leave it off for later tests.
     */
    @GameTest(template = EMPTY, batch = "groupConfig", timeoutTicks = 100)
    public static void configSwitchTurnsSharingOff(GameTestHelper helper) {
        NetworkTestAccess.removeOldPipes(helper.getLevel());
        NetworkTestAccess.endGroupPause();
        boolean before = DaisychainConfig.GROUP_VANILLA_MOVES.get();
        DaisychainConfig.GROUP_VANILLA_MOVES.set(false);
        int opened = NetworkTestAccess.groupsOpened();
        Container source = chest(helper, SOURCE);
        fill(source);
        Container one = chest(helper, ONE);
        line(helper, SOURCE.east(), 3);
        pull(helper, SOURCE.east(), NETHER_STAR);
        helper.runAfterDelay(60, () -> {
            DaisychainConfig.GROUP_VANILLA_MOVES.set(before);
            int o = NetworkTestAccess.groupsOpened() - opened;
            helper.assertTrue(total(one) == TOTAL, "The destination holds " + total(one) + " (should be " + TOTAL + ")");
            helper.assertTrue(o == 0, o + " shared roots opened with sharing turned off in the config");
            helper.succeed();
        });
    }

    /** A mixed chest-to-standard route must keep working when sharing changes on the same cached storage. */
    @GameTest(template = EMPTY, batch = "standardHandlerSwitch", timeoutTicks = 140)
    public static void standardStorageSwitchKeepsMixedRouteWorking(GameTestHelper helper) {
        NetworkTestAccess.removeOldPipes(helper.getLevel());
        NetworkTestAccess.endGroupPause();
        Container source = chest(helper, SOURCE);
        var target = new ItemStacksResourceHandler(32);
        table(helper, ONE, target);
        line(helper, SOURCE.east(), 3);
        pull(helper, SOURCE.east(), NETHER_STAR);
        // Step P72: no "nothing grouped while it's off" check on the group count here. The count is server-wide, and
        // pipes left by earlier batches (26.1 keeps finished test areas, so their networks keep moving) sometimes
        // open groups during this test. standardHandlerTrustFollowsConfigAndIdentity checks that the switch makes this
        // storage untrusted.
        int committed = NetworkTestAccess.groupsCommitted();
        boolean before = DaisychainConfig.GROUP_STANDARD_ITEM_MOVES.get();
        DaisychainConfig.GROUP_STANDARD_ITEM_MOVES.set(false);
        source.setItem(0, new ItemStack(Items.DIRT, 64));
        helper.runAfterDelay(40, () -> {
            DaisychainConfig.GROUP_STANDARD_ITEM_MOVES.set(before);
            helper.assertTrue(total(source) == 0, "Disabling sharing stopped the route");
            assertStorage(helper, target, 64, 0);
            source.setItem(0, new ItemStack(Items.SAND, 17));
        });
        helper.runAfterDelay(110, () -> {
            SwitchableInventory.set(helper.absolutePos(ONE), false);
            helper.assertTrue(total(source) == 0, "Enabling sharing stopped the route");
            assertStorage(helper, target, 64, 17);
            helper.assertTrue(NetworkTestAccess.groupsCommitted() > committed,
                    "Mixed route never shared a transaction");
            helper.succeed();
        });
    }

    /** A failure after the second insert must also undo the first move in the group. */
    @GameTest(template = EMPTY, batch = "standardHandlerRollback", timeoutTicks = 320)
    public static void standardStorageRollsBackAndRetries(GameTestHelper helper) {
        NetworkTestAccess.removeOldPipes(helper.getLevel());
        NetworkTestAccess.endGroupPause();
        var source = new ItemStacksResourceHandler(1024);
        var target = new ItemStacksResourceHandler(1024);
        source.set(0, ItemResource.of(Items.DIRT), 64);
        source.set(1, ItemResource.of(Items.SAND), 17);
        table(helper, SOURCE, source);
        table(helper, ONE, target);
        line(helper, SOURCE.east(), 3);
        pull(helper, SOURCE.east(), NETHER_STAR);
        int aborted = NetworkTestAccess.groupsRolledBack();
        NetworkTestAccess.failGroupedMoveInto(helper.absolutePos(ONE), 1);
        helper.onEachTick(() -> helper.assertFalse(NetworkTestAccess.groupOpen(),
                "Shared transaction outlived the tick"));
        helper.runAfterDelay(40, () -> {
            boolean pending = NetworkTestAccess.groupedFailPending();
            NetworkTestAccess.failNextGroupedMoveInto(null);
            helper.assertFalse(pending, "The forced failure never ran");
            helper.assertTrue(NetworkTestAccess.groupsRolledBack() > aborted,
                    "The shared transaction did not roll back");
            assertStorage(helper, source, 64, 17);
            assertStorage(helper, target, 0, 0);
        });
        // A throwing destination is skipped for 200 ticks. Its large source can take several more
        // bounded scans to wrap back to the two original slots.
        helper.runAfterDelay(290, () -> {
            NetworkTestAccess.endGroupPause();
            SwitchableInventory.set(helper.absolutePos(SOURCE), false);
            SwitchableInventory.set(helper.absolutePos(ONE), false);
            assertStorage(helper, source, 0, 0);
            assertStorage(helper, target, 64, 17);
            helper.assertTrue(itemsOnGround(helper) == 0, "The retry dropped items");
            helper.succeed();
        });
    }

    // The scan cursor can wrap during quarantine, so a retry can deliver the stacks in either order.
    private static void assertStorage(GameTestHelper helper, ItemStacksResourceHandler storage,
                                      int expectedDirt, int expectedSand) {
        int dirt = 0;
        int sand = 0;
        for (int i = 0; i < storage.size(); i++) {
            int count = storage.getAmountAsInt(i);
            if (count == 0) continue;
            ItemResource resource = storage.getResource(i);
            if (resource.is(Items.DIRT)) dirt += count;
            else if (resource.is(Items.SAND)) sand += count;
            else helper.fail("Unexpected item in slot " + i + " " + resource);
        }
        helper.assertTrue(dirt == expectedDirt && sand == expectedSand,
                "Expected " + expectedDirt + " dirt and " + expectedSand + " sand, got " + dirt + " and " + sand);
    }

    /** Thirteen stacks from chest to chest take one or a few shared roots instead of one root per stack. */
    @GameTest(template = EMPTY, batch = "groupCount", timeoutTicks = 100)
    public static void movesShareRoots(GameTestHelper helper) {
        NetworkTestAccess.removeOldPipes(helper.getLevel());
        NetworkTestAccess.endGroupPause();
        int opened = NetworkTestAccess.groupsOpened();
        int committed = NetworkTestAccess.groupsCommitted();
        int rolledBack = NetworkTestAccess.groupsRolledBack();
        Container source = chest(helper, SOURCE);
        fill(source);
        Container one = chest(helper, ONE);
        line(helper, SOURCE.east(), 3);
        pull(helper, SOURCE.east(), NETHER_STAR);
        helper.succeedWhen(() -> {
            helper.assertTrue(total(one) == TOTAL, "The destination holds " + total(one) + " (should be " + TOTAL + ")");
            int o = NetworkTestAccess.groupsOpened() - opened;
            int c = NetworkTestAccess.groupsCommitted() - committed;
            int r = NetworkTestAccess.groupsRolledBack() - rolledBack;
            helper.assertTrue(o >= 1 && o <= 4, STACKS + " stacks took " + o + " shared roots (should be 1 to 4)");
            helper.assertTrue(c == o && r == 0, o + " shared roots opened, " + c + " committed, " + r + " rolled back");
        });
    }

    /**
     * Three networks pulling every tick: chest to chest (grouped), then chest to another mod's storage, then another
     * mod's storage to a chest. The other storages must never be asked anything while the first network's shared root
     * is open, since what they do there can't be undone move by move.
     */
    @GameTest(template = EMPTY, batch = "groupIsolation", timeoutTicks = 100)
    public static void otherStorageNeverSeesASharedRoot(GameTestHelper helper) {
        NetworkTestAccess.removeOldPipes(helper.getLevel());
        NetworkTestAccess.endGroupPause();
        int opened = NetworkTestAccess.groupsOpened();
        Container source = chest(helper, new BlockPos(1, 1, 0));
        fill(source);
        Container one = chest(helper, new BlockPos(5, 1, 0));
        line(helper, new BlockPos(2, 1, 0), 3);
        pull(helper, new BlockPos(2, 1, 0), DIAMOND); // created first, so it goes first each tick
        Container other = chest(helper, new BlockPos(1, 1, 2));
        fill(other);
        BlockPos intoTable = new BlockPos(5, 1, 2);
        Watching two = new Watching(27);
        table(helper, intoTable, two);
        line(helper, new BlockPos(2, 1, 2), 3);
        pull(helper, new BlockPos(2, 1, 2), DIAMOND);
        BlockPos fromTable = new BlockPos(1, 1, 4);
        Watching three = new Watching(27);
        for (int i = 0; i < STACKS; i++) {
            three.set(i, ItemResource.of(FILL[i % 3]), 64);
        }
        table(helper, fromTable, three);
        Container last = chest(helper, new BlockPos(5, 1, 4));
        line(helper, new BlockPos(2, 1, 4), 3);
        pull(helper, new BlockPos(2, 1, 4), DIAMOND);
        helper.succeedWhen(() -> {
            helper.assertTrue(total(source) == 0 && total(other) == 0 && three.total() == 0,
                    "The sources still hold " + total(source) + ", " + total(other) + " and " + three.total());
            SwitchableInventory.set(helper.absolutePos(intoTable), false);
            SwitchableInventory.set(helper.absolutePos(fromTable), false);
            helper.assertTrue(two.askedInGroup == 0 && three.askedInGroup == 0, "The other storages were asked "
                    + two.askedInGroup + " and " + three.askedInGroup + " times while a shared root was open");
            helper.assertTrue(two.total() == TOTAL && total(one) == TOTAL && total(last) == TOTAL,
                    "The destinations hold " + total(one) + ", " + two.total() + " and " + total(last));
            helper.assertTrue(NetworkTestAccess.groupsOpened() > opened, "No shared root was opened");
        });
    }

    /**
     * Review of P61: a capability cache that NeoForge invalidated asks the block's mod again on its next read, and that
     * code must not run inside the shared root (a mod may open a transaction of its own there, which would throw; outside
     * a transfer nothing would catch it). The first network groups every tick; after it, pipes read the capabilities of
     * enchanting tables (another mod's storage here) that are invalidated every tick: one pulls from a table, one sends
     * into a table, one pulls from a table with no storage (the check whether anything is there to pull from at all).
     */
    @GameTest(template = EMPTY, batch = "groupProviders", timeoutTicks = 100)
    public static void otherModsCapabilityCodeNeverRunsInASharedRoot(GameTestHelper helper) {
        NetworkTestAccess.removeOldPipes(helper.getLevel());
        NetworkTestAccess.endGroupPause();
        int opened = NetworkTestAccess.groupsOpened();
        Container source = chest(helper, new BlockPos(1, 1, 0));
        fill(source);
        Container sink = chest(helper, new BlockPos(5, 1, 0));
        line(helper, new BlockPos(2, 1, 0), 3);
        pull(helper, new BlockPos(2, 1, 0), DIAMOND); // created first, so it goes first each tick
        Container other = chest(helper, new BlockPos(1, 1, 4));
        fill(other);
        BlockPos intoTable = new BlockPos(5, 1, 4);
        table(helper, intoTable, new Watching(27));
        line(helper, new BlockPos(2, 1, 4), 3);
        pull(helper, new BlockPos(2, 1, 4), DIAMOND); // second: right after the shared root is opened
        BlockPos fromTable = new BlockPos(1, 1, 2);
        Watching tableSource = new Watching(27);
        for (int i = 0; i < STACKS; i++) {
            tableSource.set(i, ItemResource.of(FILL[i % 3]), 64);
        }
        table(helper, fromTable, tableSource);
        chest(helper, new BlockPos(5, 1, 2));
        line(helper, new BlockPos(2, 1, 2), 3);
        pull(helper, new BlockPos(2, 1, 2), DIAMOND);
        BlockPos emptyTable = new BlockPos(1, 3, 2); // a table with no storage: nothing to pull from
        helper.setBlock(emptyTable, Blocks.ENCHANTING_TABLE.defaultBlockState());
        chest(helper, new BlockPos(5, 3, 2));
        line(helper, new BlockPos(2, 3, 2), 3);
        pull(helper, new BlockPos(2, 3, 2), DIAMOND);
        int asked = SwitchableInventory.asked;
        int askedInGroup = SwitchableInventory.askedInGroup;
        helper.onEachTick(() -> {
            fill(source); // keeps the first two networks moving (and grouping) every tick
            fill(other);
            sink.clearContent();
            for (BlockPos pos : new BlockPos[]{fromTable, intoTable, emptyTable}) {
                helper.getLevel().invalidateCapabilities(helper.absolutePos(pos));
            }
        });
        helper.runAfterDelay(60, () -> {
            SwitchableInventory.set(helper.absolutePos(fromTable), false);
            SwitchableInventory.set(helper.absolutePos(intoTable), false);
            int inGroup = SwitchableInventory.askedInGroup - askedInGroup;
            int all = SwitchableInventory.asked - asked;
            helper.assertTrue(inGroup == 0, "The tables' capability code ran " + inGroup + " of " + all
                    + " times inside a shared root");
            helper.assertTrue(all >= 60, "The tables' capabilities were looked up only " + all + " times");
            helper.assertTrue(NetworkTestAccess.groupsOpened() - opened >= 50,
                    "Only " + (NetworkTestAccess.groupsOpened() - opened) + " shared roots were opened");
            helper.succeed();
        });
    }

    /**
     * Universal pipes between chests: each run asks for fluid and energy too (nothing there), and those turns must not
     * commit the shared root, or no two item transfers would ever share one. Three such networks move a stack each per
     * tick: about one shared root per tick, not one per transfer. A fourth universal pipe pulls fluid from another
     * mod's tank after them: the tank must never be asked anything while a shared root is open.
     */
    @GameTest(template = EMPTY, batch = "groupUniversal", timeoutTicks = 100)
    public static void universalPipesShareRoots(GameTestHelper helper) {
        NetworkTestAccess.removeOldPipes(helper.getLevel());
        NetworkTestAccess.endGroupPause();
        Container[] sources = new Container[3];
        Container[] sinks = new Container[3];
        for (int n = 0; n < 3; n++) {
            int z = n * 2;
            sources[n] = chest(helper, new BlockPos(1, 1, z));
            fill(sources[n]);
            sinks[n] = chest(helper, new BlockPos(5, 1, z));
            universalLine(helper, new BlockPos(2, 1, z));
        }
        BlockPos tankPos = new BlockPos(1, 3, 2);
        WatchingTank tank = new WatchingTank();
        FluidTestHandlers.put(helper.absolutePos(tankPos), tank);
        WatchingBattery battery = new WatchingBattery(1_000_000);
        FluidTestHandlers.putEnergy(helper.absolutePos(tankPos), battery);
        helper.setBlock(tankPos, Blocks.OAK_SIGN.defaultBlockState());
        BlockPos intoPos = new BlockPos(5, 3, 2);
        FluidTestHandlers.Tank into = new FluidTestHandlers.Tank();
        FluidTestHandlers.put(helper.absolutePos(intoPos), into);
        WatchingBattery intoBattery = new WatchingBattery(0);
        FluidTestHandlers.putEnergy(helper.absolutePos(intoPos), intoBattery);
        helper.setBlock(intoPos, Blocks.OAK_SIGN.defaultBlockState());
        universalLine(helper, new BlockPos(2, 3, 2));
        // Keep in the battery: the energy turn reads how much it holds before moving anything.
        data(helper, new BlockPos(2, 3, 2)).applySetting(Direction.WEST, PipeDataBlockEntity.SETTING_KEEP, 1_000,
                PipeKind.ENERGY_RES);
        int opened = NetworkTestAccess.groupsOpened();
        int lookups = FluidTestHandlers.energyLookupsInGroup;
        int[] stacks = {0};
        helper.onEachTick(() -> {
            for (int n = 0; n < 3; n++) {
                stacks[0] += total(sinks[n]) / 64;
                sinks[n].clearContent();
                fill(sources[n]); // keeps every network moving a stack per tick
            }
        });
        helper.runAfterDelay(40, () -> {
            FluidTestHandlers.remove(helper.absolutePos(tankPos));
            FluidTestHandlers.remove(helper.absolutePos(intoPos));
            int roots = NetworkTestAccess.groupsOpened() - opened;
            helper.assertTrue(stacks[0] >= 60, "Only " + stacks[0] + " stacks moved");
            helper.assertTrue(roots > 0 && roots * 2 <= stacks[0], stacks[0] + " stacks took " + roots
                    + " shared roots (should be about one per tick, not one per transfer)");
            helper.assertTrue(tank.askedInGroup == 0, "The tank was asked " + tank.askedInGroup
                    + " times while a shared root was open");
            helper.assertTrue(into.getFluidAmount() > 0, "No fluid moved");
            int energyInGroup = battery.askedInGroup + intoBattery.askedInGroup
                    + FluidTestHandlers.energyLookupsInGroup - lookups;
            helper.assertTrue(energyInGroup == 0, "The batteries (or their capability code) were asked " + energyInGroup
                    + " times while a shared root was open");
            helper.assertTrue(intoBattery.getAmountAsLong() > 0, "No energy moved");
            helper.succeed();
        });
    }

    // ---------------------------------------------------------------- helpers

    /** Another mod's tank (full of water) that notes every call made while a shared root is open. */
    private static final class WatchingTank extends FluidTestHandlers.Tank {
        int askedInGroup;

        WatchingTank() {
            set(0, FluidResource.of(Fluids.WATER), 1_000_000);
        }

        private void look() {
            if (NetworkTestAccess.groupOpen()) {
                askedInGroup++;
            }
        }

        @Override
        public FluidResource getResource(int index) {
            look();
            return super.getResource(index);
        }

        @Override
        public long getAmountAsLong(int index) {
            look();
            return super.getAmountAsLong(index);
        }

        @Override
        public int insert(int index, FluidResource resource, int amount, TransactionContext transaction) {
            look();
            return super.insert(index, resource, amount, transaction);
        }

        @Override
        public int extract(int index, FluidResource resource, int amount, TransactionContext transaction) {
            look();
            return super.extract(index, resource, amount, transaction);
        }
    }

    /** Another mod's battery that notes every call made while a shared root is open. */
    private static final class WatchingBattery extends SimpleEnergyHandler {
        int askedInGroup;

        WatchingBattery(int energy) {
            super(1_000_000, 1_000_000, 1_000_000, energy);
        }

        private void look() {
            if (NetworkTestAccess.groupOpen()) {
                askedInGroup++;
            }
        }

        @Override
        public long getAmountAsLong() {
            look();
            return super.getAmountAsLong();
        }

        @Override
        public int insert(int amount, TransactionContext transaction) {
            look();
            return super.insert(amount, transaction);
        }

        @Override
        public int extract(int amount, TransactionContext transaction) {
            look();
            return super.extract(amount, transaction);
        }
    }

    /** Three universal pipes east of first, pulling west at first (diamond). */
    private static void universalLine(GameTestHelper helper, BlockPos first) {
        for (int i = 0; i < 3; i++) {
            helper.setBlock(first.east(i), ModBlocks.UNIVERSAL_PIPE.get().defaultBlockState());
        }
        for (int i = 0; i < 3; i++) {
            BasePipeBlock.refreshArms(helper.getLevel(), helper.absolutePos(first.east(i)));
        }
        pull(helper, first, DIAMOND);
    }

    /** Another mod's storage (a plain journaled one) that notes every call made while a shared root is open. */
    private static final class Watching extends ItemStacksResourceHandler {
        int askedInGroup;

        Watching(int slots) {
            super(slots);
        }

        private void look() {
            if (NetworkTestAccess.groupOpen()) {
                askedInGroup++;
            }
        }

        @Override
        public ItemResource getResource(int index) {
            look();
            return super.getResource(index);
        }

        @Override
        public long getAmountAsLong(int index) {
            look();
            return super.getAmountAsLong(index);
        }

        @Override
        public int insert(int index, ItemResource resource, int amount, TransactionContext transaction) {
            look();
            return super.insert(index, resource, amount, transaction);
        }

        @Override
        public int extract(int index, ItemResource resource, int amount, TransactionContext transaction) {
            look();
            return super.extract(index, resource, amount, transaction);
        }

        int total() {
            int total = 0;
            for (int i = 0; i < size(); i++) {
                total += super.getAmountAsInt(i);
            }
            return total;
        }
    }

    /**
     * One network for the same-result test at row z: source chest, three pipes, a chest at the end and a barrel beside
     * the middle pipe (on the outer side of the row), both nearly full.
     */
    private static Container[] mixedNetwork(GameTestHelper helper, int z) {
        BlockPos sourcePos = new BlockPos(1, 1, z);
        Container source = chest(helper, sourcePos);
        Item[] kinds = {Items.COBBLESTONE, Items.DIAMOND_SWORD, Items.SAND, Items.DIRT, Items.ENDER_PEARL};
        int[] counts = {64, 1, 64, 33, 16, 20, 1, 9, 64, 64, 3, 64, 50, 1, 7};
        for (int i = 0; i < counts.length; i++) {
            source.setItem(i, new ItemStack(kinds[i % kinds.length], counts[i]));
        }
        Container chest = chest(helper, new BlockPos(5, 1, z));
        for (int i = 0; i < 24; i++) {
            chest.setItem(i, new ItemStack(Items.STONE, 64));
        }
        chest.setItem(24, new ItemStack(Items.COBBLESTONE, 30));
        BlockPos barrelPos = new BlockPos(3, 1, z == 1 ? 0 : 4);
        helper.setBlock(barrelPos, Blocks.BARREL.defaultBlockState());
        Container barrel = (Container) helper.getLevel().getBlockEntity(helper.absolutePos(barrelPos));
        for (int i = 0; i < 24; i++) {
            barrel.setItem(i, new ItemStack(Items.GRAVEL, 64));
        }
        barrel.setItem(24, new ItemStack(Items.SAND, 50));
        line(helper, sourcePos.east(), 3);
        pull(helper, sourcePos.east(), NETHER_STAR);
        roundRobin(helper, sourcePos.east());
        return new Container[]{source, chest, barrel};
    }

    private static Container chest(GameTestHelper helper, BlockPos pos) {
        helper.setBlock(pos, Blocks.CHEST.defaultBlockState());
        return (Container) helper.getLevel().getBlockEntity(helper.absolutePos(pos));
    }

    private static void fill(Container chest) {
        for (int i = 0; i < STACKS; i++) {
            chest.setItem(i, new ItemStack(FILL[i % 3], 64));
        }
    }

    private static void table(GameTestHelper helper, BlockPos pos, ItemStacksResourceHandler inventory) {
        SwitchableInventory.setHandler(helper.absolutePos(pos), inventory);
        helper.setBlock(pos, Blocks.ENCHANTING_TABLE.defaultBlockState());
    }

    private static int total(Container container) {
        int total = 0;
        for (int i = 0; i < container.getContainerSize(); i++) {
            total += container.getItem(i).getCount();
        }
        return total;
    }

    private static int sum(Container[] containers) {
        int sum = 0;
        for (Container container : containers) {
            sum += total(container);
        }
        return sum;
    }

    private static void line(GameTestHelper helper, BlockPos first, int length) {
        for (int i = 0; i < length; i++) {
            helper.setBlock(first.east(i), ModBlocks.ITEM_PIPE.get().defaultBlockState());
        }
        for (int i = 0; i < length; i++) {
            BasePipeBlock.refreshArms(helper.getLevel(), helper.absolutePos(first.east(i)));
        }
    }

    private static void pull(GameTestHelper helper, BlockPos pipe, int upgrade) {
        BasePipeBlock.setPullSidesForTest(helper.getLevel(), helper.absolutePos(pipe),
                1 << Direction.WEST.get3DDataValue());
        data(helper, pipe).setUpgradeLevel(Direction.WEST, upgrade);
    }

    private static void roundRobin(GameTestHelper helper, BlockPos pipe) {
        data(helper, pipe).applySetting(Direction.WEST, PipeDataBlockEntity.SETTING_DISTRIBUTION,
                Distribution.ROUND_ROBIN.ordinal(), PipeKind.ITEMS);
    }

    private static PipeDataBlockEntity data(GameTestHelper helper, BlockPos pipe) {
        if (helper.getLevel().getBlockEntity(helper.absolutePos(pipe)) instanceof PipeDataBlockEntity data) {
            return data;
        }
        throw new IllegalStateException("No pipe settings at " + pipe);
    }

    private static int itemsOnGround(GameTestHelper helper) {
        AABB area = new AABB(Vec3.atLowerCornerOf(helper.absolutePos(BlockPos.ZERO)),
                Vec3.atLowerCornerOf(helper.absolutePos(new BlockPos(9, 4, 5))));
        return helper.getLevel().getEntitiesOfClass(ItemEntity.class, area).size();
    }
}
