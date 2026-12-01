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
}
