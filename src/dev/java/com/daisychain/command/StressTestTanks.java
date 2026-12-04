package com.daisychain.command;

import com.daisychain.Daisychain;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.material.Fluids;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.fml.loading.FMLEnvironment;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.capabilities.RegisterCapabilitiesEvent;
import net.neoforged.neoforge.fluids.FluidStack;
import net.neoforged.neoforge.transfer.fluid.FluidResource;
import net.neoforged.neoforge.transfer.fluid.FluidStacksResourceHandler;

import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Test-only fluid tanks for /daisychain stress tanks and mixedtanks (2026-12-03). Cauldrons, the only vanilla fluid
 * blocks, change their block every time they fill or empty, which costs far more than a modded tank does (and much more
 * on NeoForge 26.1, whose cauldron handler writes the block several times per move). In the development game only, a
 * jigsaw block gets a {@value #CAPACITY} mB tank that marks its block entity changed whenever its contents change, the
 * way modded tanks are usually built (26.1: a FluidStacksResourceHandler whose onContentsChanged calls setChanged;
 * NeoForge calls it once per changed tank when the transaction commits).
 *
 * The tanks live in memory only: after the world is reloaded the jigsaw blocks are plain again, so build the test
 * again. Only the jigsaw blocks the stress command builds are tanks (make).
 */
@EventBusSubscriber(modid = Daisychain.MOD_ID)
public final class StressTestTanks {
    /** True in the development game (./gradlew runClient), where the test tanks exist. */
    public static final boolean AVAILABLE = !FMLEnvironment.isProduction();
    /** mB per tank (16 buckets). */
    static final int CAPACITY = 16_000;

    private static final Map<BlockEntity, Tank> TANKS = Collections.synchronizedMap(new WeakHashMap<>());

    private StressTestTanks() {
    }

    /** Turns the jigsaw block at pos into a test tank, full of water or empty (call before placing the pipes). */
    public static void make(ServerLevel level, BlockPos pos, boolean full) {
        BlockEntity owner = level.getBlockEntity(pos);
        if (owner == null) {
            return;
        }
        Tank tank = TANKS.computeIfAbsent(owner, Tank::new);
        tank.set(0, full ? FluidResource.of(Fluids.WATER) : FluidResource.EMPTY, full ? CAPACITY : 0);
        level.invalidateCapabilities(pos); // anything that already asked this block sees the tank now
    }

    /** mB of fluid in the test tank at pos, or -1 if there is none (for the game test). */
    public static int amount(ServerLevel level, BlockPos pos) {
        BlockEntity owner = level.getBlockEntity(pos);
        Tank tank = owner == null ? null : TANKS.get(owner);
        return tank == null ? -1 : tank.getAmountAsInt(0);
    }

    /** A plain tank, as mods build them: marks its block entity changed on every change. */
    static final class Tank extends FluidStacksResourceHandler {
        private final BlockEntity owner;

        Tank(BlockEntity owner) {
            super(1, CAPACITY);
            this.owner = owner;
        }

        @Override
        protected void onContentsChanged(int index, FluidStack previousContents) {
            owner.setChanged();
        }
    }

    // Capability registration is a mod-bus event; FML sends it to the mod bus automatically.
    @SubscribeEvent
    public static void register(RegisterCapabilitiesEvent event) {
        if (!AVAILABLE) {
            return;
        }
        event.registerBlockEntity(Capabilities.Fluid.BLOCK, BlockEntityType.JIGSAW,
                (blockEntity, side) -> TANKS.get(blockEntity)); // null for every jigsaw block that isn't a tank
    }
}
