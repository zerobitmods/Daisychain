package com.daisychain.network;

import com.daisychain.block.PipeDataBlockEntity;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.neoforged.neoforge.energy.IEnergyStorage;
import net.neoforged.neoforge.transfer.energy.EnergyHandler;
import net.neoforged.neoforge.transfer.transaction.TransactionContext;

/**
 * Step 109: the energy storage a pull side of an energy or universal pipe shows to the block next to it, so blocks that
 * only push energy (a Flux Point, cables, generators that push) can feed the pipe. It holds nothing: everything pushed
 * in goes straight on through NetworkManager.receivePushedEnergy, and nothing can be taken out (pipes never give
 * energy back to the block they pull from). One per pull side, made when another block first asks for it.
 * <p>
 * 26.1 port (step P6, provisional until the energy transfer step): other mods reach it as a NeoForge 26.1
 * {@link EnergyHandler}. An insert moves the energy on into the network inside the caller's transaction (see
 * NetworkManager.receivePushedEnergy with a transaction), so it counts only if that transaction commits.
 */
public final class EnergyInput implements IEnergyStorage, EnergyHandler {
    private final PipeDataBlockEntity pipe;
    private final Direction side;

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
        // 26.1 (step P6): the real move, nested in the caller's transaction. P2 / P5 only reserved room here and sent
        // the energy on when the transaction committed; if the same transaction had filled the targets meanwhile,
        // that energy was lost (TransactionPushTests). PORT-TRANSFER: replaced by the energy transfer rewrite.
        NetworkManager manager = manager();
        return manager == null || amount <= 0 ? 0
                : manager.receivePushedEnergy(pipe.getBlockPos(), side, amount, transaction);
    }

    @Override
    public int extract(int amount, TransactionContext transaction) {
        return 0;
    }
}
