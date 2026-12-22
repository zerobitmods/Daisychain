package com.daisychain.compat.jade;

import com.daisychain.Daisychain;
import com.daisychain.block.EnergyPipeBlock;
import com.daisychain.block.BasePipeBlock;
import com.daisychain.block.PipeDataBlockEntity;
import com.daisychain.block.PipeKind;
import com.daisychain.config.UpgradeSpeeds;
import com.daisychain.item.UpgradeItem;
import com.daisychain.network.SideStatus;
import com.daisychain.registry.ModItems;
import java.util.Locale;
import net.minecraft.ChatFormatting;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import snownee.jade.api.BlockAccessor;
import snownee.jade.api.IBlockComponentProvider;
import snownee.jade.api.ITooltip;
import snownee.jade.api.config.IPluginConfig;

/**
 * Jade: the status (step 108), upgrade and top speed of the pull side you're looking at. Client only; the status comes
 * from the server (PipeNetworkDataProvider), the rest is already synced to the client (side settings, upgrades and the
 * server's speed config).
 */
public enum PipeInfoProvider implements IBlockComponentProvider {
    INSTANCE;

    private static final Identifier UID = Identifier.fromNamespaceAndPath(Daisychain.MOD_ID, "pipe");

    @Override
    public Identifier getUid() {
        return UID;
    }

    /**
     * Step 165: a redstone pipe: whether its line is on, and what the side you're looking at does (input or output).
     * Only the block state, which the client has.
     */
    private static void redstoneLine(ITooltip tooltip, BlockAccessor accessor, BlockState state) {
        boolean on = state.getValue(com.daisychain.block.RedstonePipeBlock.POWERED);
        tooltip.add(Component.translatable("jade.daisychain.redstone_line",
                Component.translatable(on ? "jade.daisychain.redstone_on" : "jade.daisychain.redstone_off")
                        .withStyle(on ? ChatFormatting.RED : ChatFormatting.DARK_GRAY))
                .withStyle(ChatFormatting.GRAY));
        Direction looked = BasePipeBlock.targetedSide(state, accessor.getPosition(), accessor.getHitResult());
        com.daisychain.block.SideState side = state.getValue(BasePipeBlock.propertyFor(looked));
        BlockState neighbor = accessor.getLevel().getBlockState(accessor.getPosition().relative(looked));
        String role = side == com.daisychain.block.SideState.EXTRACT ? "input"
                : side == com.daisychain.block.SideState.CONNECTED
                        && !(neighbor.getBlock() instanceof com.daisychain.block.RedstonePipeBlock) ? "output" : null;
        if (role != null) {
            tooltip.add(Component.translatable("jade.daisychain.redstone_side",
                    Component.translatable("message.daisychain.direction." + looked.getSerializedName()),
                    Component.translatable("message.daisychain.mode." + role)).withStyle(ChatFormatting.GRAY));
        }
    }

    @Override
    public void appendTooltip(ITooltip tooltip, BlockAccessor accessor, IPluginConfig config) {
        BlockState state = accessor.getBlockState();
        if (state.getBlock() instanceof com.daisychain.block.RedstonePipeBlock) {
            redstoneLine(tooltip, accessor, state); // step 165
            return;
        }
        if (!BasePipeBlock.isResourcePipe(state)) {
            return;
        }
        Level level = accessor.getLevel();
        BlockPos pos = accessor.getPosition();
        Direction looked = BasePipeBlock.targetedSide(state, pos, accessor.getHitResult());
        var pipe = BasePipeBlock.getData(level,pos,state);
        if (pipe != null && pipe.channels(looked) != null) {
            var face = pipe.channels(looked);
            CompoundTag result = accessor.getServerData();
            boolean active = !face.paused() && face.enabled() != 0 && result.getBooleanOr("ChannelActive", false)
                    && result.getIntOr("ChannelSide", -1) == looked.get3DDataValue();
            String role = face.mixed() ? "jade.daisychain.channels.mixed"
                    : face.pulls() != 0 ? "jade.daisychain.channels.extract"
                    : face.enabled() != 0 ? "jade.daisychain.channels.insert" : "jade.daisychain.channels.none";
            tooltip.add(Component.translatable(role).append(" · ").append(Component.translatable(
                    active ? "jade.daisychain.channels.active" : "jade.daisychain.channels.inactive")));
            return;
        }
        if (!BasePipeBlock.isPullSide(level, pos, state, looked)) {
            return; // only pull sides move things, so only they have a status, an upgrade and a speed
        }
        CompoundTag server = accessor.getServerData();
        if (server.contains(PipeNetworkDataProvider.STATUS)) {
            int status = SideStatus.valid(server.getByteOr(PipeNetworkDataProvider.STATUS, (byte) 0));
            tooltip.add(Component.translatable("jade.daisychain.status",
                    Component.translatable("screen.daisychain.status." + SideStatus.name(status))
                            .withStyle(style -> style.withColor(SideStatus.color(status))))
                    .withStyle(ChatFormatting.GRAY));
        }
        if (state.getBlock() instanceof EnergyPipeBlock energy) {
            // Step 84: energy pipes have no upgrades; their speed comes from their tier. Step 85: and from the routes
            // on their network, which only the server knows (PipeNetworkDataProvider).
            if (UpgradeSpeeds.available()) {
                if (server.contains(PipeNetworkDataProvider.BEST)) {
                    int machines = server.getIntOr(PipeNetworkDataProvider.MACHINES, 0);
                    if (machines == 0) {
                        tooltip.add(Component.translatable("jade.daisychain.no_machines").withStyle(ChatFormatting.GRAY));
                        return;
                    }
                    int best = server.getByteOr(PipeNetworkDataProvider.BEST, (byte) 0);
                    int slowest = server.getByteOr(PipeNetworkDataProvider.SLOWEST, (byte) 0);
                    tooltip.add(Component.translatable("jade.daisychain.network_speed", energySpeed(best))
                            .withStyle(ChatFormatting.GRAY));
                    if (slowest < best) {
                        tooltip.add(Component.translatable("jade.daisychain.slowest_route", energySpeed(slowest))
                                .withStyle(ChatFormatting.GRAY));
                    }
                } else {
                    tooltip.add(Component.translatable("jade.daisychain.pipe_speed", energySpeed(energy.tier()))
                            .withStyle(ChatFormatting.GRAY));
                }
            }
            return;
        }
        PipeDataBlockEntity data = BasePipeBlock.getData(level, pos, state);
        int upgrade = data == null ? 0 : data.upgradeLevel(looked);
        tooltip.add(upgradeAndSpeed(BasePipeBlock.kindOf(state), upgrade).withStyle(ChatFormatting.GRAY));
        if (server.contains(PipeNetworkDataProvider.MOVED)) {
            tooltip.add(recentlyMoved(BasePipeBlock.kindOf(state), server.getLongArray(PipeNetworkDataProvider.MOVED).orElse(new long[0]))
                    .withStyle(ChatFormatting.GRAY));
        }
    }

