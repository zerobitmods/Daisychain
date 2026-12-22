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

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Step P55: development game only. Destinations from a buggy mod, switched on per position by a test:
 * <ul>
 * <li>leaky (skull: items, sculk shrieker: energy): stores what it takes inside a transaction it opens itself and
 * never closes. Before P55 the pipe's own transaction then couldn't close, which threw out of the level tick and left
 * a transaction open on the server thread (every later transfer, of any mod, failed).</li>
 * <li>over-reporting (sculk sensor: items, sculk catalyst: fluid, decorated pot: energy): stores what it is offered but reports taking more.
 * Before P55 the pipe clamped the answer and committed anyway.</li>
 * </ul>
 * <li>leaky fluid destination (chiseled bookshelf), as the skull.</li>
 * <li>one store with two faces (step P56; one per test since P57): taken from at a command block, put into at a trial
 * spawner, where it leaks like the skull. Before P56 the source then wrote its undo record under the leaked transaction, and the rollback
 * left the moved items twice.</li>
 * <li>a destination (vault) that, after each commit it was part of, opens a root transaction and never closes it.</li>
 * <li>an energy destination (ender chest, step P57) whose amount getter, read between moves for a Fill limit, opens a
 * transaction and never closes it: nested if one is open, a root once the test arms it.</li>
 * <li>leaky sources (beehive: items, calibrated sculk sensor: energy): give from their own stock inside a transaction
 * they open and never close, until a test stops the leak.</li>
 * Everything they store is journaled, so a rolled-back move leaves them as they were.
 */
@EventBusSubscriber(modid = Daisychain.MOD_ID)
public final class LeakyHandlers {
    private static final Set<BlockPos> ON = ConcurrentHashMap.newKeySet();

    private LeakyHandlers() {
    }

    static void on(BlockPos pos) {
        ON.add(pos.immutable());
    }

    static void off(BlockPos pos) {
        ON.remove(pos);
    }


