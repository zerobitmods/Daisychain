package com.daisychain.gametest;

import com.daisychain.block.BasePipeBlock;
import com.daisychain.block.SideState;
import com.daisychain.registry.ModBlocks;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTestHelper;

/**
 * 26.1 port (step P4): the energy test that needs Mekanism's API (MekanismTestKit), moved out of EnergyStartTests so it
 * can stay out of the 26.1 build with the gas tests until Mekanism ships for 26.1 (build.gradle excludes this file).
 * Unchanged from 1.21.1 otherwise; add it back to DevGameTests.HOLDERS with the gas tests.
 */
public final class MekanismEnergyTests {
    private static final String EMPTY = "empty";

    private MekanismEnergyTests() {
    }

    private static SideState side(GameTestHelper helper, BlockPos pos, Direction direction) {
        return helper.getBlockState(pos).getValue(BasePipeBlock.propertyFor(direction));
    }

    /**
     * Step 203: a Mekanism heat generator that is already full (it sat next to lava before the pipe came) starts as a
     * pull side. Mekanism's generators say they take energy too and refuse it; a full one can't be told apart from a
     * full battery by what it answers, so they are named in daisychain:energy_auto_pull. Its output face is its north.
     */
    @GameTest(template = EMPTY, timeoutTicks = 40)
    public static void fullMekanismGeneratorStartsAsPull(GameTestHelper helper) {
        if (!com.daisychain.compat.Chemicals.mekanismLoaded()) {
            helper.succeed();
            return;
        }
        BlockPos pipe = new BlockPos(3, 1, 2);
        BlockPos generator = pipe.south(); // its north (output) face touches the pipe
        helper.setBlock(generator, net.minecraft.core.registries.BuiltInRegistries.BLOCK.get(
                net.minecraft.resources.Identifier.fromNamespaceAndPath("mekanismgenerators", "heat_generator"))
                .defaultBlockState());
        helper.assertTrue(MekanismTestKit.fillEnergy(helper.getLevel(), helper.absolutePos(generator)),
                "Setup: couldn't fill the generator");
        net.neoforged.neoforge.energy.IEnergyStorage output = helper.getLevel().getCapability(
                net.neoforged.neoforge.capabilities.Capabilities.EnergyStorage.BLOCK, helper.absolutePos(generator),
                Direction.NORTH);
        helper.assertTrue(output != null && output.getEnergyStored() == output.getMaxEnergyStored()
                && output.receiveEnergy(1_000, true) == 0, "Setup: the generator isn't full and refusing");
        helper.setBlock(pipe, ModBlocks.ENERGY_PIPE.get().defaultBlockState());
        BasePipeBlock.refreshArms(helper.getLevel(), helper.absolutePos(pipe));
        helper.startSequence()
                .thenIdle(3)
                .thenExecute(() -> helper.assertTrue(side(helper, pipe, Direction.SOUTH) == SideState.EXTRACT,
                        "The side on the full generator didn't start as a pull side: " + side(helper, pipe, Direction.SOUTH)))
                .thenSucceed();
    }
}
