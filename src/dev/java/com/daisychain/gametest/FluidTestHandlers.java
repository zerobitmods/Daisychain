package com.daisychain.gametest;

import com.daisychain.Daisychain;
import com.daisychain.network.NetworkManager;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.fml.loading.FMLEnvironment;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.capabilities.RegisterCapabilitiesEvent;
import net.neoforged.neoforge.fluids.FluidStack;
import net.neoforged.neoforge.transfer.ResourceHandler;
import net.neoforged.neoforge.transfer.energy.EnergyHandler;
import net.neoforged.neoforge.transfer.fluid.FluidResource;
import net.neoforged.neoforge.transfer.fluid.FluidStacksResourceHandler;
import net.neoforged.neoforge.transfer.transaction.TransactionContext;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Step 186: development game only (never in a real modpack). Signs offer whatever fluid handler a test puts at their
 * position (none elsewhere), so a test can build awkward tanks: one that only gives, one that takes half of what it
 * promised.
 * <p>
 * 26.1 port (step P4): the tanks are NeoForge 26.1 ResourceHandlers (FluidStacksResourceHandler, one tank).
 */
@EventBusSubscriber(modid = Daisychain.MOD_ID)
public final class FluidTestHandlers {
    private static final Map<BlockPos, ResourceHandler<FluidResource>> AT = new ConcurrentHashMap<>();
    /** Step P62: signs can offer energy too (another mod's battery), and lookups made inside a shared root are counted. */
    private static final Map<BlockPos, EnergyHandler> ENERGY_AT = new ConcurrentHashMap<>();
    static int energyLookupsInGroup;

    private FluidTestHandlers() {
    }

    /** The sign at pos (absolute) offers handler. Set before pipes are placed next to it. */
    static void put(BlockPos pos, ResourceHandler<FluidResource> handler) {
        AT.put(pos.immutable(), handler);
    }

    static void remove(BlockPos pos) {
        AT.remove(pos);
        ENERGY_AT.remove(pos);
    }

    /** Step P62: the sign at pos (absolute) offers this energy storage. */
    static void putEnergy(BlockPos pos, EnergyHandler handler) {
        ENERGY_AT.put(pos.immutable(), handler);
    }

    @SubscribeEvent
    public static void register(RegisterCapabilitiesEvent event) {
        if (FMLEnvironment.isProduction()) {
            return;
        }
        event.registerBlockEntity(Capabilities.Fluid.BLOCK, BlockEntityType.SIGN,
                (sign, side) -> AT.get(sign.getBlockPos()));
        event.registerBlockEntity(Capabilities.Energy.BLOCK, BlockEntityType.SIGN, (sign, side) -> {
            EnergyHandler handler = ENERGY_AT.get(sign.getBlockPos());
            if (handler != null && NetworkManager.groupOpenForTest()) {
                energyLookupsInGroup++; // step P62: another mod's capability code ran inside the shared root
            }
            return handler;
        });
    }

    /** One tank of 1,000,000 mB (what 1.21.1's FluidTank(1_000_000) was here). */
    static class Tank extends FluidStacksResourceHandler {
        Tank() {
            super(1, 1_000_000);
        }

        int getFluidAmount() {
            return getAmountAsInt(0);
        }
    }

    /** A tank that gives what it holds but never takes anything back (like a machine's output tank). */
    static final class GiveOnly extends Tank {
        GiveOnly(FluidStack contents) {
            set(0, FluidResource.of(contents), contents.getAmount());
        }

        @Override
        public int insert(int index, FluidResource resource, int amount, TransactionContext transaction) {
            return 0;
        }
    }

    /**
     * Takes half of every insert, rounded up. On 26.1 one insert is the whole move, so this is a destination that
     * takes less than it is offered; the rest has to stay in the source or go somewhere that takes it.
     */
    static final class TakesHalf extends Tank {
        /** How often it took less than it was offered. */
        int halved;

        @Override
        public int insert(int index, FluidResource resource, int amount, TransactionContext transaction) {
            int half = (amount + 1) / 2;
            if (half < amount) {
                halved++;
            }
            return super.insert(index, resource, half, transaction);
        }
    }
}