    /** Step 200: "Last 10 s: 640 items, 2,000 mB", only for what this pipe carries; "nothing moved" if it was idle. */
    private static MutableComponent recentlyMoved(PipeKind kind, long[] moved) {
        String[] keys = new String[PipeKind.RESOURCE_COUNT];
        keys[PipeKind.ITEMS] = "jade.daisychain.moved.items";
        keys[PipeKind.FLUIDS] = "jade.daisychain.moved.fluids";
        keys[PipeKind.ENERGY_RES] = "jade.daisychain.moved.energy";
        keys[PipeKind.CHEMICALS] = "jade.daisychain.moved.chemicals";
        MutableComponent parts = Component.empty();
        boolean any = false;
        for (int resource = 0; resource < PipeKind.RESOURCE_COUNT && resource < moved.length; resource++) {
            if (!kind.carries(resource) || moved[resource] <= 0) {
                continue;
            }
            if (any) {
                parts.append(", ");
            }
            parts.append(Component.translatable(keys[resource], number(moved[resource])));
            any = true;
        }
        return Component.translatable("jade.daisychain.moved", any ? parts
                : Component.translatable("jade.daisychain.moved.nothing"));
    }

    private static Component upgradeName(int level) {
        UpgradeItem item = ModItems.upgradeFor(level);
        return item == null ? Component.translatable("jade.daisychain.no_upgrade") : item.getName(item.getDefaultInstance());
    }

    /** "Gold Upgrade · up to 64 items/s" (universal pipes list all three resources). */
    private static MutableComponent upgradeAndSpeed(PipeKind kind, int level) {
        MutableComponent line = Component.empty().append(upgradeName(level));
        if (!UpgradeSpeeds.available()) {
            return line;
        }
        MutableComponent speeds = Component.empty();
        boolean first = true;
        if (kind.carries(PipeKind.ITEMS)) {
            long perSecond = Math.round(UpgradeSpeeds.items(level) * 20.0 / UpgradeSpeeds.interval(level));
            speeds.append(Component.translatable("jade.daisychain.speed.items", number(perSecond)));
            first = false;
        }
        if (kind.carries(PipeKind.FLUIDS)) {
            long perSecond = Math.round(UpgradeSpeeds.fluidMb(level) * 20.0 / UpgradeSpeeds.fluidInterval(level));
            if (!first) {
                speeds.append(", ");
            }
            speeds.append(Component.translatable("jade.daisychain.speed.fluids", number(perSecond)));
            first = false;
        }
        if (kind.carries(PipeKind.CHEMICALS) && com.daisychain.compat.Chemicals.mekanismLoaded()) { // 173 gas, 176 universal
            long perSecond = Math.round(UpgradeSpeeds.chemicalMb(level) * 20.0 / UpgradeSpeeds.chemicalInterval(level));
            if (!first) {
                speeds.append(", ");
            }
            speeds.append(Component.translatable("jade.daisychain.speed.chemicals", number(perSecond)));
            first = false;
        }
        if (kind.carries(PipeKind.ENERGY_RES)) {
            long perTick = UpgradeSpeeds.energyFe(level) / Math.max(1, UpgradeSpeeds.energyInterval(level));
            if (!first) {
                speeds.append(", ");
            }
            speeds.append(Component.translatable("jade.daisychain.speed.energy", number(perTick)));
        }
        return line.append(" · ").append(Component.translatable("jade.daisychain.up_to", speeds));
    }

    /** "100,000 FE/t" for an energy tier (UpgradeSpeeds levels). */
    private static Component energySpeed(int tier) {
        int level = Math.max(0, Math.min(5, tier));
        long perTick = UpgradeSpeeds.energyFe(level) / Math.max(1, UpgradeSpeeds.energyInterval(level));
        return Component.translatable("jade.daisychain.speed.energy", number(perTick));
    }

    private static String number(long value) {
        return String.format(Locale.ROOT, "%,d", value);
    }
}
