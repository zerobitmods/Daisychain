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
}
