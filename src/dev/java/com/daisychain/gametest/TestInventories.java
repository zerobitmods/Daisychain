package com.daisychain.gametest;

import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.neoforged.neoforge.transfer.ResourceHandler;
import net.neoforged.neoforge.transfer.item.ItemResource;
import net.neoforged.neoforge.transfer.item.ItemStacksResourceHandler;
import net.neoforged.neoforge.transfer.transaction.SnapshotJournal;
import net.neoforged.neoforge.transfer.transaction.TransactionContext;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * Development game only (review 2026-11-09): inventories that behave like awkward ones from other mods, so the game
 * tests can check that pipes never lose, drop or mis-filter items next to them.
 * <p>
 * 26.1 port (step P4): written on NeoForge 26.1's ResourceHandler. Every change goes through the transaction it is
 * made in (a SnapshotJournal), so a rolled-back transaction (what used to be a simulation) leaves nothing behind.
 */
final class TestInventories {
    private TestInventories() {
    }

    /**
     * One drawer seen through two slots, the way Storage Drawers shows it: slot 0 inserts "wherever it fits", slot 1 is
     * the drawer itself. Both lead to the same space, so adding up what each slot would take promises that space twice.
     */
    static final class DrawerLike extends SnapshotJournal<ItemStack> implements ResourceHandler<ItemResource> {
        private final int capacity;
        private ItemStack stored;

        DrawerLike(int capacity, ItemStack initial) {
            this.capacity = capacity;
            this.stored = initial.copy();
        }

        int count() {
            return stored.getCount();
        }

        @Override
        public int size() {
            return 2;
        }

        @Override
        public ItemResource getResource(int index) {
            return index == 1 ? ItemResource.of(stored) : ItemResource.EMPTY;
        }

        @Override
        public long getAmountAsLong(int index) {
            return index == 1 ? stored.getCount() : 0;
        }

        @Override
        public long getCapacityAsLong(int index, ItemResource resource) {
            return capacity;
        }

        @Override
        public boolean isValid(int index, ItemResource resource) {
            return true;
        }

        @Override
        public int insert(int index, ItemResource resource, int amount, TransactionContext transaction) {
            if (index < 0 || index > 1 || resource.isEmpty() || amount <= 0) {
                return 0;
            }
            if (!stored.isEmpty() && !resource.matches(stored)) {
                return 0;
            }
            int take = Math.min(capacity - stored.getCount(), amount);
            if (take <= 0) {
                return 0;
            }
            updateSnapshots(transaction);
            stored = stored.isEmpty() ? resource.toStack(take) : stored.copyWithCount(stored.getCount() + take);
            return take;
        }

        @Override
        public int extract(int index, ItemResource resource, int amount, TransactionContext transaction) {
            if (index != 1 || amount <= 0 || stored.isEmpty() || !resource.matches(stored)) {
                return 0;
            }
            int take = Math.min(amount, stored.getCount());
            updateSnapshots(transaction);
            stored = stored.copyWithCount(stored.getCount() - take);
            return take;
        }

        @Override
        protected ItemStack createSnapshot() {
            return stored.copy();
        }

        @Override
        protected void revertToSnapshot(ItemStack snapshot) {
            stored = snapshot;
        }
    }

    /** A machine's output: items can be taken out, nothing can be put in, not even put back. */
    static final class OutputOnly extends ItemStacksResourceHandler {
        OutputOnly(ItemStack... contents) {
            super(contents.length);
            for (int i = 0; i < contents.length; i++) {
                set(i, ItemResource.of(contents[i]), contents[i].getCount());
            }
        }

        @Override
        public int insert(int index, ItemResource resource, int amount, TransactionContext transaction) {
            return 0;
        }

        int count() {
            int total = 0;
            for (int i = 0; i < size(); i++) {
                total += getAmountAsInt(i);
            }
            return total;
        }
    }

    /**
     * Step P10: shows every item it holds but always keeps one back in each slot (some storages do this), so a take of
     * a whole shown stack gives one less. Takes nothing in.
     */
    static final class HoldsBack extends ItemStacksResourceHandler {
        HoldsBack(ItemStack... contents) {
            super(contents.length);
            for (int i = 0; i < contents.length; i++) {
                set(i, ItemResource.of(contents[i]), contents[i].getCount());
            }
        }

        @Override
        public int insert(int index, ItemResource resource, int amount, TransactionContext transaction) {
            return 0;
        }

        @Override
        public int extract(int index, ItemResource resource, int amount, TransactionContext transaction) {
            return super.extract(index, resource, Math.min(amount, Math.max(0, getAmountAsInt(index) - 1)), transaction);
        }

        int count() {
            int total = 0;
            for (int i = 0; i < size(); i++) {
                total += getAmountAsInt(i);
            }
            return total;
        }
    }

