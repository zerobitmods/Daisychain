package com.daisychain.gametest;

import com.daisychain.Daisychain;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.TicketType;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.registries.RegisterEvent;

/**
 * Step P4 (26.1 port): the chunk ticket the far-away game tests hold their chunks with. Since 1.21.5 ticket types are
 * registry entries (no longer made with TicketType.create). Like the 1.21.1 test tickets: loads and ticks the chunks,
 * never saved, no timeout. Development runs only.
 */
@EventBusSubscriber(modid = Daisychain.MOD_ID)
public final class TestTickets {
    static final TicketType TICKET = new TicketType(TicketType.NO_TIMEOUT,
            TicketType.FLAG_LOADING | TicketType.FLAG_SIMULATION);

    private TestTickets() {
    }

    @SubscribeEvent
    public static void register(RegisterEvent event) {
        event.register(Registries.TICKET_TYPE,
                helper -> helper.register(Identifier.fromNamespaceAndPath(Daisychain.MOD_ID, "test_chunks"), TICKET));
    }
}
