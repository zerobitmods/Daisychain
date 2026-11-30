package com.daisychain.gametest;

import com.daisychain.Daisychain;
import com.daisychain.block.BasePipeBlock;
import com.daisychain.command.StressTestEnergy;
import com.daisychain.registry.ModBlocks;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LayeredCauldronBlock;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.phys.AABB;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;

/**
 * Step F109 (port of 185): a destination whose handler accepts in simulation and throws on the real insert (ThrowingHandlers), next
 * to a normal one. Nothing may be lost or made, the server tick must go on (before step F109 the exception went up
 * through the level tick), and once the throwing block is left alone everything reaches the normal destination.
 * Layout along row 2: source (1,1,2), pipes x 2..4 pulling west, normal destination (5,1,2); the throwing block sits
 * south of the middle pipe (3,1,3), so it is the nearest destination and is tried first.
 */
@GameTestHolder(Daisychain.MOD_ID)
@PrefixGameTestTemplate(false)
public final class HandlerFailureTests {
    private static final String EMPTY = "empty";
    private static final BlockPos SOURCE = new BlockPos(1, 1, 2);
    private static final BlockPos NORMAL = new BlockPos(5, 1, 2);
    private static final BlockPos THROWING = new BlockPos(3, 1, 3);

    private HandlerFailureTests() {
    }

    private static void line(GameTestHelper helper, Block pipe, Block throwing) {
        BlockPos at = helper.absolutePos(THROWING);
        ThrowingHandlers.on(at);
        helper.setBlock(THROWING, throwing.defaultBlockState());
        for (int x = 2; x <= 4; x++) {
            helper.setBlock(new BlockPos(x, 1, 2), pipe.defaultBlockState());
        }
        for (int x = 2; x <= 4; x++) {
            BasePipeBlock.refreshArms(helper.getLevel(), helper.absolutePos(new BlockPos(x, 1, 2)));
        }
        BasePipeBlock.setPullSidesForTest(helper.getLevel(), helper.absolutePos(new BlockPos(2, 1, 2)),
                1 << Direction.WEST.get3DDataValue());
    }

    private static int count(GameTestHelper helper, BlockPos pos) {
        int total = 0;
        if (helper.getLevel().getBlockEntity(helper.absolutePos(pos)) instanceof ChestBlockEntity chest) {
            for (int i = 0; i < chest.getContainerSize(); i++) {
                total += chest.getItem(i).getCount();
            }
        }
        return total;
    }

    @GameTest(template = EMPTY, timeoutTicks = 200)
    public static void throwingItemDestinationLosesNothing(GameTestHelper helper) {
        int before = ThrowingHandlers.ITEMS_THROWN.get();
        helper.setBlock(SOURCE, Blocks.CHEST.defaultBlockState());
        if (helper.getLevel().getBlockEntity(helper.absolutePos(SOURCE)) instanceof ChestBlockEntity chest) {
            chest.setItem(0, new ItemStack(Items.COBBLESTONE, 64));
        }
        helper.setBlock(NORMAL, Blocks.CHEST.defaultBlockState());
        line(helper, ModBlocks.ITEM_PIPE.get(), Blocks.CONDUIT);
        AABB area = new AABB(helper.absolutePos(BlockPos.ZERO).getCenter(), helper.absolutePos(new BlockPos(7, 4, 5)).getCenter());
        helper.onEachTick(() -> {
            int total = count(helper, SOURCE) + count(helper, NORMAL);
            if (total != 64 || !helper.getLevel().getEntitiesOfClass(ItemEntity.class, area).isEmpty()) {
                helper.fail("Cobblestone in the chests: " + total + " (should be 64), none on the ground");
            }
        });
        helper.succeedWhen(() -> {
            helper.assertTrue(ThrowingHandlers.ITEMS_THROWN.get() > before, "The throwing destination was never tried");
            helper.assertTrue(count(helper, NORMAL) == 64, "The normal chest has " + count(helper, NORMAL));
            ThrowingHandlers.off(helper.absolutePos(THROWING));
        });
    }

    @GameTest(template = EMPTY, timeoutTicks = 200)
    public static void throwingFluidDestinationLosesNothing(GameTestHelper helper) {
        int before = ThrowingHandlers.FLUIDS_THROWN.get();
        helper.setBlock(SOURCE, Blocks.WATER_CAULDRON.defaultBlockState().setValue(LayeredCauldronBlock.LEVEL, 3));
        helper.setBlock(NORMAL, Blocks.CAULDRON.defaultBlockState());
        line(helper, ModBlocks.FLUID_PIPE.get(), Blocks.BEACON);
        helper.succeedWhen(() -> {
            helper.assertTrue(ThrowingHandlers.FLUIDS_THROWN.get() > before, "The throwing destination was never tried");
            helper.assertBlockPresent(Blocks.CAULDRON, SOURCE);
            helper.assertBlockPresent(Blocks.WATER_CAULDRON, NORMAL);
            ThrowingHandlers.off(helper.absolutePos(THROWING));
        });
    }

    @GameTest(template = EMPTY, timeoutTicks = 200)
    public static void throwingEnergyDestinationKeepsOthersFed(GameTestHelper helper) {
        int before = ThrowingHandlers.ENERGY_THROWN.get();
        helper.setBlock(SOURCE, Blocks.DAYLIGHT_DETECTOR.defaultBlockState()); // endless dev source
        helper.setBlock(NORMAL, Blocks.LECTERN.defaultBlockState()); // counting dev sink
        line(helper, ModBlocks.energyPipes()[0], Blocks.WHITE_BANNER);
        long[] fedAtThrow = {-1};
        helper.succeedWhen(() -> {
            helper.assertTrue(ThrowingHandlers.ENERGY_THROWN.get() > before, "The throwing destination was never tried");
            long fed = StressTestEnergy.received(helper.getLevel().getBlockEntity(helper.absolutePos(NORMAL)));
            if (fedAtThrow[0] < 0) {
                fedAtThrow[0] = fed;
            }
            helper.assertTrue(fed > fedAtThrow[0], "The lectern got nothing after the banner threw");
            ThrowingHandlers.off(helper.absolutePos(THROWING));
        });
    }
}
