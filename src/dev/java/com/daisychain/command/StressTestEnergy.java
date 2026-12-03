package com.daisychain.command;

import com.daisychain.Daisychain;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.fml.loading.FMLEnvironment;
import net.neoforged.neoforge.capabilities.Capabilities;
import net.neoforged.neoforge.capabilities.RegisterCapabilitiesEvent;
import net.neoforged.neoforge.transfer.energy.EnergyHandler;
import net.neoforged.neoforge.transfer.transaction.SnapshotJournal;
import net.neoforged.neoforge.transfer.transaction.TransactionContext;

import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Step 87 (zerobit): test-only energy blocks for /daisychain stress energy. Vanilla has no batteries, so in the
 * development game only (never in a real modpack) two vanilla blocks get an energy storage: a daylight detector is an
 * endless source (gives any amount, takes none) and a lectern an endless sink (takes any amount, holds none; step 100: it counts what arrives). That
 * makes every energy pipe move energy on every tick, the busiest case.
 */
@EventBusSubscriber(modid = Daisychain.MOD_ID)
public final class StressTestEnergy {
    /** True in the development game (./gradlew runClient), where the test blocks exist. */
    public static final boolean AVAILABLE = !FMLEnvironment.isProduction();

    static final EnergyHandler SOURCE = new EnergyHandler() {
        @Override
        public int insert(int amount, TransactionContext transaction) {
            return 0;
        }

        @Override
        public int extract(int amount, TransactionContext transaction) {
            return Math.max(0, amount);
        }

        /**
         * 26.1 (step P7): half full, like a running generator. A full block can't be told from a full battery on 26.1,
         * so it wouldn't start a pull side on its own; a generator with room that gives and refuses does.
         */
        @Override
        public long getAmountAsLong() {
            return Integer.MAX_VALUE / 2;
        }

        @Override
        public long getCapacityAsLong() {
            return Integer.MAX_VALUE;
        }
    };

    /**
     * Step 100: one counting sink per lectern. It still takes any amount and keeps none of it, but it remembers how much
     * arrived: Jade (and anything else reading "stored energy") shows the FE it received during the last game tick, so
     * the number is the flow rate in FE/t; the game tests read the running total.
     */
    private static final Map<BlockEntity, CountingSink> SINKS = Collections.synchronizedMap(new WeakHashMap<>());

    /** Step 100: total FE this lectern has taken in, for the game tests. 0 if it never got any. */
    public static long received(BlockEntity lectern) {
        CountingSink sink = SINKS.get(lectern);
        return sink == null ? 0 : sink.total;
    }

    private static CountingSink sinkFor(BlockEntity lectern) {
        return SINKS.computeIfAbsent(lectern, CountingSink::new);
    }

    /** 26.1 port (step P4): an EnergyHandler; what it counts follows the transaction it arrived in. */
    static final class CountingSink extends SnapshotJournal<long[]> implements EnergyHandler {
        private final BlockEntity owner;
        private long total;
        /** Game time the counter below belongs to, the FE received in that tick, and in the tick before it. */
        private long tick = Long.MIN_VALUE;
        private long thisTick;
        private long lastTick;

        CountingSink(BlockEntity owner) {
            this.owner = owner;
        }

        private void roll() {
            long now = owner.getLevel() == null ? 0 : owner.getLevel().getGameTime();
            if (now != tick) {
                lastTick = now == tick + 1 ? thisTick : 0;
                thisTick = 0;
                tick = now;
            }
        }

        @Override
        public int insert(int amount, TransactionContext transaction) {
            int n = Math.max(0, amount);
            if (n > 0) {
                updateSnapshots(transaction);
                roll();
                thisTick += n;
                total += n;
            }
            return n;
        }

        @Override
        public int extract(int amount, TransactionContext transaction) {
            return 0;
        }

        /** The FE received during the last full tick (the flow rate), so Jade's number moves while power flows. */
        @Override
        public long getAmountAsLong() {
            if (!isInTransaction()) {
                roll();
            }
            return lastTick;
        }

        @Override
        public long getCapacityAsLong() {
            return Integer.MAX_VALUE;
        }

        @Override
        protected long[] createSnapshot() {
            return new long[]{total, tick, thisTick, lastTick};
        }

        @Override
        protected void revertToSnapshot(long[] snapshot) {
            total = snapshot[0];
            tick = snapshot[1];
            thisTick = snapshot[2];
            lastTick = snapshot[3];
        }
    }

    private StressTestEnergy() {
    }

    // Capability registration is a mod-bus event; FML sends it to the mod bus automatically.
    @SubscribeEvent
    public static void register(RegisterCapabilitiesEvent event) {
        if (!AVAILABLE) {
            return;
        }
        event.registerBlockEntity(Capabilities.Energy.BLOCK, BlockEntityType.DAYLIGHT_DETECTOR,
                (blockEntity, side) -> SOURCE);
        event.registerBlockEntity(Capabilities.Energy.BLOCK, BlockEntityType.LECTERN,
                (blockEntity, side) -> sinkFor(blockEntity));
    }
}
