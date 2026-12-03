package com.daisychain.gametest;

import com.daisychain.Daisychain;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.fml.loading.FMLEnvironment;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.capabilities.RegisterCapabilitiesEvent;
import net.neoforged.neoforge.fluids.FluidStack;
import net.neoforged.neoforge.server.ServerLifecycleHooks;
import net.neoforged.neoforge.transfer.ResourceHandler;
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

    private FluidTestHandlers() {
    }

    /** The sign at pos (absolute) offers handler. Set before pipes are placed next to it. */
    static void put(BlockPos pos, ResourceHandler<FluidResource> handler) {
        AT.put(pos.immutable(), handler);
    }

    static void remove(BlockPos pos) {
        AT.remove(pos);
    }

    @SubscribeEvent
    public static void register(RegisterCapabilitiesEvent event) {
        if (FMLEnvironment.isProduction()) {
            return;
        }
        event.registerBlockEntity(Capabilities.Fluid.BLOCK, BlockEntityType.SIGN,
                (sign, side) -> AT.get(sign.getBlockPos()));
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
     * Promises to take everything (simulation) and really takes only half. 26.1: a simulation is a transaction that is
     * rolled back, which a handler can't tell from a real move, so this takes everything the first time it is asked in
     * a tick (the pipes' look before moving) and half every later time in that tick (the real fill, and any put-back).
     * The 1.21.1 pipes still ask that way through NeoForge's legacy wrapper; the transfer rewrite asks once, in one
     * transaction, and this tank must be rethought then.
     */
    static final class TakesHalf extends Tank {
        private long askedTick = -1;
        /** How often it took only half (the put-back case the tests are about). */
        int halved;

        @Override
        public int insert(int index, FluidResource resource, int amount, TransactionContext transaction) {
            long tick = ServerLifecycleHooks.getCurrentServer().getTickCount();
            if (tick != askedTick) {
                askedTick = tick;
                return super.insert(index, resource, amount, transaction);
            }
            if (amount > 1) {
                halved++;
            }
            return super.insert(index, resource, amount / 2, transaction);
        }
    }
}
