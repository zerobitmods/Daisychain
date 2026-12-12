package com.daisychain.network;

import com.daisychain.config.DaisychainConfig;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Container;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.DispenserBlockEntity;
import net.minecraft.world.level.block.entity.DropperBlockEntity;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import net.minecraft.world.level.block.entity.RandomizableContainerBlockEntity;
import net.minecraft.world.level.block.entity.TrappedChestBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.neoforged.neoforge.transfer.ResourceHandler;
import net.neoforged.neoforge.transfer.item.ItemResource;
import net.neoforged.neoforge.transfer.item.ItemStacksResourceHandler;
import net.neoforged.neoforge.transfer.item.VanillaContainerWrapper;

import javax.annotation.Nullable;

/**
 * Item handlers eligible for shared transactions are NeoForge's exact ItemStacksResourceHandler
 * and its own wrapper of a plain vanilla container (a single chest, trapped or
 * copper chest, barrel, hopper, dispenser or dropper of exactly the vanilla class). Moves between two of these run only
 * NeoForge's and the game's own code, which keeps every change in NeoForge's undo records: an insert that takes none
 * changes nothing, and taking what a slot shows gives exactly that. Step P61 lets such moves share one transaction across
 * transfers.
 * <p>
 * The vanilla proof (exact class and wrapper identity) runs once per handler
 * object, when it first shows up. Each later ask is a few field reads on the remembered block entity: it is still in the
 * world, is still a single chest, and has no loot table waiting (filling a chest from its loot table runs loot code).
 * One per cached capability (a destination's shared caps, a pull side); server thread only.
 */
public final class TrustCache {
    /** The handler the answer is for (a new handler object means a new block or a changed one: proved again). */
    @Nullable
    private Object handler;
    /** Its container, when proved trusted. */
    @Nullable
    private BlockEntity container;
    private boolean trusted;

    /**
     * Whether handler, the item handler of the block at pos, is trusted now. Never loads a chunk: the handler was just
     * read from a loaded block.
     */
    public boolean trusted(ServerLevel level, BlockPos pos, @Nullable ResourceHandler<ItemResource> handler) {
        if (handler == null) {
            return false;
        }
        // Step P72: the stock handler owns its slot list, journals changes per slot, and has no commit callback.
        // Even a subclass that only overrides onContentsChanged can depend on commit timing.
        if (handler.getClass() == ItemStacksResourceHandler.class) {
            if (handler != this.handler) {
                this.handler = handler;
                container = null;
                trusted = true;
            }
            // Recheck the switch on a cache hit. Toggling it must never undo a revocation.
            return trusted && DaisychainConfig.GROUP_STANDARD_ITEM_MOVES.getAsBoolean();
        }
        if (handler != this.handler) {
            BlockEntity found = level.getBlockEntity(pos);
            boolean plainType = found != null && plainType(found, handler);
            trusted = plainType && stillPlain(found);
            container = trusted ? found : null;
            // A plain chest still waiting for its loot (or one that is half of a double chest) may be plain later with
            // the same handler: proved again next time instead of being remembered as untrusted.
            this.handler = plainType && !trusted ? null : handler;
        }
        if (!trusted) {
            return false;
        }
        BlockEntity be = container;
        return !be.isRemoved() && stillPlain(be);
    }

    /**
     * Step P61: a trusted handler did something it can't do (threw, or gave other than it showed). It stays untrusted
     * until another handler object shows up there.
     */
    public void revoke() {
        trusted = false;
        container = null;
    }

    /** Forgets everything (the cached capability went away). */
    public void clear() {
        handler = null;
        container = null;
        trusted = false;
    }

    private static boolean plainType(BlockEntity be, ResourceHandler<ItemResource> handler) {
        Class<?> type = be.getClass();
        // Exact classes only: a subclass (another mod's chest) may change how slots behave.
        boolean plain = type == ChestBlockEntity.class || type == TrappedChestBlockEntity.class
                || type == BarrelBlockEntity.class || type == HopperBlockEntity.class
                || type == DispenserBlockEntity.class || type == DropperBlockEntity.class;
        // A double chest's handler is a combination NeoForge builds per ask, never the one kept wrapper: not proved.
        return plain && handler == VanillaContainerWrapper.of((Container) be);
    }

    private static boolean stillPlain(BlockEntity be) {
        if (be instanceof RandomizableContainerBlockEntity randomizable && randomizable.getLootTable() != null) {
            return false;
        }
        if (be instanceof ChestBlockEntity) {
            BlockState state = be.getBlockState();
            return state.hasProperty(ChestBlock.TYPE) && state.getValue(ChestBlock.TYPE) == ChestType.SINGLE;
        }
        return true;
    }
}
