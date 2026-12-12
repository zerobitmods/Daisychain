package com.daisychain.gametest;

import com.daisychain.config.DaisychainConfig;
import com.daisychain.network.TrustCache;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.storage.loot.BuiltInLootTables;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.transfer.ResourceHandler;
import net.neoforged.neoforge.transfer.item.ItemResource;
import net.neoforged.neoforge.transfer.item.ItemStacksResourceHandler;

/**
 * Which item handlers can safely share a transaction. Vanilla containers are checked through their capability,
 * and the standard NeoForge handler is checked directly, including its config and revocation rules.
 */
public final class TrustTests {
    private static final String EMPTY = "empty";
    private static final BlockPos AT = new BlockPos(2, 1, 2);

    private TrustTests() {
    }

    /** Single chests (plain and trapped), barrels, hoppers, dispensers and droppers are trusted. */
    @GameTest(template = EMPTY, timeoutTicks = 20)
    public static void plainVanillaContainersAreTrusted(GameTestHelper helper) {
        Block[] plain = {Blocks.CHEST, Blocks.TRAPPED_CHEST, Blocks.COPPER_CHEST, Blocks.BARREL, Blocks.HOPPER,
                Blocks.DISPENSER, Blocks.DROPPER};
        for (int i = 0; i < plain.length; i++) {
            BlockPos pos = new BlockPos(1 + i, 1, 1);
            helper.setBlock(pos, plain[i].defaultBlockState());
            helper.assertTrue(trusted(helper, new TrustCache(), pos), plain[i] + " should be trusted");
        }
        helper.succeed();
    }

    /** Furnaces and shulker boxes (sided wrappers), double chests and other mods' handlers are not. */
    @GameTest(template = EMPTY, timeoutTicks = 20)
    public static void otherHandlersAreNotTrusted(GameTestHelper helper) {
        helper.setBlock(new BlockPos(1, 1, 1), Blocks.FURNACE.defaultBlockState());
        helper.setBlock(new BlockPos(2, 1, 1), Blocks.SHULKER_BOX.defaultBlockState());
        helper.assertFalse(trusted(helper, new TrustCache(), new BlockPos(1, 1, 1)), "A furnace is trusted");
        helper.assertFalse(trusted(helper, new TrustCache(), new BlockPos(2, 1, 1)), "A shulker box is trusted");
        doubleChest(helper, new BlockPos(1, 1, 3));
        helper.assertFalse(trusted(helper, new TrustCache(), new BlockPos(1, 1, 3)), "Half a double chest is trusted");
        helper.assertFalse(trusted(helper, new TrustCache(), new BlockPos(2, 1, 3)), "Half a double chest is trusted");
        BlockPos table = new BlockPos(4, 1, 3);
        SwitchableInventory.setHandler(helper.absolutePos(table), new TestInventories.Counting(9));
        helper.setBlock(table, Blocks.ENCHANTING_TABLE.defaultBlockState());
        boolean modded = trusted(helper, new TrustCache(), table);
        SwitchableInventory.set(helper.absolutePos(table), false);
        helper.assertFalse(modded, "Another mod's handler is trusted");
        helper.succeed();
    }

    @GameTest(template = EMPTY, timeoutTicks = 20, batch = "standardHandlerConfig")
    public static void standardHandlerTrustFollowsConfigAndIdentity(GameTestHelper helper) {
        var cache = new TrustCache();
        var pos = helper.absolutePos(AT);
        var level = helper.getLevel();
        var inventory = new ItemStacksResourceHandler(1024);
        boolean before = DaisychainConfig.GROUP_STANDARD_ITEM_MOVES.get();
        try {
            DaisychainConfig.GROUP_STANDARD_ITEM_MOVES.set(true);
            helper.assertTrue(cache.trusted(level, pos, inventory), "Standard storage should be eligible");
            DaisychainConfig.GROUP_STANDARD_ITEM_MOVES.set(false);
            helper.assertFalse(cache.trusted(level, pos, inventory), "Cached storage ignored the switch");
            DaisychainConfig.GROUP_STANDARD_ITEM_MOVES.set(true);
            helper.assertTrue(cache.trusted(level, pos, inventory), "Storage stayed disabled");
            cache.revoke();
            helper.assertFalse(cache.trusted(level, pos, inventory), "Revoked storage was trusted again");
            helper.assertFalse(cache.trusted(level, pos, new ItemStacksResourceHandler(1024) {}),
                    "Even an empty subclass must stay isolated");
            helper.assertTrue(cache.trusted(level, pos, new ItemStacksResourceHandler(1024)),
                    "A replacement did not get its own check");
        } finally {
            DaisychainConfig.GROUP_STANDARD_ITEM_MOVES.set(before);
        }
        helper.succeed();
    }

