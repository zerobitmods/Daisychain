package com.daisychain.gametest;

import com.daisychain.Daisychain;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.fml.loading.FMLEnvironment;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.capabilities.RegisterCapabilitiesEvent;
import net.neoforged.neoforge.items.IItemHandler;
import net.neoforged.neoforge.items.ItemStackHandler;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Step 111: development game only (never in a real modpack). An enchanting table gets an inventory that a game test
 * can switch on and off without any block update, the way a Mekanism machine's Side Config does. Off by default, so
 * enchanting tables behave as in vanilla unless a test switches one on.
 */
@EventBusSubscriber(modid = Daisychain.MOD_ID, bus = EventBusSubscriber.Bus.MOD)
public final class SwitchableInventory {
    private static final Map<BlockPos, IItemHandler> OPEN = new ConcurrentHashMap<>();

    private SwitchableInventory() {
    }

    /** Switches the table at pos (absolute) on or off. The caller then calls level.invalidateCapabilities(pos). */
    public static void set(BlockPos pos, boolean open) {
        if (open) {
            OPEN.computeIfAbsent(pos.immutable(), p -> new ItemStackHandler(1));
        } else {
            OPEN.remove(pos);
        }
    }

    /** Review R1/R7: the table at pos (absolute) offers exactly this inventory (see TestInventories). */
    public static void setHandler(BlockPos pos, IItemHandler handler) {
        OPEN.put(pos.immutable(), handler);
    }

    private static final java.util.Set<BlockPos> BROKEN = ConcurrentHashMap.newKeySet();

    /** While on, looking up the inventory of the table at pos (absolute) throws: another mod's broken provider. */
    static void breakLookup(BlockPos pos, boolean on) {
        if (on) {
            BROKEN.add(pos.immutable());
        } else {
            BROKEN.remove(pos);
        }
    }

    private static IItemHandler lookUp(BlockPos pos) {
        if (BROKEN.contains(pos)) {
            throw new IllegalStateException("test block: its capability lookup throws");
        }
        return OPEN.get(pos);
    }

    @SubscribeEvent
    public static void register(RegisterCapabilitiesEvent event) {
        if (FMLEnvironment.production) {
            return;
        }
        event.registerBlockEntity(Capabilities.ItemHandler.BLOCK, BlockEntityType.ENCHANTING_TABLE,
                (table, side) -> lookUp(table.getBlockPos()));
    }
}
