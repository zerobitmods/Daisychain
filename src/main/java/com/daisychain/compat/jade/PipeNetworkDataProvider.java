package com.daisychain.compat.jade;

import com.daisychain.Daisychain;
import com.daisychain.block.EnergyPipeBlock;
import com.daisychain.block.BasePipeBlock;
import com.daisychain.block.PipeKind;
import com.daisychain.network.NetworkManager;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;
import snownee.jade.api.BlockAccessor;
import snownee.jade.api.IServerDataProvider;

/**
 * Step 85 (zerobit): Jade, server side. For the pull side you're looking at, sends its status (step 108, SideStatus) and,
 * on energy pipes, the route tiers its network speed comes from (worked out when the network was built, so this is a
 * few lookups). Only runs while someone looks at a pull side, about 4 times a second.
 */
public enum PipeNetworkDataProvider implements IServerDataProvider<BlockAccessor> {
    INSTANCE;

    static final String BEST = "DaisychainBestRoute";
    static final String SLOWEST = "DaisychainSlowestRoute";
    static final String MACHINES = "DaisychainMachines";
    static final String STATUS = "DaisychainStatus";
    /** Step 200: what the side moved in the last 10 s, one long per resource (items, mB, FE, mB of chemicals). */
    static final String MOVED = "DaisychainMoved";
    private static final ResourceLocation UID = ResourceLocation.fromNamespaceAndPath(Daisychain.MOD_ID, "pipe_network");

    @Override
    public ResourceLocation getUid() {
        return UID;
    }

    @Override
    public boolean shouldRequestData(BlockAccessor accessor) {
        BlockState state = accessor.getBlockState();
        if (!BasePipeBlock.isResourcePipe(state)) { // step 161: no pull sides on redstone pipes
            return false;
        }
        Direction looked = BasePipeBlock.targetedSide(state, accessor.getPosition(), accessor.getHitResult());
        var pipe = BasePipeBlock.getData(accessor.getLevel(),accessor.getPosition(),state);
        return (pipe != null && pipe.channels(looked) != null) || BasePipeBlock.isPullSide(accessor.getLevel(), accessor.getPosition(), state, looked);
    }

    @Override
    public void appendServerData(CompoundTag data, BlockAccessor accessor) {
        BlockState state = accessor.getBlockState();
        if (!(accessor.getLevel() instanceof ServerLevel level) || !BasePipeBlock.isResourcePipe(state)) {
            return;
        }
        BlockPos pos = accessor.getPosition();
        Direction looked = BasePipeBlock.targetedSide(state, pos, accessor.getHitResult());
        var pipe = BasePipeBlock.getData(level,pos,state);
        if (pipe != null && pipe.channels(looked) != null) {
            data.putBoolean("ChannelActive",pipe.channels(looked).active(level.getGameTime()));
            data.putInt("ChannelSide",looked.get3DDataValue());
            return;
        }
        if (!BasePipeBlock.isPullSide(level, pos, state, looked)) {
            return;
        }
        NetworkManager manager = NetworkManager.get(level);
        data.putByte(STATUS, (byte) manager.sideStatus(pos, looked, -1));
        if (!(state.getBlock() instanceof EnergyPipeBlock)) {
            long[] moved = new long[PipeKind.RESOURCE_COUNT];
            boolean known = true;
            for (int resource = 0; resource < PipeKind.RESOURCE_COUNT; resource++) {
                moved[resource] = manager.recentlyMoved(pos, looked, resource);
                known &= moved[resource] >= 0;
            }
            if (known) {
                data.putLongArray(MOVED, moved);
            }
        }
        if (!(state.getBlock() instanceof EnergyPipeBlock)) {
            return;
        }
        int[] summary = manager.routeSummary(pos);
        if (summary == null) {
            return;
        }
        data.putByte(BEST, (byte) summary[0]);
        data.putByte(SLOWEST, (byte) summary[1]);
        data.putInt(MACHINES, summary[2]);
    }
}
