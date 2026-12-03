package com.daisychain.gametest;

import com.daisychain.Daisychain;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.fml.loading.FMLEnvironment;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.capabilities.RegisterCapabilitiesEvent;
import net.neoforged.neoforge.transfer.ResourceHandler;
import net.neoforged.neoforge.transfer.energy.EnergyHandler;
import net.neoforged.neoforge.transfer.fluid.FluidResource;
import net.neoforged.neoforge.transfer.item.ItemResource;
import net.neoforged.neoforge.transfer.resource.Resource;
import net.neoforged.neoforge.transfer.transaction.RootCommitJournal;
import net.neoforged.neoforge.transfer.transaction.SnapshotJournal;
import net.neoforged.neoforge.transfer.transaction.TransactionContext;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Step 185: development game only (never in a real modpack). Handlers that accept everything in simulation and throw on
 * the real insert, like a buggy block from another mod: on conduits (items), beacons (fluids) and banners (energy), only
 * at positions a test switches on. Counts how often they threw, so a test can tell it really got that far.
 * <p>
 * 26.1 port (step P4): a simulation is a transaction that is rolled back, so these accept everything and throw when
 * the transaction is committed (NeoForge passes the exception on once the transaction has closed).
 * Step P8: the item and fluid ones keep what they took (journaled, so a rolled-back insert takes nothing), like a real
 * block whose save or sync code throws after storing: NeoForge applies a committed change before any commit callback
 * runs, so what a committed move put in stays there.
 */
@EventBusSubscriber(modid = Daisychain.MOD_ID)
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

    /** Throws when transaction's outermost transaction commits; nothing happens if it is rolled back. */
    private static void throwOnCommit(TransactionContext transaction, AtomicInteger counter) {
        new RootCommitJournal(() -> {
            counter.incrementAndGet();
            throw new IllegalStateException("test handler: throws on a real insert");
        }).updateSnapshots(transaction);
    }

    @SubscribeEvent
    public static void register(RegisterCapabilitiesEvent event) {
        if (FMLEnvironment.isProduction()) {
            return;
        }
        event.registerBlockEntity(Capabilities.Item.BLOCK, BlockEntityType.CONDUIT,
                (be, side) -> ON.contains(be.getBlockPos()) ? ITEMS : null);
        event.registerBlockEntity(Capabilities.Fluid.BLOCK, BlockEntityType.BEACON,
                (be, side) -> ON.contains(be.getBlockPos()) ? FLUIDS : null);
        event.registerBlockEntity(Capabilities.Energy.BLOCK, BlockEntityType.BANNER,
                (be, side) -> ON.contains(be.getBlockPos()) ? ENERGY : null);
    }

    /** Items (in total) the throwing conduits kept: they took them in a committed move, then threw. */
    static int itemsHeld() {
        return ITEMS.held;
    }

    /** Millibuckets the throwing beacons kept, as itemsHeld. */
    static int fluidsHeld() {
        return FLUIDS.held;
    }

    /**
     * One slot or tank that takes anything (capacity given each time; shows as empty), keeps the amount it took, and
     * throws when that is committed.
     */
    private static final class Throwing<T extends Resource> extends SnapshotJournal<Integer> implements ResourceHandler<T> {
        private final T empty;
        private final int capacity;
        private final AtomicInteger counter;
        private int held;

        Throwing(T empty, int capacity, AtomicInteger counter) {
            this.empty = empty;
            this.capacity = capacity;
            this.counter = counter;
        }

        @Override
        public int size() {
            return 1;
        }

        @Override
        public T getResource(int index) {
            return empty;
        }

        @Override
        public long getAmountAsLong(int index) {
            return 0;
        }

        @Override
        public long getCapacityAsLong(int index, T resource) {
            return capacity;
        }

        @Override
        public boolean isValid(int index, T resource) {
            return true;
        }

        @Override
        public int insert(int index, T resource, int amount, TransactionContext transaction) {
            if (index != 0 || resource.isEmpty() || amount <= 0) {
                return 0;
            }
            int taken = Math.min(amount, capacity);
            updateSnapshots(transaction);
            held += taken;
            throwOnCommit(transaction, counter);
            return taken;
        }

        @Override
        protected Integer createSnapshot() {
            return held;
        }

        @Override
        protected void revertToSnapshot(Integer snapshot) {
            held = snapshot;
        }

        @Override
        public int extract(int index, T resource, int amount, TransactionContext transaction) {
            return 0;
        }
    }

    private static final Throwing<ItemResource> ITEMS = new Throwing<>(ItemResource.EMPTY, 64, ITEMS_THROWN);

    private static final Throwing<FluidResource> FLUIDS =
            new Throwing<>(FluidResource.EMPTY, 1_000_000, FLUIDS_THROWN);

    private static final EnergyHandler ENERGY = new EnergyHandler() {
        @Override
        public long getAmountAsLong() {
            return 0;
        }

        @Override
        public long getCapacityAsLong() {
            return 1_000_000;
        }

        @Override
        public int insert(int amount, TransactionContext transaction) {
            if (amount <= 0) {
                return 0;
            }
            throwOnCommit(transaction, ENERGY_THROWN);
            return amount;
        }

        @Override
        public int extract(int amount, TransactionContext transaction) {
            return 0;
        }
    };
}
