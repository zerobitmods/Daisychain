package com.daisychain.block;

import com.mojang.serialization.MapCodec;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.Level;
import net.neoforged.neoforge.capabilities.Capabilities;

/**
 * Universal pipe (step 33): carries items, fluids and energy at once. Connects to other universal pipes and to any
 * block that exposes an item handler, a fluid handler or an energy storage.
 */
public final class UniversalPipeBlock extends BasePipeBlock {

    public static final MapCodec<UniversalPipeBlock> CODEC = simpleCodec(UniversalPipeBlock::new);

    public UniversalPipeBlock(Properties properties) {
        super(properties);
    }

    @Override
    public MapCodec<UniversalPipeBlock> codec() {
        return CODEC;
    }

    @Override
    public PipeKind kind() {
        return PipeKind.UNIVERSAL;
    }

    @Override
    protected boolean canConnectToBlock(Level level, BlockPos targetPos, Direction targetSide) {
        return FluidPipeBlock.isCauldron(level, targetPos) // step P13: known without asking
                || level.getCapability(Capabilities.Item.BLOCK, targetPos, targetSide) != null
                || level.getCapability(Capabilities.Fluid.BLOCK, targetPos, targetSide) != null
                || level.getCapability(Capabilities.Energy.BLOCK, targetPos, targetSide) != null
                || com.daisychain.compat.Chemicals.hasHandler(level, targetPos, targetSide); // step 176
    }
}
