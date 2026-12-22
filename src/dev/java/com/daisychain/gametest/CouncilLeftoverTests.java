package com.daisychain.gametest;

import com.daisychain.Daisychain;
import com.daisychain.block.BasePipeBlock;
import com.daisychain.block.PipeDataBlockEntity;
import com.daisychain.registry.ModBlocks;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.AABB;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;

/**
 * Steps 192+ (Forge F115+): leftovers from the 2026-11-30 council review. Each test failed on the code before its step.
 */
@GameTestHolder(Daisychain.MOD_ID)
@PrefixGameTestTemplate(false)
public final class CouncilLeftoverTests {
    private static final String EMPTY = "empty";

    private CouncilLeftoverTests() {
    }

    /**
     * Step 192 (council finding 4): /setblock (or a building tool) puts the same pipe down over one with an upgrade and
     * a cover, without its settings. The upgrade and the facade drop instead of vanishing with the block entity.
     */
    @GameTest(template = EMPTY, timeoutTicks = 40)
    public static void sameBlockReplaceDropsUpgradeAndCover(GameTestHelper helper) {
        BlockPos chest = new BlockPos(1, 1, 2);
        BlockPos pipe = new BlockPos(2, 1, 2);
        helper.setBlock(chest, Blocks.CHEST.defaultBlockState());
        helper.setBlock(pipe, ModBlocks.ITEM_PIPE.get().defaultBlockState());
        BlockPos at = helper.absolutePos(pipe);
        BasePipeBlock.refreshArms(helper.getLevel(), at);
        BasePipeBlock.setPullSidesForTest(helper.getLevel(), at, 1 << Direction.WEST.get3DDataValue());
        if (!(helper.getLevel().getBlockEntity(at) instanceof PipeDataBlockEntity data)) {
            throw new IllegalStateException("Setup: no pipe settings");
        }
        data.setUpgradeLevel(Direction.WEST, 2);
        data.setCover(Blocks.STONE.defaultBlockState());
        helper.assertTrue(helper.getLevel().getBlockState(at).getValue(BasePipeBlock.HAS_DATA), "Setup: no data flag");
        helper.getLevel().setBlock(at, ModBlocks.ITEM_PIPE.get().defaultBlockState(), 3); // what /setblock does
        AABB area = new AABB(at).inflate(2);
        helper.runAfterDelay(2, () -> {
            int stacks = helper.getLevel().getEntitiesOfClass(ItemEntity.class, area).size();
            helper.assertTrue(stacks >= 2, "Dropped " + stacks + " item stacks (should be the upgrade and the facade)");
            helper.succeed();
        });
    }

    /**
     * Step 193 / F116 (council finding 11): energy pushed into an "Off with signal" pull side whose signal can't be read yet
     * (the pipe is within 2 blocks of a chunk that isn't loaded) is refused, as a pulled transfer already waits there.
     * Before, "unknown" counted as "no signal" and the push went through. Built far away at a chunk edge, like
     * RedstoneChunkTests, with only the near chunk loaded.
     */
    @GameTest(template = EMPTY, timeoutTicks = 200)
    public static void pushIntoOffWithSignalWaitsForSignal(GameTestHelper helper) {
        net.minecraft.server.level.ServerLevel level = helper.getLevel();
        net.minecraft.server.level.ServerChunkCache chunks = level.getChunkSource();
        net.minecraft.world.level.ChunkPos near = new net.minecraft.world.level.ChunkPos(-1500, 1400);
        int y = helper.absolutePos(BlockPos.ZERO).getY() + 2;
        BlockPos sink = new BlockPos(near.getMaxBlockX(), y, near.getMinBlockZ() + 8); // next chunk east: not loaded
        BlockPos pipe = sink.west();
        chunks.addRegionTicket(TICKET, near, 0, near);
        level.getChunk(near.x, near.z);
        int[] ticks = {0};
        boolean[] done = {false};
        Runnable close = () -> chunks.removeRegionTicket(TICKET, near, 0, near);
        helper.onEachTick(() -> {
            if (done[0]) {
                return;
            }
            ticks[0]++;
            if (com.daisychain.network.Loaded.chunk(level, near.x, near.z) == null) {
                if (ticks[0] > 150) {
                    done[0] = true;
                    close.run();
                    helper.fail("Test setup: the chunk didn't load");
                }
                return;
            }
            done[0] = true;
            int quiet = net.minecraft.world.level.block.Block.UPDATE_CLIENTS
                    | net.minecraft.world.level.block.Block.UPDATE_KNOWN_SHAPE;
            level.setBlock(sink, Blocks.LECTERN.defaultBlockState(), quiet); // counting dev sink
            level.setBlock(pipe, ModBlocks.energyPipes()[0].defaultBlockState(), 3);
            BasePipeBlock.refreshArms(level, pipe);
            BasePipeBlock.setPullSidesForTest(level, pipe, 1 << Direction.WEST.get3DDataValue());
            if (!(level.getBlockEntity(pipe) instanceof PipeDataBlockEntity data)) {
                close.run();
                helper.fail("Setup: no pipe settings");
                return;
            }
            data.applySetting(Direction.WEST, PipeDataBlockEntity.SETTING_REDSTONE,
                    com.daisychain.block.RedstoneMode.OFF_WITH_SIGNAL.ordinal(), com.daisychain.block.PipeKind.ENERGY_RES);
            net.minecraft.world.level.block.entity.BlockEntity pipeEntity = level.getBlockEntity(pipe);
            net.minecraftforge.energy.IEnergyStorage input = pipeEntity == null ? null : pipeEntity.getCapability(
                    net.minecraftforge.common.capabilities.ForgeCapabilities.ENERGY, Direction.WEST).resolve().orElse(null);
            int accepted = input == null ? -1 : input.receiveEnergy(1_000, false);
            close.run();
            helper.assertTrue(input instanceof com.daisychain.network.EnergyInput, "Setup: the side isn't a pull side taking pushes");
            helper.assertTrue(accepted == 0, "The push went through with the signal unknown (" + accepted + " FE)");
            helper.succeed();
        });
    }

