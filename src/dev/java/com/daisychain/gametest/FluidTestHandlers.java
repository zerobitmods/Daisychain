package com.daisychain.gametest;

import com.daisychain.Daisychain;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.SignBlockEntity;
import net.minecraftforge.common.capabilities.Capability;
import net.minecraftforge.common.capabilities.ForgeCapabilities;
import net.minecraftforge.common.capabilities.ICapabilityProvider;
import net.minecraftforge.common.util.LazyOptional;
import net.minecraftforge.event.AttachCapabilitiesEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.energy.IEnergyStorage;
import net.minecraftforge.fluids.FluidStack;
import net.minecraftforge.fluids.capability.IFluidHandler;
import net.minecraftforge.fluids.capability.templates.FluidTank;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.loading.FMLEnvironment;

import javax.annotation.Nullable;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Step F110 (port of 186 / 190): development game only (never in a real modpack). Signs offer whatever fluid handler a
 * test puts at their position (none elsewhere), so a test can build awkward tanks: one that only gives, one that takes
 * half of what it promised.
 */
@Mod.EventBusSubscriber(modid = Daisychain.MOD_ID, bus = Mod.EventBusSubscriber.Bus.FORGE)
public final class FluidTestHandlers {
    private static final ResourceLocation ID = new ResourceLocation(Daisychain.MOD_ID, "fluid_test_handlers");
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
    public static void attach(AttachCapabilitiesEvent<BlockEntity> event) {
        if (FMLEnvironment.production || !(event.getObject() instanceof SignBlockEntity sign)) {
            return;
        }
        event.addCapability(ID, new ICapabilityProvider() {
            @Override
            public <T> LazyOptional<T> getCapability(Capability<T> capability, @Nullable Direction side) {
                IEnergyStorage storage = ENERGY_AT.get(sign.getBlockPos());
                if (capability == ForgeCapabilities.ENERGY && storage != null) {
                    return LazyOptional.of(() -> storage).cast();
                }
                IFluidHandler handler = AT.get(sign.getBlockPos());
                if (capability != ForgeCapabilities.FLUID_HANDLER || handler == null) {
                    return LazyOptional.empty();
                }
                return LazyOptional.of(() -> handler).cast();
            }
        });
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

    /** Step F136: gives what it holds and throws when anything is put back into it. */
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
            FluidStack half = resource.copy();
            half.setAmount(resource.getAmount() / 2);
            return super.fill(half, action);
        }
    }
}