    /**
     * Step P10: slots that show their items but never give them (a machine's input slot, seen from the side), next to
     * ordinary ones. Slot i is locked if bit i of the mask is set. Takes nothing in.
     */
    static final class Locked extends ItemStacksResourceHandler {
        private final int lockedMask;

        Locked(int lockedMask, ItemStack... contents) {
            super(contents.length);
            this.lockedMask = lockedMask;
            for (int i = 0; i < contents.length; i++) {
                set(i, ItemResource.of(contents[i]), contents[i].getCount());
            }
        }

        @Override
        public int insert(int index, ItemResource resource, int amount, TransactionContext transaction) {
            return 0;
        }

        @Override
        public int extract(int index, ItemResource resource, int amount, TransactionContext transaction) {
            return (lockedMask & (1 << index)) != 0 ? 0 : super.extract(index, resource, amount, transaction);
        }

        int count(Item item) {
            int total = 0;
            for (int i = 0; i < size(); i++) {
                if (getResource(i).is(item)) {
                    total += getAmountAsInt(i);
                }
            }
            return total;
        }
    }

    /**
     * One slot that always shows the next stack of a queue, the way a storage network's handler shows "the next thing"
     * once a slot is emptied. Takes nothing back.
     */
    static final class Shifting extends SnapshotJournal<List<ItemStack>> implements ResourceHandler<ItemResource> {
        private final ArrayDeque<ItemStack> queue = new ArrayDeque<>();

        Shifting(ItemStack... stacks) {
            for (ItemStack stack : stacks) {
                queue.add(stack.copy());
            }
        }

        private ItemStack head() {
            while (!queue.isEmpty() && queue.peekFirst().isEmpty()) {
                queue.removeFirst();
            }
            return queue.isEmpty() ? ItemStack.EMPTY : queue.peekFirst();
        }

        int count(Item item) {
            int total = 0;
            for (ItemStack stack : queue) {
                if (stack.is(item)) {
                    total += stack.getCount();
                }
            }
            return total;
        }

        @Override
        public int size() {
            return 1;
        }

        @Override
        public ItemResource getResource(int index) {
            return index == 0 ? ItemResource.of(head()) : ItemResource.EMPTY;
        }

        @Override
        public long getAmountAsLong(int index) {
            return index == 0 ? head().getCount() : 0;
        }

        @Override
        public long getCapacityAsLong(int index, ItemResource resource) {
            return 64;
        }

        @Override
        public boolean isValid(int index, ItemResource resource) {
            return false;
        }

        @Override
        public int insert(int index, ItemResource resource, int amount, TransactionContext transaction) {
            return 0;
        }

        @Override
        public int extract(int index, ItemResource resource, int amount, TransactionContext transaction) {
            ItemStack head = index == 0 && amount > 0 ? head() : ItemStack.EMPTY;
            if (head.isEmpty() || !resource.matches(head)) {
                return 0;
            }
            int take = Math.min(amount, head.getCount());
            updateSnapshots(transaction);
            head.shrink(take);
            return take;
        }

        @Override
        protected List<ItemStack> createSnapshot() {
            List<ItemStack> copy = new ArrayList<>(queue.size());
            for (ItemStack stack : queue) {
                copy.add(stack.copy());
            }
            return copy;
        }

        @Override
        protected void revertToSnapshot(List<ItemStack> snapshot) {
            queue.clear();
            queue.addAll(snapshot);
        }
    }

    /**
     * Step 139: a plain inventory (like a chest: one item kind per slot, at most a stack each) that counts every call
     * made into it, so a test can see how many slots a transfer asked. 26.1: a look at a slot is one getResource call
     * (what 1.21.1's getStackInSlot was), plus every insert and extract.
     */
    static final class Counting extends ItemStacksResourceHandler {
        int calls;

        Counting(int slots) {
            super(slots);
        }

        @Override
        public ItemResource getResource(int index) {
            calls++;
            return super.getResource(index);
        }

        @Override
        public int insert(int index, ItemResource resource, int amount, TransactionContext transaction) {
            calls++;
            return super.insert(index, resource, amount, transaction);
        }

        @Override
        public int extract(int index, ItemResource resource, int amount, TransactionContext transaction) {
            calls++;
            return super.extract(index, resource, amount, transaction);
        }

        int total() {
            int total = 0;
            for (int i = 0; i < size(); i++) {
                total += getAmountAsInt(i);
            }
            return total;
        }

        /** Puts stack in slot (what 1.21.1's ItemStackHandler.setStackInSlot did), without counting a call. */
        void setStackInSlot(int slot, ItemStack stack) {
            set(slot, ItemResource.of(stack), stack.getCount());
        }

        /** The stack in a slot, without counting a call. */
        ItemStack peek(int slot) {
            ItemResource resource = super.getResource(slot);
            return resource.isEmpty() ? ItemStack.EMPTY : resource.toStack(getAmountAsInt(slot));
        }
    }
}
