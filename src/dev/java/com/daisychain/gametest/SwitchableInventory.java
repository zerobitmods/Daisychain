package com.daisychain.gametest;

import com.daisychain.network.NetworkManager;
import com.daisychain.Daisychain;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.fml.loading.FMLEnvironment;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.capabilities.RegisterCapabilitiesEvent;
import net.neoforged.neoforge.transfer.ResourceHandler;
import net.neoforged.neoforge.transfer.item.ItemResource;
import net.neoforged.neoforge.transfer.item.ItemStacksResourceHandler;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Step 111: development game only (never in a real modpack). An enchanting table gets an inventory that a game test
 * can switch on and off without any block update, the way a Mekanism machine's Side Config does. Off by default, so
 * enchanting tables behave as in vanilla unless a test switches one on.
 */
@EventBusSubscriber(modid = Daisychain.MOD_ID)
public final class SwitchableInventory {
    private static final Map<BlockPos, ResourceHandler<ItemResource>> OPEN = new ConcurrentHashMap<>();
    /** Step P61: lookups of a table's capability, and those made while the pipes' shared root was open. */
    static int asked;
    static int askedInGroup;

    private SwitchableInventory() {
    }

    /** Switches the table at pos (absolute) on or off. The caller then calls level.invalidateCapabilities(pos). */
    public static void set(BlockPos pos, boolean open) {
        if (open) {
            OPEN.computeIfAbsent(pos.immutable(), p -> new ItemStacksResourceHandler(1));
        } else {
            OPEN.remove(pos);
        }
    }

    /** Review R1/R7: the table at pos (absolute) offers exactly this inventory (see TestInventories). */
    public static void setHandler(BlockPos pos, ResourceHandler<ItemResource> handler) {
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

    // Capability registration is a mod-bus event; FML sends it to the mod bus automatically.
    @SubscribeEvent
    public static void register(RegisterCapabilitiesEvent event) {
        if (FMLEnvironment.isProduction()) {
            return;
        }
        event.registerBlockEntity(Capabilities.Item.BLOCK, BlockEntityType.ENCHANTING_TABLE,
                (table, side) -> {
                    asked++;
                    if (NetworkManager.groupOpenForTest()) {
                        askedInGroup++; // step P61: another mod's capability code ran inside the shared root
                    }
                    if (BROKEN.contains(table.getBlockPos())) {
                        throw new IllegalStateException("test block: its capability lookup throws");
                    }
                    return OPEN.get(table.getBlockPos());
                });
    }
}
