package com.daisychain.gametest;

import net.neoforged.neoforge.transfer.energy.EnergyHandler;
import net.neoforged.neoforge.transfer.transaction.Transaction;

/**
 * Step P4 (26.1 port): how a test (standing in for another mod) pushes or pulls energy on 26.1. There is no
 * "simulate" flag any more: a move is done in a transaction, and a simulation is a transaction that is never
 * committed. Development runs only.
 */
final class TestEnergy {
    private TestEnergy() {
    }

    /** Puts up to amount FE into handler; with simulate, only asks how much it would take. */
    static int insert(EnergyHandler handler, int amount, boolean simulate) {
        try (Transaction transaction = Transaction.openRoot()) {
            int inserted = handler.insert(amount, transaction);
            if (!simulate) {
                transaction.commit();
            }
            return inserted;
        }
    }

    /** Takes up to amount FE out of handler; with simulate, only asks how much it would give. */
    static int extract(EnergyHandler handler, int amount, boolean simulate) {
        try (Transaction transaction = Transaction.openRoot()) {
            int extracted = handler.extract(amount, transaction);
            if (!simulate) {
                transaction.commit();
            }
            return extracted;
        }
    }
}
