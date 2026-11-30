package com.daisychain.gametest;

import com.daisychain.Daisychain;
import com.daisychain.block.BasePipeBlock;
import com.daisychain.block.RedstonePipeBlock;
import com.daisychain.network.Loaded;
import com.daisychain.network.RedstoneLines;
import com.daisychain.registry.ModBlocks;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.RedstoneLampBlock;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

import java.util.Comparator;

/**
 * Step 183: redstone lines at the edge of the loaded world. Like ChunkTicketTests, these build far away from the other
 * tests, in chunks kept by tickets of their own, and never read a chunk without a ticket through the level.
 */
@GameTestHolder(Daisychain.MOD_ID)
@PrefixGameTestTemplate(false)
public final class RedstoneChunkTests {
    private static final String EMPTY = "empty";
    private static final TicketType<ChunkPos> TICKET =
            TicketType.create("daisychain_redstone_test", Comparator.comparingLong(ChunkPos::toLong));

    private RedstoneChunkTests() {
    }

    /**
     * A line runs from a lamp in the near chunk through the middle chunk into the far chunk, where a redstone block
     * powers its input. The far chunk loses its ticket (a player walked away; a chunk loader keeps the near end), then
     * gets it back. The near part must stay on all along: it can't see its input, so it keeps its state (before step
     * 183 it switched off, and switched on again when the far chunk came back: one pulse).
     */
    @GameTest(template = EMPTY, timeoutTicks = 600)
    public static void cutLineKeepsItsState(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        ServerChunkCache chunks = level.getChunkSource();
        ChunkPos near = new ChunkPos(-1300, 1400);
        ChunkPos far = new ChunkPos(near.x + 2, near.z);
        int y = helper.absolutePos(BlockPos.ZERO).getY() + 2;
        BlockPos lamp = new BlockPos(near.getMaxBlockX() - 1, y, near.getMinBlockZ() + 8);
        BlockPos nearPipe = lamp.east();
        int pipes = 18; // 1 in the near chunk, 16 through the middle, 1 in the far chunk
        BlockPos farPipe = nearPipe.east(pipes - 1);
        BlockPos source = farPipe.east();
        chunks.addRegionTicket(TICKET, near, 1, near);
        chunks.addRegionTicket(TICKET, far, 0, far);
        boolean[] farTicket = {true};
        Runnable close = () -> {
            if (farTicket[0]) {
                chunks.removeRegionTicket(TICKET, far, 0, far);
                farTicket[0] = false;
            }
            chunks.removeRegionTicket(TICKET, near, 1, near);
        };
        level.getChunk(near.x, near.z);
        level.getChunk(near.x + 1, near.z);
        level.getChunk(far.x, far.z);
        int[] stage = {0};
        int[] ticks = {0};
        int[] at = {0};
        helper.onEachTick(() -> {
            ticks[0]++;
            if (stage[0] == 0) {
                if (Loaded.chunk(level, near.x, near.z) != null && Loaded.chunk(level, near.x + 1, near.z) != null
                        && Loaded.chunk(level, far.x, far.z) != null) {
                    for (int i = -1; i <= pipes; i++) {
                        level.setBlock(nearPipe.east(i), Blocks.AIR.defaultBlockState(), 3);
                    }
                    level.setBlock(lamp, Blocks.REDSTONE_LAMP.defaultBlockState(), 3);
                    for (int i = 0; i < pipes; i++) {
                        level.setBlock(nearPipe.east(i), ModBlocks.REDSTONE_PIPE.get().defaultBlockState(), 3);
                    }
                    for (int i = 0; i < pipes; i++) {
                        BasePipeBlock.refreshArms(level, nearPipe.east(i));
                    }
                    BasePipeBlock.setPullSidesForTest(level, farPipe, 1 << Direction.EAST.get3DDataValue());
                    level.setBlock(source, Blocks.REDSTONE_BLOCK.defaultBlockState(), 3);
                    stage[0] = 1;
                } else if (ticks[0] > 200) {
                    close.run();
                    helper.fail("Test setup: the chunks didn't load");
                }
                return;
            }
            if (stage[0] >= 5) {
                return;
            }
            boolean lit = level.getBlockState(lamp).getValue(RedstoneLampBlock.LIT);
            boolean on = level.getBlockState(nearPipe).getValue(RedstonePipeBlock.POWERED);
            if (stage[0] == 1) {
                if (lit && on) {
                    chunks.removeRegionTicket(TICKET, far, 0, far); // the far chunk's player leaves
                    farTicket[0] = false;
                    stage[0] = 2;
                    at[0] = ticks[0];
                } else if (ticks[0] > 300) {
                    stage[0] = 5;
                    close.run();
                    helper.fail("Test setup: the lamp never lit");
                }
                return;
            }
            if (!lit || !on) {
                int failedAt = stage[0];
                stage[0] = 5;
                close.run();
                helper.fail(failedAt == 2 ? "The near part switched off when the far chunk lost its ticket"
                        : "The near part switched off when the far chunk came back (a pulse)");
                return;
            }
            if (stage[0] == 2 && ticks[0] - at[0] >= 20) {
                if (Loaded.chunk(level, far.x, far.z) != null) {
                    stage[0] = 5;
                    close.run();
                    helper.fail("Test setup: the far chunk kept its ticket");
                    return;
                }
                chunks.addRegionTicket(TICKET, far, 0, far); // and comes back
                farTicket[0] = true;
                stage[0] = 3;
                at[0] = ticks[0];
            } else if (stage[0] == 3 && Loaded.chunk(level, far.x, far.z) != null) {
                stage[0] = 4;
                at[0] = ticks[0];
            } else if (stage[0] == 4 && ticks[0] - at[0] >= 20) {
                stage[0] = 5;
                close.run();
                helper.succeed();
            } else if (stage[0] == 3 && ticks[0] - at[0] > 200) {
                stage[0] = 5;
                close.run();
                helper.fail("Test setup: the far chunk didn't come back");
            }
        });
    }

