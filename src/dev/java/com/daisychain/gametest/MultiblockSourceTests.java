package com.daisychain.gametest;

import com.daisychain.Daisychain;
import com.daisychain.block.BasePipeBlock;
import com.daisychain.block.PipeKind;
import com.daisychain.compat.Chemicals;
import com.daisychain.network.CapCache;
import com.daisychain.network.NetworkManager;
import com.daisychain.network.SideStatus;
import com.daisychain.registry.ModBlocks;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraftforge.common.capabilities.ForgeCapabilities;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;

/**
 * Step F106: a pull side next to a Mekanism multiblock that is still forming. Mekanism's thermal evaporation valve
 * offers no fluid handler until its tower has formed (a few ticks after it is placed or its chunk loads), then tells
 * its neighbors once. The pipe had already looked, found nothing and gone to sleep; when woken by that one notice it
 * looked again inside the source cache's 20-tick "nothing here" window, still saw nothing and slept for good.
 * Uses Mekanism's own plant (the More Thermal Evaporation valves share its base class). Skips without Mekanism.
 */
@GameTestHolder(Daisychain.MOD_ID)
@PrefixGameTestTemplate(false)
public final class MultiblockSourceTests {
    private static final String EMPTY = "empty";
    /** The valve, on the tower's east wall (middle layer), and the pulling pipe east of it. */
    private static final BlockPos VALVE = new BlockPos(3, 2, 1);
    private static final BlockPos PIPE = new BlockPos(4, 2, 1);

    private MultiblockSourceTests() {
    }

    @GameTest(template = EMPTY, timeoutTicks = 120)
    public static void pullSideWakesWhenTowerForms(GameTestHelper helper) {
        if (!Chemicals.mekanismLoaded()) {
            helper.succeed();
            return;
        }
        Block casing = block("thermal_evaporation_block");
        Block controller = block("thermal_evaporation_controller");
        Block valve = block("thermal_evaporation_valve");
        helper.assertTrue(casing != Blocks.AIR && controller != Blocks.AIR && valve != Blocks.AIR,
                "Setup: Mekanism has no thermal evaporation blocks");
        // 4 x 3 x 4 tower: full floor, walls two high, open 2 x 2 middle (Mekanism's smallest plant).
        for (int y = 1; y <= 3; y++) {
            for (int x = 0; x <= 3; x++) {
                for (int z = 0; z <= 3; z++) {
                    boolean inside = x >= 1 && x <= 2 && z >= 1 && z <= 2;
                    if (y == 1 || !inside) {
                        helper.setBlock(new BlockPos(x, y, z), casing.defaultBlockState());
                    }
                }
            }
        }
        helper.setBlock(new BlockPos(1, 2, 0), controller.defaultBlockState());
        helper.setBlock(VALVE, valve.defaultBlockState());
        // Fluid pipe pulling from the valve, a cauldron to send to.
        helper.setBlock(PIPE, ModBlocks.FLUID_PIPE.get().defaultBlockState());
        helper.setBlock(PIPE.east(), Blocks.CAULDRON.defaultBlockState());
        BasePipeBlock.refreshArms(helper.getLevel(), helper.absolutePos(PIPE));
        BasePipeBlock.setPullSidesForTest(helper.getLevel(), helper.absolutePos(PIPE),
                1 << Direction.WEST.get3DDataValue());
        boolean[] sleptWhileForming = {false};
        helper.onEachTick(() -> {
            if (!formed(helper) && status(helper) == SideStatus.NO_SOURCE) {
                sleptWhileForming[0] = true;
            }
        });
        helper.succeedWhen(() -> {
            helper.assertTrue(formed(helper), "The tower hasn't formed (valve offers no fluid handler)");
            helper.assertTrue(status(helper) != SideStatus.NO_SOURCE,
                    "The tower formed but the pull side still sleeps with nothing to pull from");
            helper.assertTrue(sleptWhileForming[0], "Setup: the side never slept while the tower was forming");
        });
    }

    private static boolean formed(GameTestHelper helper) {
        return CapCache.has(helper.getLevel(), helper.absolutePos(VALVE), Direction.EAST,
                ForgeCapabilities.FLUID_HANDLER);
    }

    private static int status(GameTestHelper helper) {
        NetworkManager manager = NetworkManager.getExisting(helper.getLevel());
        return manager == null ? SideStatus.STARTING
                : manager.sideStatus(helper.absolutePos(PIPE), Direction.WEST, PipeKind.FLUIDS);
    }

    private static Block block(String name) {
        return BuiltInRegistries.BLOCK.get(new ResourceLocation("mekanism", name));
    }
}
