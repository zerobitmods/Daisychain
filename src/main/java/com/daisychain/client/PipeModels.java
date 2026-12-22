package com.daisychain.client;

import com.daisychain.Daisychain;
import com.daisychain.config.DaisychainClientConfig;
import net.minecraft.client.Minecraft;
import net.neoforged.fml.event.config.ModConfigEvent;
import net.minecraft.core.Direction;
import net.minecraft.resources.Identifier;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ModelEvent;
import net.neoforged.neoforge.client.event.RegisterBlockStateModels;

import java.util.function.Consumer;

/**
 * Step 42 (reworked in step 55): the pipe part models (assets/daisychain/models/block/pipe/<type>/, made by
 * scripts/pipe_models.py): the core faces (core_<face>_<mask>), the arms (link / insert / pull ... per side), the plugs
 * and node (a lone pipe). 26.1 port (step P16): the blockstate files name the "daisychain:pipe" model type
 * (PipeBlockModel), which loads these parts itself; a missing part shows as the missing-texture cube. Client only.
 */
@EventBusSubscriber(modid = Daisychain.MOD_ID, value = Dist.CLIENT)
public final class PipeModels {
    /** Indexed like PipeBlockModel.LINK / INSERT / PULL / END / ... / CAP. */
    static final String[] PIECES = {"link", "insert", "pull", "end", "pullend", "insertend", "pulllone", "insertlone",
            "cap"}; // Step 146: "cap" = the flat end cap toward a covered pipe (PipeBlockModel.CAP)

    private PipeModels() {
    }

    static Identifier partId(String type, String name) {
        return Identifier.fromNamespaceAndPath(Daisychain.MOD_ID, "block/pipe/" + type + "/" + name);
    }

    static String sideName(int side) {
        return Direction.from3DDataValue(side).getSerializedName();
    }

    /** Step 146: closes the grooves where two arms at right angles meet at the core. */
    static String plugName(int a, int b) {
        return "plug_" + sideName(a) + "_" + sideName(b);
    }

    static String coreName(int side, int mask) {
        return "core_" + sideName(side) + "_" + mask;
    }

    /** Every part model one pipe type uses. */
    static void forEachPart(String type, Consumer<Identifier> out) {
        out.accept(partId(type, "node"));
        out.accept(partId(type, "core_all"));
        for (int side = 0; side < 6; side++) {
            for (int mask = 0; mask < PipeBlockModel.CORE_MASKS; mask++) {
                out.accept(partId(type, coreName(side, mask)));
            }
            for (int other = side + 1; other < 6; other++) {
                if (other / 2 != side / 2) {
                    out.accept(partId(type, plugName(side, other)));
                }
            }
        }
        for (String piece : PIECES) {
            for (int side = 0; side < 6; side++) {
                out.accept(partId(type, piece + "_" + sideName(side)));
            }
        }
    }

    @SubscribeEvent
    public static void registerModelType(RegisterBlockStateModels event) {
        event.registerModel(Identifier.fromNamespaceAndPath(Daisychain.MOD_ID, "pipe"), PipeBlockModel.Unbaked.MAP_CODEC);
    }

    /** Models and textures were loaded again (a resource pack): the wrench view still holds places in the old texture map. */
    @SubscribeEvent
    public static void onModelsLoaded(ModelEvent.BakingCompleted event) {
        WrenchCoverOverlay.start();
    }

    /** Step 90: the energy glow setting as last drawn, so a change redraws the world's pipes once. */
    private static Boolean drawnGlow;

    /** Step 90: the client config changed (settings screen or file): if the energy glow changed, redraw chunks. */
    @SubscribeEvent
    public static void onConfigReload(ModConfigEvent.Reloading event) {
        if (event.getConfig().getSpec() != DaisychainClientConfig.SPEC) {
            return;
        }
        boolean glow = DaisychainClientConfig.energyGlow();
        boolean colours = PipeTints.refresh(); // step 147: the pipe colours changed (screen or file)
        if (drawnGlow != null && drawnGlow != glow || colours) {
            Minecraft minecraft = Minecraft.getInstance();
            minecraft.execute(() -> {
                if (minecraft.levelRenderer != null) {
                    minecraft.levelRenderer.allChanged();
                }
            });
        }
        drawnGlow = glow;
    }

    @SubscribeEvent
    public static void onConfigLoad(ModConfigEvent.Loading event) {
        if (event.getConfig().getSpec() == DaisychainClientConfig.SPEC) {
            drawnGlow = DaisychainClientConfig.energyGlow();
            PipeTints.refresh();
        }
    }
}
