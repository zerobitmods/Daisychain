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
 * Step 121 (game tests only): a bell acts as a machine that uses energy every tick, like a laser drill. It holds
 * CAPACITY FE, takes at most MAX_RECEIVE per call, and burns DRAIN FE per tick while it has any. Draining is worked out
 * from the game time whenever it is asked, so it needs no ticking. Counts what it received and the FE it went short.
 * 26.1 port (step P4): an EnergyHandler whose state follows the transaction it changed in.
 */
@EventBusSubscriber(modid = Daisychain.MOD_ID)
public final class DrainingSink extends SnapshotJournal<long[]> implements EnergyHandler {
    static final int CAPACITY = 4_000;
    static final int MAX_RECEIVE = 4_000;
    static final int DRAIN = 1_000;
    private static final Map<BlockEntity, DrainingSink> SINKS = new WeakHashMap<>();

    private final BlockEntity owner;
    private int stored;
    private long lastTime = Long.MIN_VALUE;
    long received;
    long shortFe;

    private DrainingSink(BlockEntity owner) {
        this.owner = owner;
    }

    static DrainingSink of(BlockEntity blockEntity) {
        return SINKS.computeIfAbsent(blockEntity, DrainingSink::new);
    }

    @SubscribeEvent
    public static void register(RegisterCapabilitiesEvent event) {
        event.registerBlockEntity(Capabilities.Energy.BLOCK, BlockEntityType.BELL,
                (blockEntity, side) -> of(blockEntity));
    }

    /**
     * Burns DRAIN per tick since the last look (the current tick's use happens before anything arrives in it). Only
     * called outside transactions, or right after updateSnapshots inside one, so a rollback puts it back too.
     */
    void settle() {
        long now = owner.getLevel() != null ? owner.getLevel().getGameTime() : 0;
        if (lastTime == Long.MIN_VALUE) {
            lastTime = now;
            return;
        }
        long ticks = now - lastTime;
        if (ticks <= 0) {
            return;
        }
        lastTime = now;
        long need = ticks * DRAIN;
        if (stored >= need) {
            stored -= (int) need;
        } else {
            shortFe += need - stored;
            stored = 0;
        }
    }

    @Override
    public int insert(int amount, TransactionContext transaction) {
        updateSnapshots(transaction);
        settle();
        int n = Math.max(0, Math.min(Math.min(amount, MAX_RECEIVE), CAPACITY - stored));
        stored += n;
        received += n;
        return n;
    }

    @Override
    public int extract(int amount, TransactionContext transaction) {
        return 0;
    }

    @Override
    public long getAmountAsLong() {
        if (!isInTransaction()) {
            settle();
        }
        return stored;
    }

    @Override
    public long getCapacityAsLong() {
        return CAPACITY;
    }

    @Override
    protected long[] createSnapshot() {
        return new long[]{stored, lastTime, received, shortFe};
    }

    @Override
    protected void revertToSnapshot(long[] snapshot) {
        stored = (int) snapshot[0];
        lastTime = snapshot[1];
        received = snapshot[2];
        shortFe = snapshot[3];
    }
}
