package com.daisychain.client;

import com.daisychain.Daisychain;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModContainer;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.client.gui.IConfigScreenFactory;

/** Client-only setup. Adds a Config button for Daisychain in the mod list (client hints; server settings in singleplayer). */
@Mod(value = Daisychain.MOD_ID, dist = Dist.CLIENT)
public final class DaisychainClient {
    public DaisychainClient(IEventBus modBus, ModContainer container) {
        // Step 147: a small hub first: Pipe colours, or the other settings (ConfigurationScreen).
        container.registerExtensionPoint(IConfigScreenFactory.class, DaisychainSettingsScreen::new);
        modBus.addListener(FacadeMassPreview::registerLayers);
    }
}
