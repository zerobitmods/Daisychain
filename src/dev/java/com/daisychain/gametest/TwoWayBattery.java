package com.daisychain.gametest;

import com.daisychain.Daisychain;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.capabilities.RegisterCapabilitiesEvent;
import net.neoforged.neoforge.transfer.energy.EnergyHandler;
import net.neoforged.neoforge.transfer.energy.SimpleEnergyHandler;
import net.neoforged.neoforge.transfer.transaction.TransactionContext;

/**
 * Step 169 (game tests only), energy blocks that answer "both ways" (no other dev hook uses these block entities):
 * a smoker is a half-full battery, a furnace a full battery, and a blast furnace a generator that says it can take
 * energy but refuses it (as Mekanism's generators do on their output face). Step 181: a brewing stand (flux point, in the
 * dev tag) and a campfire (unlinked flux plug) answer neither.
 */
@EventBusSubscriber(modid = Daisychain.MOD_ID)
public final class TwoWayBattery {
    private TwoWayBattery() {
    }

    @SubscribeEvent
    public static void register(RegisterCapabilitiesEvent event) {
        event.registerBlockEntity(Capabilities.Energy.BLOCK, BlockEntityType.SMOKER,
                (blockEntity, side) -> new SimpleEnergyHandler(100_000, 1_000, 1_000, 50_000));
        event.registerBlockEntity(Capabilities.Energy.BLOCK, BlockEntityType.FURNACE,
                (blockEntity, side) -> new SimpleEnergyHandler(100_000, 1_000, 1_000, 100_000));
        event.registerBlockEntity(Capabilities.Energy.BLOCK, BlockEntityType.BLAST_FURNACE,
                (blockEntity, side) -> new EnergyHandler() {
                    @Override
                    public long getAmountAsLong() {
                        return 0;
                    }

                    @Override
                    public long getCapacityAsLong() {
                        return 10_000;
                    }

                    @Override
                    public int insert(int amount, TransactionContext transaction) {
                        return 0;
                    }

                    @Override
                    public int extract(int amount, TransactionContext transaction) {
                        return Math.min(Math.max(amount, 0), 100);
                    }
                });
        // Step 181: a brewing stand stands in for a Flux Networks flux point (in the dev copy of the tag
        // daisychain:energy_auto_pull), a campfire for a Flux Plug that hasn't joined its network yet (not in it). Both
        // say they neither give nor take energy.
        event.registerBlockEntity(Capabilities.Energy.BLOCK, BlockEntityType.BREWING_STAND,
                (blockEntity, side) -> new SimpleEnergyHandler(10_000, 0, 0, 0));
        event.registerBlockEntity(Capabilities.Energy.BLOCK, BlockEntityType.CAMPFIRE,
                (blockEntity, side) -> new SimpleEnergyHandler(10_000, 0, 0, 0));
    }
}