    private static final net.minecraft.server.level.TicketType<net.minecraft.world.level.ChunkPos> TICKET =
            net.minecraft.server.level.TicketType.create("daisychain_council_test",
                    java.util.Comparator.comparingLong(net.minecraft.world.level.ChunkPos::toLong));

    /**
     * Step 194 / F117 (council finding 6): a paste put a diamond upgrade and a filter over an iron upgrade; the player no longer
     * has the iron one, so undo puts the settings back but leaves the diamond in place. Redo must still put the filter
     * back (before, it compared with the original "before" snapshot, saw a mismatch and skipped the side).
     */
    @GameTest(template = EMPTY, timeoutTicks = 40)
    public static void redoAfterUndoWithoutOldUpgrade(GameTestHelper helper) {
        net.minecraft.server.level.ServerLevel level = helper.getLevel();
        BlockPos at = helper.absolutePos(new BlockPos(2, 1, 2));
        helper.setBlock(new BlockPos(1, 1, 2), Blocks.CHEST.defaultBlockState());
        helper.setBlock(new BlockPos(2, 1, 2), ModBlocks.ITEM_PIPE.get().defaultBlockState());
        BasePipeBlock.refreshArms(level, at);
        BasePipeBlock.setPullSidesForTest(level, at, 1 << Direction.WEST.get3DDataValue());
        PipeDataBlockEntity data = (PipeDataBlockEntity) level.getBlockEntity(at);
        data.setUpgradeLevel(Direction.WEST, 1); // iron
        net.minecraft.nbt.CompoundTag before = data.copySide(Direction.WEST, false, level.registryAccess());
        // The paste: diamond + a diamond in the filter.
        data.setUpgradeLevel(Direction.WEST, 3);
        data.setFilterEntry(Direction.WEST, 0, new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.DIAMOND),
                false, com.daisychain.block.PipeKind.ITEMS);
        net.minecraft.nbt.CompoundTag after = data.copySide(Direction.WEST, false, level.registryAccess());
        // A fake player: a server player with an empty inventory and no connection (no packets, no highlights).
        net.minecraft.server.level.ServerPlayer player = net.minecraftforge.common.util.FakePlayerFactory.get(level,
                new com.mojang.authlib.GameProfile(java.util.UUID.randomUUID(), "daisychain_test"));
        player.getAbilities().mayBuild = true;
        String pipeId = net.minecraft.core.registries.BuiltInRegistries.BLOCK.getKey(ModBlocks.ITEM_PIPE.get()).toString();
        com.daisychain.item.CopierSessions.of(player.getUUID()).record(new com.daisychain.item.CopierSessions.SideChange(
                at, Direction.WEST, false, before, 1, after, null), level.dimension(), pipeId, 1024);
        com.daisychain.item.SettingsCopierItem.undo(player, 0); // the player has no iron upgrade: diamond stays
        helper.assertTrue(data.upgradeLevel(Direction.WEST) == 3, "Setup: undo took the diamond back without an iron one");
        com.daisychain.item.SettingsCopierItem.redo(player);
        net.minecraft.nbt.CompoundTag now = data.copySide(Direction.WEST, false, level.registryAccess());
        com.daisychain.item.CopierSessions.remove(player.getUUID());
        helper.assertTrue(now.equals(after), "Redo skipped the side (the filter wasn't put back)");
        helper.succeed();
    }

    /**
     * Step 195 / F118 (council finding 3): a source slot that offers cobblestone but hands over dirt when really asked. The
     * dirt goes back into the source (no filter ever checked it); none reaches the chest.
     */
    @GameTest(template = EMPTY, timeoutTicks = 80)
    public static void sourceGivingAnotherItemIsRefused(GameTestHelper helper) {
        BlockPos table = new BlockPos(1, 1, 2);
        BlockPos chest = new BlockPos(3, 1, 2);
        net.minecraftforge.items.ItemStackHandler lying = new net.minecraftforge.items.ItemStackHandler(2) {
            {
                setStackInSlot(0, new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.COBBLESTONE, 64));
            }

            @Override
            public net.minecraft.world.item.ItemStack extractItem(int slot, int amount, boolean simulate) {
                net.minecraft.world.item.ItemStack out = super.extractItem(slot, amount, simulate);
                return simulate || out.isEmpty() ? out
                        : new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.DIRT, out.getCount());
            }
        };
        SwitchableInventory.setHandler(helper.absolutePos(table), lying);
        helper.setBlock(table, Blocks.ENCHANTING_TABLE.defaultBlockState());
        helper.setBlock(chest, Blocks.CHEST.defaultBlockState());
        BlockPos pipe = helper.absolutePos(new BlockPos(2, 1, 2));
        helper.setBlock(new BlockPos(2, 1, 2), ModBlocks.ITEM_PIPE.get().defaultBlockState());
        BasePipeBlock.refreshArms(helper.getLevel(), pipe);
        BasePipeBlock.setPullSidesForTest(helper.getLevel(), pipe, 1 << Direction.WEST.get3DDataValue());
        PipeDataBlockEntity data = (PipeDataBlockEntity) helper.getLevel().getBlockEntity(pipe);
        data.setUpgradeLevel(Direction.WEST, 3);
        // The chest's side only lets cobblestone in.
        data.setFilterEntry(Direction.EAST, 0, new net.minecraft.world.item.ItemStack(net.minecraft.world.item.Items.COBBLESTONE),
                true, com.daisychain.block.PipeKind.ITEMS);
        helper.runAfterDelay(40, () -> {
            int dirtInChest = 0;
            int inChest = 0;
            if (helper.getLevel().getBlockEntity(helper.absolutePos(chest))
                    instanceof net.minecraft.world.level.block.entity.ChestBlockEntity c) {
                for (int i = 0; i < c.getContainerSize(); i++) {
                    inChest += c.getItem(i).getCount();
                    if (c.getItem(i).is(net.minecraft.world.item.Items.DIRT)) {
                        dirtInChest += c.getItem(i).getCount();
                    }
                }
            }
            int inSource = lying.getStackInSlot(0).getCount() + lying.getStackInSlot(1).getCount();
            SwitchableInventory.set(helper.absolutePos(table), false);
            helper.assertTrue(dirtInChest == 0, dirtInChest + " dirt got past a cobblestone-only filter");
            helper.assertTrue(inSource + inChest == 64, "Items lost or made: " + (inSource + inChest) + " (should be 64)");
            helper.succeed();
        });
    }

    /**
     * Step 196 / F119 (council finding 14): /daisychain lag's line for a network that only moved chemicals says how
     * much, not "moved nothing" (chemicals were measured but left out of the report).
     */
    @GameTest(template = EMPTY)
    public static void lagReportCountsChemicals(GameTestHelper helper) {
        long[] moved = new long[com.daisychain.block.PipeKind.RESOURCE_COUNT];
        moved[com.daisychain.block.PipeKind.CHEMICALS] = 40_000; // 4,000 mB/s over 10 s
        String text = com.daisychain.network.LagProbe.movedText(moved, 10, 200);
        helper.assertFalse(text.contains("moved nothing"), "A gas network read: " + text);
        helper.assertTrue(text.contains("of chemicals"), "No chemicals in: " + text);
        helper.succeed();
    }
}
