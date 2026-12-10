package com.daisychain.gametest;

import com.daisychain.Daisychain;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.Items;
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
import net.neoforged.neoforge.transfer.transaction.SnapshotJournal;
import net.neoforged.neoforge.transfer.transaction.Transaction;
import net.neoforged.neoforge.transfer.transaction.TransactionContext;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Step P55: development game only. Destinations from a buggy mod, switched on per position by a test:
 * <ul>
 * <li>leaky (skull: items, sculk shrieker: energy): stores what it takes inside a transaction it opens itself and
 * never closes. Before P55 the pipe's own transaction then couldn't close, which threw out of the level tick and left
 * a transaction open on the server thread (every later transfer, of any mod, failed).</li>
 * <li>over-reporting (sculk sensor: items, sculk catalyst: fluid, decorated pot: energy): stores what it is offered but reports taking more.
 * Before P55 the pipe clamped the answer and committed anyway.</li>
 * </ul>
 * <li>leaky sources (beehive: items, calibrated sculk sensor: energy): give from their own stock inside a transaction
 * they open and never close, until a test stops the leak.</li>
 * Everything they store is journaled, so a rolled-back move leaves them as they were.
 */
@EventBusSubscriber(modid = Daisychain.MOD_ID)
public final class LeakyHandlers {
    private static final Set<BlockPos> ON = ConcurrentHashMap.newKeySet();
    /** Skulls that take only 8 items per call (the rest of the stack goes on to the next destination). */
    private static final Set<BlockPos> PARTIAL = ConcurrentHashMap.newKeySet();
    static final AtomicInteger LEAKS = new AtomicInteger();
    static final AtomicInteger OVER_REPORTS = new AtomicInteger();

    private LeakyHandlers() {
    }

    static void on(BlockPos pos) {
        ON.add(pos.immutable());
    }

    static void off(BlockPos pos) {
        ON.remove(pos);
        PARTIAL.remove(pos);
    }

    static void partial(BlockPos pos) {
        PARTIAL.add(pos.immutable());
    }

    @SubscribeEvent
    public static void register(RegisterCapabilitiesEvent event) {
        if (FMLEnvironment.isProduction()) {
            return;
        }
        event.registerBlockEntity(Capabilities.Item.BLOCK, BlockEntityType.SKULL,
                (be, side) -> !ON.contains(be.getBlockPos()) ? null
                        : PARTIAL.contains(be.getBlockPos()) ? LEAKY_PARTIAL_ITEMS : LEAKY_ITEMS);
        event.registerBlockEntity(Capabilities.Energy.BLOCK, BlockEntityType.SCULK_SHRIEKER,
                (be, side) -> ON.contains(be.getBlockPos()) ? LEAKY_ENERGY : null);
        event.registerBlockEntity(Capabilities.Item.BLOCK, BlockEntityType.SCULK_SENSOR,
                (be, side) -> ON.contains(be.getBlockPos()) ? OVER_ITEMS : null);
        event.registerBlockEntity(Capabilities.Fluid.BLOCK, BlockEntityType.SCULK_CATALYST,
                (be, side) -> ON.contains(be.getBlockPos()) ? OVER_FLUID : null);
        event.registerBlockEntity(Capabilities.Energy.BLOCK, BlockEntityType.DECORATED_POT,
                (be, side) -> ON.contains(be.getBlockPos()) ? OVER_ENERGY : null);
        event.registerBlockEntity(Capabilities.Item.BLOCK, BlockEntityType.BEEHIVE,
                (be, side) -> ON.contains(be.getBlockPos()) ? ITEM_SOURCE : null);
        event.registerBlockEntity(Capabilities.Energy.BLOCK, BlockEntityType.CALIBRATED_SCULK_SENSOR,
                (be, side) -> ON.contains(be.getBlockPos()) ? ENERGY_SOURCE : null);
    }

