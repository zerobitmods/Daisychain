package com.daisychain.compat.mekanism;

import com.daisychain.compat.ChemicalOps;
import com.daisychain.compat.Chemicals;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.neoforged.neoforge.capabilities.RegisterCapabilitiesEvent;

import javax.annotation.Nullable;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * 26.1 port: stand-in for the Mekanism hookup. Mekanism has no 26.1 release yet, so this line names no Mekanism class
 * and {@link Chemicals} treats Mekanism as not installed: nothing here is ever called. Same methods as the 1.21.1
 * hookup (branch main), so the rest of the mod is unchanged; the real one comes back when Mekanism ships for 26.1.
 */
public final class MekanismChemicals {
    public static final ChemicalOps<Object, Object> OPS = null;

    private MekanismChemicals() {
    }

    private static IllegalStateException off() {
        return new IllegalStateException("Daisychain has no Mekanism hookup on 26.1 yet");
    }

    public static boolean hasHandler(Level level, BlockPos pos, Direction side) {
        return false;
    }

    @Nullable
    public static Object newCache(ServerLevel level, BlockPos pos, Direction side, @Nullable BooleanSupplier onValid,
                                  @Nullable Runnable onInvalidate) {
        return null;
    }

    @Nullable
    public static Object handler(Object cache) {
        return null;
    }

    public static boolean mekanismBlocksOfferIt(RegisterCapabilitiesEvent event) {
        return false;
    }

    public static void offerPipeHandlers(RegisterCapabilitiesEvent event, Block... pipes) {
        throw off();
    }

    public static boolean exists(Identifier id) {
        return false;
    }

    @Nullable
    public static Object byId(Identifier id) {
        return null;
    }

    public static Object tagKey(Identifier tag) {
        throw off();
    }

    public static boolean tagExists(Identifier tag) {
        return false;
    }

    public static List<String> tagsOf(Identifier id) {
        return List.of();
    }

    public static List<String> allTagNames() {
        return List.of();
    }

    @Nullable
    public static Identifier idInItem(ItemStack stack) {
        return null;
    }

    @Nullable
    public static Identifier idOfIngredient(Object ingredient) {
        return null;
    }

    @Nullable
    public static Component name(Identifier id) {
        return null;
    }

    @Nullable
    public static Chemicals.Look look(Identifier id) {
        return null;
    }
}
