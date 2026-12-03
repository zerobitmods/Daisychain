package com.daisychain.gametest;

import com.daisychain.Daisychain;
import net.minecraft.core.Direction;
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
 * Step 141 (game tests only): a jukebox acts like a block that takes energy through one face only, its bottom,
 * the way Powah's Energizing Rod takes it only through its base. Every other face offers nothing. (Jukebox because no
 * other dev hook uses it; daylight detectors are the stress tests' energy sources.) Takes at most MAX_RECEIVE per call,
 * never fills up, and counts what it received. 26.1 port (step P4): an EnergyHandler; the count follows the
 * transaction it was made in, so a rolled-back one (a simulation) counts nothing.
 */
@EventBusSubscriber(modid = Daisychain.MOD_ID)
public final class OneFaceSink extends SnapshotJournal<Long> implements EnergyHandler {
    static final Direction FACE = Direction.DOWN;
    static final int MAX_RECEIVE = 1_000;
    private static final Map<BlockEntity, OneFaceSink> SINKS = new WeakHashMap<>();

    long received;

    private OneFaceSink() {
    }

    static OneFaceSink of(BlockEntity blockEntity) {
        return SINKS.computeIfAbsent(blockEntity, be -> new OneFaceSink());
    }

    @SubscribeEvent
    public static void register(RegisterCapabilitiesEvent event) {
        event.registerBlockEntity(Capabilities.Energy.BLOCK, BlockEntityType.JUKEBOX,
                (blockEntity, side) -> side == FACE ? of(blockEntity) : null);
    }

    @Override
    public int insert(int amount, TransactionContext transaction) {
        int n = Math.max(0, Math.min(amount, MAX_RECEIVE));
        if (n > 0) {
            updateSnapshots(transaction);
            received += n;
        }
        return n;
    }

    @Override
    public int extract(int amount, TransactionContext transaction) {
        return 0;
    }

    @Override
    public long getAmountAsLong() {
        return 0;
    }

    @Override
    public long getCapacityAsLong() {
        return Integer.MAX_VALUE;
    }

    @Override
    protected Long createSnapshot() {
        return received;
    }

    @Override
    protected void revertToSnapshot(Long snapshot) {
        received = snapshot;
    }
}