    /** Fills the leaky item source with 64 cobblestone and starts its leak. */
    static void resetItemSource() {
        ITEM_SOURCE.left = 64;
        ITEM_SOURCE.leaking = true;
    }

    static void stopItemSourceLeak() {
        ITEM_SOURCE.leaking = false;
    }

    static int itemSourceLeft() {
        return ITEM_SOURCE.left;
    }

    static void resetEnergySource(long amount) {
        ENERGY_SOURCE.left = amount;
        ENERGY_SOURCE.leaking = true;
    }

    static void stopEnergySourceLeak() {
        ENERGY_SOURCE.leaking = false;
    }

    static long energySourceLeft() {
        return ENERGY_SOURCE.left;
    }

    static long overEnergyHeld() {
        return OVER_ENERGY.held;
    }

    static int leakyPartialItemsHeld() {
        return LEAKY_PARTIAL_ITEMS.held;
    }

    /** Items the leaky skulls hold (committed only). */
    static int leakyItemsHeld() {
        return LEAKY_ITEMS.held;
    }

    static int overItemsHeld() {
        return OVER_ITEMS.held;
    }

    static int overFluidHeld() {
        return OVER_FLUID.held;
    }

    static long leakyEnergyHeld() {
        return LEAKY_ENERGY.held;
    }

    /** One slot or tank that shows as empty and takes up to capacity each call. */
    private static final class Store<T extends Resource> extends SnapshotJournal<Integer> implements ResourceHandler<T> {
        private final T empty;
        private final int capacity;
        private final boolean leaks;
        private int held;

        Store(T empty, int capacity, boolean leaks) {
            this.empty = empty;
            this.capacity = capacity;
            this.leaks = leaks;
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
            if (leaks) {
                Transaction leaked = Transaction.open(transaction); // never closed: the bug
                LEAKS.incrementAndGet();
                updateSnapshots(leaked);
                held += taken;
                return taken;
            }
            updateSnapshots(transaction);
            held += taken;
            OVER_REPORTS.incrementAndGet();
            return taken + 10; // the bug: says it took 10 more than it did
        }

        @Override
        public int extract(int index, T resource, int amount, TransactionContext transaction) {
            return 0;
        }

        @Override
        protected Integer createSnapshot() {
            return held;
        }

        @Override
        protected void revertToSnapshot(Integer snapshot) {
            held = snapshot;
        }
    }

    private static final Store<ItemResource> LEAKY_ITEMS = new Store<>(ItemResource.EMPTY, 64, true);
    private static final Store<ItemResource> LEAKY_PARTIAL_ITEMS = new Store<>(ItemResource.EMPTY, 8, true);
    private static final Store<ItemResource> OVER_ITEMS = new Store<>(ItemResource.EMPTY, 64, false);
    private static final Store<FluidResource> OVER_FLUID = new Store<>(FluidResource.EMPTY, 1_000_000, false);

    /** Energy store that takes what it is offered inside a transaction it opens and never closes. */
    private static final class LeakyEnergy extends SnapshotJournal<Long> implements EnergyHandler {
        private long held;

        @Override
        public long getAmountAsLong() {
            return 0;
        }

        @Override
        public long getCapacityAsLong() {
            return 1_000_000_000L;
        }

        @Override
        public int insert(int amount, TransactionContext transaction) {
            if (amount <= 0) {
                return 0;
            }
            Transaction leaked = Transaction.open(transaction); // never closed: the bug
            LEAKS.incrementAndGet();
            updateSnapshots(leaked);
            held += amount;
            return amount;
        }

        @Override
        public int extract(int amount, TransactionContext transaction) {
            return 0;
        }

        @Override
        protected Long createSnapshot() {
            return held;
        }

        @Override
        protected void revertToSnapshot(Long snapshot) {
            held = snapshot;
        }
    }

    private static final LeakyEnergy LEAKY_ENERGY = new LeakyEnergy();

