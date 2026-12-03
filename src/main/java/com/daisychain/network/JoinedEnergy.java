package com.daisychain.network;

import net.neoforged.neoforge.energy.IEnergyStorage;
import net.neoforged.neoforge.transfer.energy.EnergyHandler;
import net.neoforged.neoforge.transfer.transaction.Transaction;

/**
 * 26.1 port, interim (step P5, until the energy transfer step): the energy targets of a network shown through 1.21.1's
 * IEnergyStorage, like NeoForge's own legacy wrapper (IEnergyStorage.of), with one difference: a call made while a
 * transaction is already open on this thread joins it as a nested transaction instead of opening a second root one,
 * which NeoForge refuses. That happens when another mod pushes energy into a pull side (EnergyInput) inside its own
 * transaction and the pipe asks its targets how much room they have. A simulated call rolls its nested transaction
 * back; a real one commits it into the outer transaction, so it still counts only if that one commits. With no
 * transaction open it behaves exactly like NeoForge's wrapper (one root transaction per call).
 */
final class JoinedEnergy implements IEnergyStorage {
    private final EnergyHandler handler;

    JoinedEnergy(EnergyHandler handler) {
        this.handler = handler;
    }

    @SuppressWarnings("deprecation") // the call 26.1 offers for code that wasn't handed the transaction (this shim)
    private static Transaction open() {
        return Transaction.open(Transaction.getCurrentOpenedTransaction());
    }

    @Override
    public int receiveEnergy(int toReceive, boolean simulate) {
        if (toReceive <= 0) {
            return 0;
        }
        try (Transaction transaction = open()) {
            int inserted = handler.insert(toReceive, transaction);
            if (!simulate) {
                transaction.commit();
            }
            return inserted;
        }
    }

    @Override
    public int extractEnergy(int toExtract, boolean simulate) {
        if (toExtract <= 0) {
            return 0;
        }
        try (Transaction transaction = open()) {
            int extracted = handler.extract(toExtract, transaction);
            if (!simulate) {
                transaction.commit();
            }
            return extracted;
        }
    }

    @Override
    public int getEnergyStored() {
        return handler.getAmountAsInt();
    }

    @Override
    public int getMaxEnergyStored() {
        return handler.getCapacityAsInt();
    }

    /** Same answer as NeoForge's wrapper (EnergyHandlerAdapter): 26.1 handlers have no such flag. */
    @Override
    public boolean canExtract() {
        return handler.getCapacityAsLong() > 0;
    }

    /** Same answer as NeoForge's wrapper (EnergyHandlerAdapter): 26.1 handlers have no such flag. */
    @Override
    public boolean canReceive() {
        return handler.getCapacityAsLong() > 0;
    }
}
