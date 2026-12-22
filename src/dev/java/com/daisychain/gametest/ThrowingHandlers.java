package com.daisychain.gametest;

import com.daisychain.Daisychain;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.fml.loading.FMLEnvironment;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.capabilities.RegisterCapabilitiesEvent;
import net.neoforged.neoforge.energy.IEnergyStorage;
import net.neoforged.neoforge.fluids.FluidStack;
import net.neoforged.neoforge.fluids.capability.IFluidHandler;
import net.neoforged.neoforge.items.IItemHandler;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Step 185: development game only (never in a real modpack). Handlers that accept everything in simulation and throw on
 * the real insert, like a buggy block from another mod: on conduits (items), beacons (fluids) and banners (energy), only
 * at positions a test switches on. Counts how often they threw, so a test can tell it really got that far.
 */
@EventBusSubscriber(modid = Daisychain.MOD_ID, bus = EventBusSubscriber.Bus.MOD)
public final class ThrowingHandlers {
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
    public static void register(RegisterCapabilitiesEvent event) {
        if (FMLEnvironment.production) {
            return;
        }
        event.registerBlockEntity(Capabilities.ItemHandler.BLOCK, BlockEntityType.CONDUIT,
                (be, side) -> ON.contains(be.getBlockPos()) ? ITEMS : null);
        event.registerBlockEntity(Capabilities.FluidHandler.BLOCK, BlockEntityType.BEACON,
                (be, side) -> ON.contains(be.getBlockPos()) ? FLUIDS : null);
        event.registerBlockEntity(Capabilities.EnergyStorage.BLOCK, BlockEntityType.BANNER,
                (be, side) -> ON.contains(be.getBlockPos()) ? ENERGY : null);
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
