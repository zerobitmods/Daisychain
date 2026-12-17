package com.daisychain.block;

import net.minecraft.core.Direction;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.neoforged.neoforge.transfer.transaction.SnapshotJournal;
import net.neoforged.neoforge.transfer.transaction.TransactionContext;

/** Sparse face. Slot zero uses the original settings, including the parked direction. */
public final class ChannelFace {
    public static final int LIMIT = 8;
    public final Direction side;
    private final PipeDataBlockEntity[] rules = new PipeDataBlockEntity[LIMIT];
    private int present = 1, enabled = 1, inserts;
    private boolean paused;
    private long activity = Long.MIN_VALUE;

    ChannelFace(PipeDataBlockEntity owner, Direction side) {
        this.side = side;
        rules[0] = owner;
        inserts = (owner.extractMask() & (1 << side.get3DDataValue())) == 0 ? 1 : 0;
    }

    public PipeDataBlockEntity rule(int index) { return (present & (1<<index)) == 0 ? null : rules[index]; }
    public int first() { return Integer.numberOfTrailingZeros(present); }
    public int present() { return present; }
    public int enabled() { return enabled; }
    public int inserts() { return inserts; }
    public boolean paused() { return paused; }
    public int pulls() { return enabled & ~inserts; }
    public boolean mixed() { return pulls() != 0 && (enabled & inserts) != 0; }

    public boolean runs(int index, boolean insert) {
        return !paused && (enabled & (1 << index)) != 0 && ((inserts & (1 << index)) != 0) == insert;
    }
    public boolean allows(int index, int resource, boolean insert) {
        PipeDataBlockEntity rule = rules[index];
        if (!runs(index, insert) || !rule.carries(resource)) return false;
        return insert ? rule.acceptsResource(side,resource) : rule.pullsResource(side,resource);
    }

    // A rolled-back move must not light up the activity indicator.
    private final SnapshotJournal<Long> movement = new SnapshotJournal<>() {
        @Override protected Long createSnapshot() { return activity; }
        @Override protected void revertToSnapshot(Long before) { activity = before; }
    };

    public void moved(long now, TransactionContext transaction) {
        movement.updateSnapshots(transaction);
        moved(now);
    }

    public void moved(long now) { activity = now; }
    public boolean active(long now) { return !paused && enabled != 0 && activity >= now - 20; }

    void configure(int index, boolean insert, boolean on, boolean delete) {
        int bit = 1 << index;
        if (delete) {
            if (index != 0) rules[index] = null;
            present &= ~bit;
            inserts &= ~bit;
            enabled &= ~bit;
        } else {
            if (rules[index] == null) rules[index] = rules[0].newRule();
            present |= bit;
            inserts = insert ? inserts | bit : inserts & ~bit;
            enabled = on ? enabled | bit : enabled & ~bit;
        }
        activity = Long.MIN_VALUE;
    }

    void restorePause(boolean paused) { this.paused = paused; }

    public void togglePause() {
        paused = !paused;
        activity = Long.MIN_VALUE;
        rules[0].channelsChanged(side);
    }

    CompoundTag save(HolderLookup.Provider registry, boolean client) {
        CompoundTag out = new CompoundTag();
        out.putInt("Version",1);
        out.putInt("Present",present);
        out.putInt("Enabled",enabled);
        out.putInt("Insert",inserts);
        out.putBoolean("Paused",paused);
        for (int i=0; i<LIMIT; i++) {
            if (rule(i) == null) continue;
            CompoundTag rule = new CompoundTag();
            if (i != 0) rules[i].writeRule(rule,registry,client);
            if (!client) rule.putInt("FiltersExpected",rules[i].expectedFilters(side));
            out.put(Integer.toString(i),rule);
        }
        return out;
    }

    static ChannelFace read(PipeDataBlockEntity owner, Direction side, CompoundTag tag,
                            HolderLookup.Provider registry, boolean client) {
        ChannelFace face = new ChannelFace(owner,side);
        face.paused = tag.getBooleanOr("Paused", false);
        face.present = tag.getIntOr("Present", 0) & 255;
        if (face.present == 0) face.present = 1;
        face.enabled = tag.getIntOr("Enabled", 0) & face.present;
        face.inserts = tag.getIntOr("Insert", 0) & face.present;
        boolean valid = tag.getIntOr("Version", 0) == 1 && tag.get("Paused") instanceof ByteTag
                && tag.get("Present") instanceof IntTag
                && (tag.get("Insert") instanceof IntTag) && (tag.get("Enabled") instanceof IntTag)
                && face.present == tag.getIntOr("Present", 0) && face.enabled == tag.getIntOr("Enabled", 0)
                && face.inserts == tag.getIntOr("Insert", 0);
        for (int i=0; i<LIMIT; i++) {
            if ((face.present & (1 << i)) == 0) continue;
            CompoundTag rule = tag.getCompoundOrEmpty(Integer.toString(i));
            if (i != 0) {
                face.rules[i] = owner.newRule();
                face.rules[i].readRule(rule,registry);
            }
            if (!client && (!(rule.get("FiltersExpected") instanceof IntTag)
                    || face.rules[i].expectedFilters(side) != rule.getIntOr("FiltersExpected", 0))) valid = false;
        }
        if (!valid) {
            face.paused = true;
            face.enabled = 0;
        }
        return face;
    }
}