    /** A chest whose loot table hasn't been rolled yet isn't trusted (rolling it runs loot code); once rolled, it is. */
    @GameTest(template = EMPTY, timeoutTicks = 20)
    public static void chestWithLootTableIsTrustedOnceOpened(GameTestHelper helper) {
        helper.setBlock(AT, Blocks.CHEST.defaultBlockState());
        ChestBlockEntity chest = (ChestBlockEntity) helper.getBlockEntity(AT, ChestBlockEntity.class);
        TrustCache cache = new TrustCache();
        helper.assertTrue(trusted(helper, cache, AT), "An empty chest isn't trusted");
        chest.setLootTable(BuiltInLootTables.SIMPLE_DUNGEON);
        helper.assertFalse(trusted(helper, cache, AT), "A chest with a loot table waiting is trusted");
        chest.unpackLootTable(null);
        helper.assertTrue(trusted(helper, cache, AT), "A chest whose loot was rolled isn't trusted again");
        helper.succeed();
    }

    /** A single chest that becomes half of a double chest stops being trusted, even through the handler it had. */
    @GameTest(template = EMPTY, timeoutTicks = 20)
    public static void chestThatBecomesDoubleIsNoLongerTrusted(GameTestHelper helper) {
        helper.setBlock(AT, Blocks.CHEST.defaultBlockState());
        TrustCache cache = new TrustCache();
        ResourceHandler<ItemResource> single = handler(helper, AT);
        helper.assertTrue(cache.trusted(helper.getLevel(), helper.absolutePos(AT), single), "A single chest isn't trusted");
        doubleChest(helper, AT);
        helper.assertFalse(cache.trusted(helper.getLevel(), helper.absolutePos(AT), single),
                "The old handler of a chest that became double is still trusted");
        helper.assertFalse(trusted(helper, cache, AT), "Half a double chest is trusted");
        helper.succeed();
    }

    /** A block replaced by another is proved again: barrel (trusted), then furnace (not), then barrel (trusted). */
    @GameTest(template = EMPTY, timeoutTicks = 20)
    public static void replacedBlockIsProvedAgain(GameTestHelper helper) {
        TrustCache cache = new TrustCache();
        helper.setBlock(AT, Blocks.BARREL.defaultBlockState());
        helper.assertTrue(trusted(helper, cache, AT), "A barrel isn't trusted");
        helper.setBlock(AT, Blocks.FURNACE.defaultBlockState());
        helper.assertFalse(trusted(helper, cache, AT), "A furnace put in a barrel's place is trusted");
        helper.setBlock(AT, Blocks.BARREL.defaultBlockState());
        helper.assertTrue(trusted(helper, cache, AT), "A new barrel isn't trusted");
        helper.succeed();
    }

    /** A revoked handler stays untrusted; a new block there (a new handler) is proved again. */
    @GameTest(template = EMPTY, timeoutTicks = 20)
    public static void revokedHandlerStaysUntrusted(GameTestHelper helper) {
        TrustCache cache = new TrustCache();
        helper.setBlock(AT, Blocks.BARREL.defaultBlockState());
        helper.assertTrue(trusted(helper, cache, AT), "A barrel isn't trusted");
        cache.revoke();
        helper.assertFalse(trusted(helper, cache, AT), "A revoked barrel is trusted");
        helper.assertFalse(trusted(helper, cache, AT), "A revoked barrel is trusted when asked again");
        helper.setBlock(AT, Blocks.AIR.defaultBlockState());
        helper.setBlock(AT, Blocks.BARREL.defaultBlockState());
        helper.assertTrue(trusted(helper, cache, AT), "A new barrel in its place isn't trusted");
        helper.succeed();
    }

    // ---------------------------------------------------------------- helpers

    private static ResourceHandler<ItemResource> handler(GameTestHelper helper, BlockPos pos) {
        return helper.getLevel().getCapability(Capabilities.Item.BLOCK, helper.absolutePos(pos), Direction.UP);
    }

    private static boolean trusted(GameTestHelper helper, TrustCache cache, BlockPos pos) {
        return cache.trusted(helper.getLevel(), helper.absolutePos(pos), handler(helper, pos));
    }

    /** A double chest facing north: pos (left half) and pos.east() (right half). */
    private static void doubleChest(GameTestHelper helper, BlockPos pos) {
        BlockState chest = Blocks.CHEST.defaultBlockState().setValue(ChestBlock.FACING, Direction.NORTH);
        helper.setBlock(pos, chest.setValue(ChestBlock.TYPE, ChestType.LEFT));
        helper.setBlock(pos.east(), chest.setValue(ChestBlock.TYPE, ChestType.RIGHT));
    }
}
