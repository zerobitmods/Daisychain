package com.daisychain.gametest;

import com.daisychain.Daisychain;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BannerBlockEntity;
import net.minecraft.world.level.block.entity.BeaconBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ConduitBlockEntity;
import net.minecraftforge.common.capabilities.Capability;
import net.minecraftforge.common.capabilities.ForgeCapabilities;
import net.minecraftforge.common.capabilities.ICapabilityProvider;
import net.minecraftforge.common.util.LazyOptional;
import net.minecraftforge.event.AttachCapabilitiesEvent;
import net.minecraftforge.energy.IEnergyStorage;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fluids.FluidStack;
import net.minecraftforge.fluids.capability.IFluidHandler;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.loading.FMLEnvironment;
import net.minecraftforge.items.IItemHandler;

import javax.annotation.Nullable;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Step F109 (port of 185): development game only (never in a real modpack). Handlers that accept everything in
 * simulation and throw on the real insert, like a buggy block from another mod: on conduits (items), beacons (fluids) and
 * banners (energy), only at positions a test switches on. Counts how often they threw, so a test can tell it really got
 * that far.
 */
@Mod.EventBusSubscriber(modid = Daisychain.MOD_ID, bus = Mod.EventBusSubscriber.Bus.FORGE)
public final class ThrowingHandlers {
    private static final ResourceLocation ID = new ResourceLocation(Daisychain.MOD_ID, "throwing_handlers");
    private static final Set<BlockPos> ON = ConcurrentHashMap.newKeySet();
    static final AtomicInteger ITEMS_THROWN = new AtomicInteger();
    static final AtomicInteger FLUIDS_THROWN = new AtomicInteger();
    static final AtomicInteger ENERGY_THROWN = new AtomicInteger();

    private ThrowingHandlers() {
    }

    /** Switches the throwing handler at pos (absolute) on. Set before the pipes are placed (they look for it then). */
    static void on(BlockPos pos) {
        ON.add(pos.immutable());
    }

    static void off(BlockPos pos) {
        ON.remove(pos);
    }

    private static RuntimeException thrown(AtomicInteger counter) {
        counter.incrementAndGet();
        return new IllegalStateException("test handler: throws on a real insert");
    }

    @SubscribeEvent
    public static void attach(AttachCapabilitiesEvent<BlockEntity> event) {
        BlockEntity be = event.getObject();
        if (FMLEnvironment.production
                || !(be instanceof ConduitBlockEntity || be instanceof BeaconBlockEntity || be instanceof BannerBlockEntity)) {
            return;
        }
        LazyOptional<IItemHandler> items = LazyOptional.of(() -> ITEMS);
        LazyOptional<IFluidHandler> fluids = LazyOptional.of(() -> FLUIDS);
        LazyOptional<IEnergyStorage> energy = LazyOptional.of(() -> ENERGY);
        event.addCapability(ID, new ICapabilityProvider() {
            @Override
            public <T> LazyOptional<T> getCapability(Capability<T> capability, @Nullable Direction side) {
                if (!ON.contains(be.getBlockPos())) {
                    return LazyOptional.empty();
                }
                if (be instanceof ConduitBlockEntity && capability == ForgeCapabilities.ITEM_HANDLER) {
                    return items.cast();
                }
                if (be instanceof BeaconBlockEntity && capability == ForgeCapabilities.FLUID_HANDLER) {
                    return fluids.cast();
                }
                if (be instanceof BannerBlockEntity && capability == ForgeCapabilities.ENERGY) {
                    return energy.cast();
                }
                return LazyOptional.empty();
            }
        });
    }

    private static final IItemHandler ITEMS = new IItemHandler() {
        @Override
        public int getSlots() {
            return 1;
        }

        @Override
        public ItemStack getStackInSlot(int slot) {
            return ItemStack.EMPTY;
        }

        @Override
        public ItemStack insertItem(int slot, ItemStack stack, boolean simulate) {
            if (!simulate) {
                throw thrown(ITEMS_THROWN);
            }
            return ItemStack.EMPTY;
        }

        @Override
        public ItemStack extractItem(int slot, int amount, boolean simulate) {
            return ItemStack.EMPTY;
        }

        @Override
        public int getSlotLimit(int slot) {
            return 64;
        }

        @Override
        public boolean isItemValid(int slot, ItemStack stack) {
            return true;
        }
    };

    private static final IFluidHandler FLUIDS = new IFluidHandler() {
        @Override
        public int getTanks() {
            return 1;
        }

        @Override
        public FluidStack getFluidInTank(int tank) {
            return FluidStack.EMPTY;
        }

        @Override
        public int getTankCapacity(int tank) {
            return 1_000_000;
        }

        @Override
        public boolean isFluidValid(int tank, FluidStack stack) {
            return true;
        }

        @Override
        public int fill(FluidStack resource, FluidAction action) {
            if (action.execute()) {
                throw thrown(FLUIDS_THROWN);
            }
            return resource.getAmount();
        }

        @Override
        public FluidStack drain(FluidStack resource, FluidAction action) {
            return FluidStack.EMPTY;
        }

        @Override
        public FluidStack drain(int maxDrain, FluidAction action) {
            return FluidStack.EMPTY;
        }
    };

    private static final IEnergyStorage ENERGY = new IEnergyStorage() {
        @Override
        public int receiveEnergy(int toReceive, boolean simulate) {
            if (!simulate) {
                throw thrown(ENERGY_THROWN);
            }
            return toReceive;
        }

        @Override
        public int extractEnergy(int toExtract, boolean simulate) {
            return 0;
        }

        @Override
        public int getEnergyStored() {
            return 0;
        }

        @Override
        public int getMaxEnergyStored() {
            return 1_000_000;
        }

        @Override
        public boolean canExtract() {
            return false;
        }

        @Override
        public boolean canReceive() {
            return true;
        }
    };
}
