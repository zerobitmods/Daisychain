package com.daisychain.gametest;

import com.daisychain.Daisychain;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.capabilities.RegisterCapabilitiesEvent;
import net.neoforged.neoforge.transfer.energy.EnergyHandler;
import net.neoforged.neoforge.transfer.transaction.SnapshotJournal;
import net.neoforged.neoforge.transfer.transaction.TransactionContext;

import java.util.Map;
import java.util.WeakHashMap;

/**
 * Step P12 / P14 (game tests only): a structure block acts as a generator holding plenty of energy that gives at most
 * perCall FE per call (unlimited until a test sets it), like generators that limit their output per call. Counts the
 * FE taken out (committed only: its state follows the transaction it changed in).
 */
@EventBusSubscriber(modid = Daisychain.MOD_ID)
public final class CappedGenerator extends SnapshotJournal<long[]> implements EnergyHandler {
    static final int CAPACITY = 10_000_000;
    private static final Map<BlockEntity, CappedGenerator> GENERATORS = new WeakHashMap<>();

    private long stored = CAPACITY;
    long taken;
    /** Most FE one call gives (not part of the journal: the test changes it between ticks). */
    int perCall = Integer.MAX_VALUE;
    /** Step P54: what it says it holds, if not -1 (some sources report less than they give). Not journaled either. */
    long reported = -1;

    static CappedGenerator of(BlockEntity blockEntity) {
        return GENERATORS.computeIfAbsent(blockEntity, unused -> new CappedGenerator());
    }

    @SubscribeEvent
    public static void register(RegisterCapabilitiesEvent event) {
        event.registerBlockEntity(Capabilities.Energy.BLOCK, BlockEntityType.STRUCTURE_BLOCK,
                (blockEntity, side) -> of(blockEntity));
    }

    @Override
    public long getAmountAsLong() {
        return reported >= 0 ? reported : stored;
    }

    @Override
    public long getCapacityAsLong() {
        return CAPACITY;
    }

    @Override
    public int insert(int amount, TransactionContext transaction) {
        return 0;
    }

    @Override
    public int extract(int amount, TransactionContext transaction) {
        int n = (int) Math.max(0, Math.min(Math.min(amount, perCall), stored));
        if (n > 0) {
            updateSnapshots(transaction);
            stored -= n;
            taken += n;
        }
        return n;
    }

    @Override
    protected long[] createSnapshot() {
        return new long[]{stored, taken};
    }

    @Override
    protected void revertToSnapshot(long[] snapshot) {
        stored = snapshot[0];
        taken = snapshot[1];
    }
}