    /** Energy store that takes what it is offered but says it took 10 FE more. */
    private static final class OverEnergy extends SnapshotJournal<Long> implements EnergyHandler {
        private long held;

        @Override
        public long getAmountAsLong() {
            return 0;
        }

        @Override
        public long getCapacityAsLong() {
            return 1_000_000_000L;
        }

        @Override
        public int insert(int amount, TransactionContext transaction) {
            if (amount <= 0) {
                return 0;
            }
            updateSnapshots(transaction);
            held += amount;
            OVER_REPORTS.incrementAndGet();
            return amount + 10; // the bug
        }

        @Override
        public int extract(int amount, TransactionContext transaction) {
            return 0;
        }

        @Override
        protected Long createSnapshot() {
            return held;
        }

        @Override
        protected void revertToSnapshot(Long snapshot) {
            held = snapshot;
        }
    }

    private static final OverEnergy OVER_ENERGY = new OverEnergy();

    /** One slot of cobblestone that gives from its stock inside a transaction it opens and never closes (while leaking). */
    private static final class ItemSource extends SnapshotJournal<Integer> implements ResourceHandler<ItemResource> {
        private static ItemResource cobble; // made on first use: item components aren't bound when this class loads
        private int left;
        private boolean leaking;

        @Override
        public int size() {
            return 1;
        }

        @Override
        public ItemResource getResource(int index) {
            return left > 0 ? cobble() : ItemResource.EMPTY;
        }

        @Override
        public long getAmountAsLong(int index) {
            return left;
        }

        @Override
        public long getCapacityAsLong(int index, ItemResource resource) {
            return 64;
        }

        @Override
        public boolean isValid(int index, ItemResource resource) {
            return true;
        }

        @Override
        public int insert(int index, ItemResource resource, int amount, TransactionContext transaction) {
            return 0;
        }

        @Override
        public int extract(int index, ItemResource resource, int amount, TransactionContext transaction) {
            if (index != 0 || !cobble().equals(resource) || amount <= 0 || left <= 0) {
                return 0;
            }
            int taken = Math.min(amount, left);
            if (leaking) {
                Transaction leaked = Transaction.open(transaction); // never closed: the bug
                LEAKS.incrementAndGet();
                updateSnapshots(leaked);
            } else {
                updateSnapshots(transaction);
            }
            left -= taken;
            return taken;
        }

        private static ItemResource cobble() {
            if (cobble == null) {
                cobble = ItemResource.of(Items.COBBLESTONE);
            }
            return cobble;
        }

        @Override
        protected Integer createSnapshot() {
            return left;
        }

        @Override
        protected void revertToSnapshot(Integer snapshot) {
            left = snapshot;
        }
    }

    /** Energy that gives from its stock inside a transaction it opens and never closes (while leaking). */
    private static final class EnergySource extends SnapshotJournal<Long> implements EnergyHandler {
        private long left;
        private boolean leaking;

        @Override
        public long getAmountAsLong() {
            return left;
        }

        @Override
        public long getCapacityAsLong() {
            return 1_000_000_000L;
        }

        @Override
        public int insert(int amount, TransactionContext transaction) {
            return 0;
        }

        @Override
        public int extract(int amount, TransactionContext transaction) {
            if (amount <= 0 || left <= 0) {
                return 0;
            }
            int taken = (int) Math.min(amount, left);
            if (leaking) {
                Transaction leaked = Transaction.open(transaction); // never closed: the bug
                LEAKS.incrementAndGet();
                updateSnapshots(leaked);
            } else {
                updateSnapshots(transaction);
            }
            left -= taken;
            return taken;
        }

        @Override
        protected Long createSnapshot() {
            return left;
        }

        @Override
        protected void revertToSnapshot(Long snapshot) {
            left = snapshot;
        }
    }

    private static final ItemSource ITEM_SOURCE = new ItemSource();
    private static final EnergySource ENERGY_SOURCE = new EnergySource();
}
