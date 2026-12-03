package com.daisychain.network;

import com.daisychain.block.PipeDataBlockEntity;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import com.google.common.primitives.Ints;
import net.neoforged.neoforge.energy.IEnergyStorage;
import net.neoforged.neoforge.transfer.energy.EnergyHandler;
import net.neoforged.neoforge.transfer.transaction.SnapshotJournal;
import net.neoforged.neoforge.transfer.transaction.TransactionContext;

/**
 * Step 109: the energy storage a pull side of an energy or universal pipe shows to the block next to it, so blocks that
 * only push energy (a Flux Point, cables, generators that push) can feed the pipe. It holds nothing: everything pushed
 * in goes straight on through NetworkManager.receivePushedEnergy, and nothing can be taken out (pipes never give
 * energy back to the block they pull from). One per pull side, made when another block first asks for it.
 * <p>
 * 26.1 port (step P2, provisional until the energy transfer step): other mods reach it as a NeoForge 26.1
 * {@link EnergyHandler}. An insert only reserves room (the same simulated receive as before) inside the caller's
 * transaction; the energy really goes on into the network when the outermost transaction commits, and a rolled-back
 * transaction leaves nothing behind.
 */
public final class EnergyInput extends SnapshotJournal<Long> implements IEnergyStorage, EnergyHandler {
    private final PipeDataBlockEntity pipe;
    private final Direction side;
    /** Energy accepted inside the open transaction(s), sent on into the network when the outermost one commits. */
    private long pending;

    public EnergyInput(PipeDataBlockEntity pipe, Direction side) {
        this.pipe = pipe;
        this.side = side;
    }

    private NetworkManager manager() {
        return !pipe.isRemoved() && pipe.getLevel() instanceof ServerLevel level ? NetworkManager.get(level) : null;
    }

    @Override
    public int receiveEnergy(int maxReceive, boolean simulate) {
        NetworkManager manager = manager();
        return manager == null ? 0 : manager.receivePushedEnergy(pipe.getBlockPos(), side, maxReceive, simulate);
    }

    @Override
    public int extractEnergy(int maxExtract, boolean simulate) {
        return 0;
    }

    @Override
    public int getEnergyStored() {
        return 0;
    }

    @Override
    public int getMaxEnergyStored() {
        NetworkManager manager = manager();
        return manager == null ? 0 : manager.pushedEnergyCapacity(pipe.getBlockPos(), side);
    }

    @Override
    public boolean canExtract() {
        return false;
    }

    @Override
    public boolean canReceive() {
        NetworkManager manager = manager();
        return manager != null && manager.acceptsPushedEnergy(pipe.getBlockPos(), side);
    }

    // ---------------------------------------------------------------- 26.1: EnergyHandler (transactions)

    @Override
    public long getAmountAsLong() {
        return 0;
    }

    @Override
    public long getCapacityAsLong() {
        return getMaxEnergyStored();
    }

    @Override
    public int insert(int amount, TransactionContext transaction) {
        if (amount <= 0) {
            return 0;
        }
        // PORT-TRANSFER (26.1, known broken until the energy transfer step): this simulate reaches the network's
        // targets through NeoForge's legacy IEnergyStorage wrapper, which opens a root transaction; NeoForge refuses that
        // while the caller's transaction is open, so pushed energy can't be accepted yet. The energy step must test a
        // push into a pull side from inside an open transaction.
        // Ask for this amount on top of what this transaction already reserved, so two inserts can't both claim the
        // same room.
        long reserved = pending;
        int room = receiveEnergy(Ints.saturatedCast(reserved + amount), true);
        int accepted = (int) Math.max(0, Math.min(amount, room - reserved));
        if (accepted > 0) {
            updateSnapshots(transaction);
            pending += accepted;
        }
        return accepted;
    }

    @Override
    public int extract(int amount, TransactionContext transaction) {
        return 0;
    }

    @Override
    protected Long createSnapshot() {
        return pending;
    }

    @Override
    protected void revertToSnapshot(Long snapshot) {
        pending = snapshot;
    }

    @Override
    protected void onRootCommit(Long originalState) {
        long send = pending;
        pending = 0;
        if (send > 0) {
            receiveEnergy(Ints.saturatedCast(send), false);
        }
    }
}
