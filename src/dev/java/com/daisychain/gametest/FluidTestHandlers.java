package com.daisychain.gametest;

import com.daisychain.Daisychain;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.fml.loading.FMLEnvironment;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.capabilities.RegisterCapabilitiesEvent;
import net.neoforged.neoforge.energy.IEnergyStorage;
import net.neoforged.neoforge.fluids.FluidStack;
import net.neoforged.neoforge.fluids.capability.IFluidHandler;
import net.neoforged.neoforge.fluids.capability.templates.FluidTank;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Step 186: development game only (never in a real modpack). Signs offer whatever fluid handler a test puts at their
 * position (none elsewhere), so a test can build awkward tanks: one that only gives, one that takes half of what it
 * promised.
 */
@EventBusSubscriber(modid = Daisychain.MOD_ID, bus = EventBusSubscriber.Bus.MOD)
public final class FluidTestHandlers {
    private static final Map<BlockPos, IFluidHandler> AT = new ConcurrentHashMap<>();
    /** Signs can offer energy too (another mod's battery). */
    private static final Map<BlockPos, IEnergyStorage> ENERGY_AT = new ConcurrentHashMap<>();

    private FluidTestHandlers() {
    }

    /** The sign at pos (absolute) offers handler. Set before pipes are placed next to it. */
    static void put(BlockPos pos, IFluidHandler handler) {
        AT.put(pos.immutable(), handler);
    }

    static void remove(BlockPos pos) {
        AT.remove(pos);
        ENERGY_AT.remove(pos);
    }

    /** The sign at pos (absolute) offers this energy storage. */
    static void putEnergy(BlockPos pos, IEnergyStorage storage) {
        ENERGY_AT.put(pos.immutable(), storage);
    }

    @SubscribeEvent
    public static void register(RegisterCapabilitiesEvent event) {
        if (FMLEnvironment.production) {
            return;
        }
        event.registerBlockEntity(Capabilities.FluidHandler.BLOCK, BlockEntityType.SIGN,
                (sign, side) -> AT.get(sign.getBlockPos()));
        event.registerBlockEntity(Capabilities.EnergyStorage.BLOCK, BlockEntityType.SIGN,
                (sign, side) -> ENERGY_AT.get(sign.getBlockPos()));
    }

    /** A tank that gives what it holds but never takes anything back (like a machine's output tank). */
    static final class GiveOnly extends FluidTank {
        GiveOnly(FluidStack contents) {
            super(1_000_000);
            setFluid(contents.copy());
        }

        @Override
        public int fill(FluidStack resource, FluidAction action) {
            return 0;
        }
    }

    /** Step 217: gives what it holds and throws when anything is put back into it. */
    static final class ThrowsBack extends FluidTank {
        ThrowsBack(FluidStack contents) {
            super(1_000_000);
            setFluid(contents.copy());
        }

        @Override
        public int fill(FluidStack resource, FluidAction action) {
            throw new IllegalStateException("Daisychain test: this tank throws when given fluid");
        }
    }

    /** Promises to take everything (simulation) and really takes only half. */
    static final class TakesHalf extends FluidTank {
        TakesHalf() {
            super(1_000_000);
        }

        @Override
        public int fill(FluidStack resource, FluidAction action) {
            if (action.simulate()) {
                return resource.getAmount();
            }
            return super.fill(resource.copyWithAmount(resource.getAmount() / 2), action);
        }
    }
}
