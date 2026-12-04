package com.daisychain.block;

import com.mojang.serialization.MapCodec;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.Level;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.fluids.CauldronFluidContent;

/** Fluid pipe: connects to other fluid pipes and to any block that exposes a fluid handler. */
public final class FluidPipeBlock extends BasePipeBlock {

    public static final MapCodec<FluidPipeBlock> CODEC = simpleCodec(FluidPipeBlock::new);

    public FluidPipeBlock(Properties properties) {
        super(properties);
    }

    @Override
    public MapCodec<FluidPipeBlock> codec() {
        return CODEC;
    }

    @Override
    public PipeKind kind() {
        return PipeKind.FLUID;
    }

    @Override
    protected boolean canConnectToBlock(Level level, BlockPos targetPos, Direction targetSide) {
        if (isCauldron(level, targetPos)) {
            return true;
        }
        return level.getCapability(Capabilities.Fluid.BLOCK, targetPos, targetSide) != null;
    }

    /**
     * Step P13: true for every block NeoForge treats as a cauldron. NeoForge gives each of them a fluid handler, always,
     * so the answer is known without asking (asking builds a new handler object each time). A cauldron rewrites its
     * block several times per fill or drain on 26.1, and the pipe next to it re-checks its side every time.
     */
    static boolean isCauldron(Level level, BlockPos pos) {
        return CauldronFluidContent.getForBlock(level.getBlockState(pos).getBlock()) != null;
    }
}
