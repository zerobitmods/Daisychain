package com.daisychain.compat.jei;

import com.daisychain.Daisychain;
import com.daisychain.client.PullSideScreen;
import com.daisychain.registry.ModItems;
import mezz.jei.api.IModPlugin;
import mezz.jei.api.JeiPlugin;
import mezz.jei.api.constants.VanillaTypes;
import mezz.jei.api.gui.handlers.IGuiContainerHandler;
import com.daisychain.item.FacadeRecipe;
import mezz.jei.api.registration.IGuiHandlerRegistration;
import mezz.jei.api.registration.IRecipeRegistration;
import mezz.jei.api.registration.ISubtypeRegistration;
import mezz.jei.api.registration.IVanillaCategoryExtensionRegistration;
import mezz.jei.api.runtime.IJeiRuntime;
import net.minecraft.client.renderer.Rect2i;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;

import java.util.List;

/**
 * Optional JEI integration (step 28). JEI finds this class through the @JeiPlugin annotation and only when JEI is
 * installed, so Daisychain never loads it (or needs JEI) otherwise. Nothing else in Daisychain refers to this package.
 * - Items and fluids can be dragged from JEI's list onto empty filter slots.
 * - Shift+click an item or fluid in JEI's list (or bookmarks) while a side settings screen is open: it is listed in
 *   the first empty filter slot (JeiShiftClick).
 * - The internal daisychain:fluid item (how fluid filter entries are stored) is hidden from JEI's list.
 * - Step F62 (port of 136): the facade recipes and an info page (FacadeJeiRecipes).
 */
@JeiPlugin
public final class DaisychainJeiPlugin implements IModPlugin {
    private static final ResourceLocation UID = new ResourceLocation(Daisychain.MOD_ID, "jei_plugin");

    @Override
    public ResourceLocation getPluginUid() {
        return UID;
    }

    /** Step F62 (port of 136): each facade cover is its own JEI entry. */
    @Override
    public void registerItemSubtypes(ISubtypeRegistration registration) {
        registration.registerSubtypeInterpreter(ModItems.FACADE.get(), FacadeJeiRecipes.SUBTYPES);
    }

    /** Step F62: the special facade recipe gets a crafting page (example blocks cycling with their facades). */
    @Override
    public void registerVanillaCategoryExtensions(IVanillaCategoryExtensionRegistration registration) {
        FacadeJeiRecipes.reset(); // a fresh block list for this JEI start (tags may have changed)
        registration.getCraftingCategory().addCategoryExtension(FacadeRecipe.class, FacadeJeiRecipes::extensionFor);
    }

    /** Step F62: the transparent facade example recipe and the facade info page. */
    @Override
    public void registerRecipes(IRecipeRegistration registration) {
        FacadeJeiRecipes.register(registration);
    }

    @Override
    public void registerGuiHandlers(IGuiHandlerRegistration registration) {
        registration.addGhostIngredientHandler(PullSideScreen.class, new FilterGhostHandler());
        registration.addGuiContainerHandler(PullSideScreen.class, new IGuiContainerHandler<PullSideScreen>() {
            @Override
            public List<Rect2i> getGuiExtraAreas(PullSideScreen screen) {
                return screen.jeiAreas();
            }
        });
    }

    @Override
    public void onRuntimeAvailable(IJeiRuntime runtime) {
        runtime.getIngredientManager().removeIngredientsAtRuntime(VanillaTypes.ITEM_STACK,
                List.of(new ItemStack(ModItems.FLUID_GHOST.get()), new ItemStack(ModItems.CHEMICAL_GHOST.get()),
                        new ItemStack(ModItems.MISSING_GHOST.get())));
        if (!com.daisychain.compat.Chemicals.mekanismLoaded()) {
            // Step 173: the gas pipe is always registered but only useful (and craftable) with Mekanism.
            runtime.getIngredientManager().removeIngredientsAtRuntime(VanillaTypes.ITEM_STACK,
                    List.of(new ItemStack(ModItems.GAS_PIPE.get())));
        }
        JeiShiftClick.setRuntime(runtime);
    }

    @Override
    public void onRuntimeUnavailable() {
        JeiShiftClick.setRuntime(null);
    }
}