    /**
     * An input side reads a solid block at the very edge of a loaded chunk whose neighbor chunk isn't loaded. Reading a
     * solid block's signal asks its neighbors, so the line must not read it then: it would load the chunk next door.
     */
    @GameTest(template = EMPTY, timeoutTicks = 200)
    public static void inputReadLoadsNoChunk(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        ServerChunkCache chunks = level.getChunkSource();
        ChunkPos near = new ChunkPos(-1400, 1400);
        int y = helper.absolutePos(BlockPos.ZERO).getY() + 2;
        BlockPos stone = new BlockPos(near.getMaxBlockX(), y, near.getMinBlockZ() + 8); // its east neighbor: next chunk
        BlockPos pipe = stone.west();
        BlockPos lamp = pipe.west();
        chunks.addRegionTicket(TICKET, near, 0, near); // the near chunk only; the one east of it stays not loaded
        level.getChunk(near.x, near.z);
        int[] ticks = {0};
        int[] stage = {0};
        Runnable close = () -> chunks.removeRegionTicket(TICKET, near, 0, near);
        helper.onEachTick(() -> {
            ticks[0]++;
            if (stage[0] == 0) {
                if (Loaded.chunk(level, near.x, near.z) == null) {
                    if (ticks[0] > 150) {
                        stage[0] = 2;
                        close.run();
                        helper.fail("Test setup: the chunk didn't load");
                    }
                    return;
                }
                if (chunks.getChunkNow(near.x + 1, near.z) != null) {
                    stage[0] = 2;
                    close.run();
                    helper.fail("Test setup: the chunk east of the test is already loaded");
                    return;
                }
                // Only placements without block or shape updates next to the edge: those read the next chunk. And the
                // pipe is set up before the stone is there: vanilla's BlockEntity.setChanged looks at the neighbors and,
                // through a solid block, one further (into the next chunk) with no loaded check. An earlier run's
                // blocks may still be here, so the stone goes first.
                int quiet = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE;
                level.setBlock(stone, Blocks.AIR.defaultBlockState(), quiet);
                level.setBlock(pipe, Blocks.AIR.defaultBlockState(), quiet);
                level.setBlock(lamp, Blocks.REDSTONE_LAMP.defaultBlockState(), quiet);
                level.setBlock(pipe, ModBlocks.REDSTONE_PIPE.get().defaultBlockState(), 3);
                BasePipeBlock.refreshArms(level, pipe);
                BasePipeBlock.setPullSidesForTest(level, pipe, 1 << Direction.EAST.get3DDataValue());
                level.setBlock(stone, Blocks.STONE.defaultBlockState(), quiet);
                RedstoneLines.get(level).markDirty(pipe); // read the input (now the stone) at the end of this tick
                stage[0] = 1;
                ticks[0] = 0;
            } else if (stage[0] == 1) {
                // Checked every tick: a chunk loaded by a read gets only a one-tick ticket and soon drops again.
                if (chunks.getChunkNow(near.x + 1, near.z) != null) {
                    stage[0] = 2;
                    close.run();
                    helper.fail("Reading the input loaded the chunk next to it");
                } else if (ticks[0] >= 10) {
                    stage[0] = 2;
                    close.run();
                    helper.succeed();
                }
            }
        });
    }
}