    @SubscribeEvent
    public static void register(RegisterCapabilitiesEvent event) {
        if (FMLEnvironment.isProduction()) {
            return;
        }
        event.registerBlockEntity(Capabilities.Item.BLOCK, BlockEntityType.SKULL,
                (be, side) -> ON.contains(be.getBlockPos()) ? LEAKY_ITEMS : null);
        event.registerBlockEntity(Capabilities.Energy.BLOCK, BlockEntityType.SCULK_SHRIEKER,
                (be, side) -> LEAKY_ENERGIES.get(be.getBlockPos()));
        event.registerBlockEntity(Capabilities.Item.BLOCK, BlockEntityType.SCULK_SENSOR,
                (be, side) -> ON.contains(be.getBlockPos()) ? OVER_ITEMS : null);
        event.registerBlockEntity(Capabilities.Fluid.BLOCK, BlockEntityType.SCULK_CATALYST,
                (be, side) -> ON.contains(be.getBlockPos()) ? OVER_FLUID : null);
        event.registerBlockEntity(Capabilities.Energy.BLOCK, BlockEntityType.DECORATED_POT,
                (be, side) -> ON.contains(be.getBlockPos()) ? OVER_ENERGY : null);
        event.registerBlockEntity(Capabilities.Item.BLOCK, BlockEntityType.COMMAND_BLOCK, (be, side) -> {
            SharedStore store = SHARED_TAKE.get(be.getBlockPos());
            return store == null ? null : store.takeFrom;
        });
        event.registerBlockEntity(Capabilities.Item.BLOCK, BlockEntityType.TRIAL_SPAWNER, (be, side) -> {
            SharedStore store = SHARED_PUT.get(be.getBlockPos());
            return store == null ? null : store.putInto;
        });
        event.registerBlockEntity(Capabilities.Energy.BLOCK, BlockEntityType.ENDER_CHEST,
                (be, side) -> GETTER_LEAKERS.get(be.getBlockPos()));
        event.registerBlockEntity(Capabilities.Item.BLOCK, BlockEntityType.VAULT,
                (be, side) -> ON.contains(be.getBlockPos()) ? COMMIT_LEAKER : null);
        event.registerBlockEntity(Capabilities.Fluid.BLOCK, BlockEntityType.CHISELED_BOOKSHELF,
                (be, side) -> ON.contains(be.getBlockPos()) ? LEAKY_FLUID : null);
        event.registerBlockEntity(Capabilities.Item.BLOCK, BlockEntityType.BEEHIVE,
                (be, side) -> ON.contains(be.getBlockPos()) ? ITEM_SOURCE : null);
        event.registerBlockEntity(Capabilities.Energy.BLOCK, BlockEntityType.CALIBRATED_SCULK_SENSOR,
                (be, side) -> {
                    EnergySource source = ENERGY_SOURCES.get(be.getBlockPos());
                    if (source != null && source.lookupThrows) {
                        throw new IllegalStateException("test block: its capability lookup throws");
                    }
                    return source;
                });
        event.registerBlockEntity(Capabilities.Item.BLOCK, BlockEntityType.CALIBRATED_SCULK_SENSOR,
                (be, side) -> ITEM_SOURCES.get(be.getBlockPos()));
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

    /** Step P58: an item source (cobblestone) of its own at this (absolute) position (calibrated sculk sensor). */
    static ItemSource itemSource(BlockPos at, int left, boolean leaking) {
        ItemSource source = new ItemSource();
        source.left = left;
        source.leaking = leaking;
        ITEM_SOURCES.put(at.immutable(), source);
        return source;
    }

    /** Step P57: a finite energy source of its own at this (absolute) position. */
    static EnergySource energySource(BlockPos at, long amount, boolean leaking) {
        EnergySource source = new EnergySource();
        source.left = amount;
        source.leaking = leaking;
        ENERGY_SOURCES.put(at.immutable(), source);
        return source;
    }

    /** Step P57: a store of its own with a giving face at takeAt and a leaking face at putAt (absolute positions). */
    static SharedStore sharedStore(BlockPos takeAt, BlockPos putAt, int left) {
        SharedStore store = new SharedStore();
        store.left = left;
        SHARED_TAKE.put(takeAt.immutable(), store);
        SHARED_PUT.put(putAt.immutable(), store);
        return store;
    }

    /** Step P57: an energy destination whose amount getter leaks (see GetterLeaker) at this position. */
    static GetterLeaker getterLeaker(BlockPos at) {
        GetterLeaker leaker = new GetterLeaker();
        GETTER_LEAKERS.put(at.immutable(), leaker);
        return leaker;
    }

    static long overEnergyHeld() {
        return OVER_ENERGY.held;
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

    /** One slot or tank that shows as empty and takes up to capacity each call. */
    static final class Store<T extends Resource> extends SnapshotJournal<Integer> implements ResourceHandler<T> {
        /** Times its bug happened (server thread). */
        int bugs;
        private final T empty;
        private final int capacity;
        private final boolean leaks;
        int held;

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
                bugs++;
                updateSnapshots(leaked);
                held += taken;
                return taken;
            }
            updateSnapshots(transaction);
            held += taken;
            bugs++;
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

    static final Store<ItemResource> LEAKY_ITEMS = new Store<>(ItemResource.EMPTY, 64, true);
    static final Store<FluidResource> LEAKY_FLUID = new Store<>(FluidResource.EMPTY, 1_000_000, true);
    static final Store<ItemResource> OVER_ITEMS = new Store<>(ItemResource.EMPTY, 64, false);
    static final Store<FluidResource> OVER_FLUID = new Store<>(FluidResource.EMPTY, 1_000_000, false);

    /** Energy store that takes what it is offered inside a transaction it opens and never closes. */
    static final class LeakyEnergy extends SnapshotJournal<Long> implements EnergyHandler {
        /** Times its bug happened (server thread). */
        int bugs;
        long held;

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
            bugs++;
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

    private static final Map<BlockPos, LeakyEnergy> LEAKY_ENERGIES = new ConcurrentHashMap<>();

    /** Step P58: a leaky energy destination of its own at this (absolute) position. */
    static LeakyEnergy leakyEnergy(BlockPos at) {
        LeakyEnergy energy = new LeakyEnergy();
        LEAKY_ENERGIES.put(at.immutable(), energy);
        return energy;
    }

    /** Energy store that takes what it is offered but says it took 10 FE more. */
    static final class OverEnergy extends SnapshotJournal<Long> implements EnergyHandler {
        /** Times its bug happened (server thread). */
        int bugs;
        long held;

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
            bugs++;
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

    static final OverEnergy OVER_ENERGY = new OverEnergy();

    /** One slot of cobblestone that gives from its stock inside a transaction it opens and never closes (while leaking). */
    static final class ItemSource extends SnapshotJournal<Integer> implements ResourceHandler<ItemResource> {
        /** Times its bug happened (server thread). */
        int bugs;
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
                bugs++;
                updateSnapshots(leaked);
            } else {
                updateSnapshots(transaction);
            }
            left -= taken;
            return taken;
        }

        static ItemResource cobble() {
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
    static final class EnergySource extends SnapshotJournal<Long> implements EnergyHandler {
        /** Asking the block for this storage throws. */
        boolean lookupThrows;
        /** Times its bug happened (server thread). */
        int bugs;
        /** Step P58: times it was asked to give (any amount). */
        int asks;
        long left;
        boolean leaking;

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
            asks++;
            if (amount <= 0 || left <= 0) {
                return 0;
            }
            int taken = (int) Math.min(amount, left);
            if (leaking) {
                Transaction leaked = Transaction.open(transaction); // never closed: the bug
                bugs++;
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

    static final ItemSource ITEM_SOURCE = new ItemSource();
    private static final Map<BlockPos, EnergySource> ENERGY_SOURCES = new ConcurrentHashMap<>();
    private static final Map<BlockPos, ItemSource> ITEM_SOURCES = new ConcurrentHashMap<>();
    private static final Map<BlockPos, SharedStore> SHARED_TAKE = new ConcurrentHashMap<>();
    private static final Map<BlockPos, SharedStore> SHARED_PUT = new ConcurrentHashMap<>();
    private static final Map<BlockPos, GetterLeaker> GETTER_LEAKERS = new ConcurrentHashMap<>();

    /** Step P56: one store of cobblestone behind two handlers: one only gives, the other only takes (and leaks). */
    static final class SharedStore extends SnapshotJournal<Integer> {
        int left;
        int bugs;
        final ResourceHandler<ItemResource> takeFrom = new Face(false);
        final ResourceHandler<ItemResource> putInto = new Face(true);

        @Override
        protected Integer createSnapshot() {
            return left;
        }

        @Override
        protected void revertToSnapshot(Integer snapshot) {
            left = snapshot;
        }

        private final class Face implements ResourceHandler<ItemResource> {
            private final boolean in;

            Face(boolean in) {
                this.in = in;
            }

            @Override
            public int size() {
                return 1;
            }

            @Override
            public ItemResource getResource(int index) {
                return !in && left > 0 ? ItemSource.cobble() : ItemResource.EMPTY;
            }

            @Override
            public long getAmountAsLong(int index) {
                return in ? 0 : left;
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
                if (!in || index != 0 || !ItemSource.cobble().equals(resource) || amount <= 0) {
                    return 0;
                }
                int taken = Math.min(amount, 64);
                Transaction leaked = Transaction.open(transaction); // never closed: the bug
                bugs++;
                updateSnapshots(leaked);
                left += taken;
                return taken;
            }

            @Override
            public int extract(int index, ItemResource resource, int amount, TransactionContext transaction) {
                if (in || index != 0 || !ItemSource.cobble().equals(resource) || amount <= 0 || left <= 0) {
                    return 0;
                }
                int taken = Math.min(amount, left);
                updateSnapshots(transaction);
                left -= taken;
                return taken;
            }
        }
    }

    /** Step P56: takes any items; after each commit it was part of, opens a root transaction and never closes it. */
    static final class CommitLeaker extends SnapshotJournal<Integer> implements ResourceHandler<ItemResource> {
        int held;
        int bugs;

        @Override
        public int size() {
            return 1;
        }

        @Override
        public ItemResource getResource(int index) {
            return ItemResource.EMPTY;
        }

        @Override
        public long getAmountAsLong(int index) {
            return 0;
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
            if (index != 0 || resource.isEmpty() || amount <= 0) {
                return 0;
            }
            int taken = Math.min(amount, 64);
            updateSnapshots(transaction);
            held += taken;
            return taken;
        }

        @Override
        public int extract(int index, ItemResource resource, int amount, TransactionContext transaction) {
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

        @Override
        protected void onRootCommit(Integer originalState) {
            Transaction.openRoot(); // never closed: the bug
            bugs++;
        }
    }

    /**
     * Step P57: takes energy normally; its amount getter opens a transaction and never closes it: nested on the open one
     * if there is one, else (once armed, so the energy pipe's placement probe isn't caught) a root.
     */
    static final class GetterLeaker extends SnapshotJournal<Long> implements EnergyHandler {
        long held;
        int bugs;
        boolean armed;
        /** Step P58: reports itself full (so the pipe reads it and then sends it nothing). */
        boolean full;

        @Override
        @SuppressWarnings("deprecation")
        public long getAmountAsLong() {
            if (Transaction.getLifecycle() == Transaction.Lifecycle.OPEN) {
                Transaction.open(Transaction.getCurrentOpenedTransaction()); // never closed: the bug
                bugs++;
            } else if (armed && Transaction.getLifecycle() == Transaction.Lifecycle.NONE) {
                Transaction.openRoot(); // never closed: the bug
                bugs++;
            }
            return full ? getCapacityAsLong() : 0;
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
    static final CommitLeaker COMMIT_LEAKER = new CommitLeaker();
}
