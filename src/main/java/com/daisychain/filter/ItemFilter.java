package com.daisychain.filter;

import com.daisychain.Daisychain;
import com.daisychain.block.PipeKind;
import com.daisychain.compat.ChemicalOps;
import com.daisychain.compat.Chemicals;
import com.daisychain.registry.ModDataComponents;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.TagKey;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.material.Fluid;
import net.neoforged.neoforge.fluids.FluidStack;
import net.neoforged.neoforge.fluids.SimpleFluidContent;

import javax.annotation.Nullable;
import java.util.Arrays;

/**
 * The filter of one pull side: up to 54 "ghost" entries (copies of an item, never real items), each with a match mode:
 * the item, the item with exactly its data, a tag, or a whole mod.
 * Entries are compiled into lookup structures whenever they change, so checking an item never allocates:
 * ITEM entries are one hash lookup; DATA entries only compare data for items that have DATA entries;
 * TAG entries check the item's tags; MOD entries are one hash lookup on the item's mod id.
 * Fluid pipes use the same class with fluid entries (FluidGhost, step 27): the same four modes apply to the fluid
 * (fluid, fluid + data, fluid tag, mod), compiled into their own lookups and checked with testFluid.
 * Gas pipes (and universal chemical tabs) use chemical entries (ChemicalGhost, step 178): chemical, chemical tag or mod
 * (chemicals carry no data). The entry holds only the chemical's name; rebuild looks the chemical and its tags up
 * through compat.Chemicals, so testChemical compares chemicals by identity and never touches a registry by name.
 */
public final class ItemFilter {
    public static final int SIZE = 54;
    /** Item data bigger than this (saved size in bytes) isn't stored, so huge items can't bloat world saves. */
    public static final int MAX_DATA_BYTES = 1024;
    /** Per-entry numbers: which one. */
    public static final int BATCH = 0;
    public static final int KEEP = 1;
    public static final int FILL = 2;
    /** A per-entry number that isn't set: the side's value is used. */
    public static final int UNSET = -1;

    private final ItemStack[] entries = new ItemStack[SIZE];
    private final MatchMode[] modes = new MatchMode[SIZE];
    /** TAG mode only: the item tag (item entries) or the fluid tag (fluid entries). */
    private final TagKey<Item>[] tags;
    private final TagKey<Fluid>[] fluidTags;
    /** True for entries that are fluids (FluidGhost). Set by rebuild. */
    private final boolean[] fluidEntry = new boolean[SIZE];
    /** Step 178: true for entries that are chemicals (ChemicalGhost). Set by rebuild. */
    private final boolean[] chemicalEntry = new boolean[SIZE];
    /** Step 178, TAG mode on chemical entries: the tag's name (kept as a name so it saves without Mekanism). */
    private final Identifier[] chemicalTagIds = new Identifier[SIZE];
    /** Compiled per chemical entry: the chemical (ITEM mode) or tag key (TAG mode) from compat.Chemicals, or null. */
    private final Object[] chemicalOf = new Object[SIZE];
    private final Object[] chemicalTagOf = new Object[SIZE];
    /** Per entry: its own Batch / Keep in source / Fill destination to, or UNSET. Indexed [BATCH|KEEP|FILL][slot]. */
    private final int[][] numbers = new int[3][SIZE];
    /** What filter slots show: a copy of the entry, plus FilterMatch (unless ITEM mode) and FilterNumbers (if set). */
    private final ItemStack[] display = new ItemStack[SIZE];
    /** MOD mode only: the mod id, so lookups don't touch the registry. */
    private final String[] modValues = new String[SIZE];

    // Compiled form, rebuilt on every edit.
    private int entryCount;
    /** Step P68: marks a saved entry whose item couldn't be written; it loads as a missing entry (MissingGhost). */
    public static final String SAVE_FAILED = "SaveFailed";
    private final ReferenceOpenHashSet<Item> items = new ReferenceOpenHashSet<>();
    private final Reference2ObjectOpenHashMap<Item, ObjectArrayList<ItemStack>> dataByItem = new Reference2ObjectOpenHashMap<>();
    private final ObjectArrayList<TagKey<Item>> tagList = new ObjectArrayList<>();
    private final ObjectOpenHashSet<String> mods = new ObjectOpenHashSet<>();
    private final ReferenceOpenHashSet<Fluid> fluids = new ReferenceOpenHashSet<>();
    private final Reference2ObjectOpenHashMap<Fluid, ObjectArrayList<FluidStack>> fluidDataByFluid =
            new Reference2ObjectOpenHashMap<>();
    private final ObjectArrayList<TagKey<Fluid>> fluidTagList = new ObjectArrayList<>();
    private final ObjectOpenHashSet<String> fluidMods = new ObjectOpenHashSet<>();
    private final ReferenceOpenHashSet<Object> chemicals = new ReferenceOpenHashSet<>();
    private final ObjectArrayList<Object> chemicalTagList = new ObjectArrayList<>();
    private final ObjectOpenHashSet<String> chemicalMods = new ObjectOpenHashSet<>();
    private boolean hasOverrides;
    private boolean hasKeepOverride;
    private boolean hasFillOverride;

    @SuppressWarnings("unchecked")
    public ItemFilter() {
        tags = new TagKey[SIZE];
        fluidTags = new TagKey[SIZE];
        clear();
    }

    /** True if at least one entry is set. An empty filter lets everything through. */
    public boolean isActive() {
        return entryCount > 0;
    }

    /**
     * Allow mode (deny = false): only matching items pass. Deny mode: everything except matching items passes.
     * Only call this on an active filter.
     */
    public boolean test(ItemStack stack, boolean deny) {
        return matches(stack) != deny;
    }

    private boolean matches(ItemStack stack) {
        Item item = stack.getItem();
        if (items.contains(item)) {
            return true;
        }
        if (!dataByItem.isEmpty()) {
            ObjectArrayList<ItemStack> withData = dataByItem.get(item);
            if (withData != null) {
                for (int i = 0; i < withData.size(); i++) {
                    if (ItemStack.isSameItemSameComponents(withData.get(i), stack)) {
                        return true;
                    }
                }
            }
        }
        for (int i = 0; i < tagList.size(); i++) {
            if (stack.is(tagList.get(i))) {
                return true;
            }
        }
        return !mods.isEmpty() && mods.contains(modId(item));
    }

    /**
     * Fluid pipes: Allow mode passes only matching fluids, Deny mode everything else. Only call on an active filter.
     * No allocation.
     */
    public boolean testFluid(FluidStack stack, boolean deny) {
        return matchesFluid(stack) != deny;
    }

    private boolean matchesFluid(FluidStack stack) {
        Fluid fluid = stack.getFluid();
        if (fluids.contains(fluid)) {
            return true;
        }
        if (!fluidDataByFluid.isEmpty()) {
            ObjectArrayList<FluidStack> withData = fluidDataByFluid.get(fluid);
            if (withData != null) {
                for (int i = 0; i < withData.size(); i++) {
                    if (FluidStack.isSameFluidSameComponents(withData.get(i), stack)) {
                        return true;
                    }
                }
            }
        }
        for (int i = 0; i < fluidTagList.size(); i++) {
            if (stack.is(fluidTagList.get(i))) {
                return true;
            }
        }
        return !fluidMods.isEmpty() && fluidMods.contains(FluidGhost.modId(fluid));
    }

    /**
     * Step 178, chemical filters: Allow mode passes only matching chemicals, Deny mode everything else. chemical comes
     * from ops.chemical. Only call on an active filter, and only where Mekanism errors are caught (ChemicalTransfer).
     * No allocation.
     */
    public boolean testChemical(ChemicalOps<?, ?> ops, Object chemical, boolean deny) {
        return matchesChemical(ops, chemical) != deny;
    }

    private boolean matchesChemical(ChemicalOps<?, ?> ops, Object chemical) {
        if (chemicals.contains(chemical)) {
            return true;
        }
        for (int i = 0; i < chemicalTagList.size(); i++) {
            if (ops.hasTag(chemical, chemicalTagList.get(i))) {
                return true;
            }
        }
        return !chemicalMods.isEmpty() && chemicalMods.contains(ops.modId(chemical));
    }

    /**
     * Step 178: the chemical entry whose amounts apply to this chemical (chemical, then tag, then mod; lowest slot on a
     * tie), or -1. Only chemical entries count. No allocation.
     */
    public int entryForChemical(ChemicalOps<?, ?> ops, Object chemical) {
        String mod = null;
        int best = -1;
        int bestRank = -1;
        for (int i = 0; i < SIZE; i++) {
            if (!chemicalEntry[i]) {
                continue;
            }
            MatchMode mode = modes[i];
            int rank = switch (mode) {
                case DATA -> 3; // never set on chemical entries
                case ITEM -> 2;
                case TAG -> 1;
                case MOD -> 0;
            };
            if (rank <= bestRank) {
                continue;
            }
            boolean match;
            switch (mode) {
                case ITEM -> match = chemicalOf[i] == chemical;
                case TAG -> match = chemicalTagOf[i] != null && ops.hasTag(chemical, chemicalTagOf[i]);
                case MOD -> {
                    if (mod == null) {
                        mod = ops.modId(chemical);
                    }
                    match = mod.equals(modValues[i]);
                }
                default -> match = false;
            }
            if (match) {
                best = i;
                bestRank = rank;
            }
        }
        return best;
    }

    /** True if any entry has its own Batch, Keep or Fill. Only then is entryFor worth calling. */
    public boolean hasOverrides() {
        return hasOverrides;
    }

    public boolean hasKeepOverride() {
        return hasKeepOverride;
    }

    public boolean hasFillOverride() {
        return hasFillOverride;
    }

    /**
     * The entry whose numbers apply to this item: the most specific matching entry (item + data, then item, then
     * tag, then mod; the lowest slot wins a tie), or -1. That entry's UNSET numbers fall back to the side's.
     * No allocation; only called when hasOverrides() is true.
     */
    public int entryFor(ItemStack stack) {
        Item item = stack.getItem();
        String mod = null;
        int best = -1;
        int bestRank = -1;
        for (int i = 0; i < SIZE; i++) {
            ItemStack entry = entries[i];
            if (entry.isEmpty() || fluidEntry[i] || chemicalEntry[i]) {
                continue;
            }
            MatchMode mode = modes[i];
            int rank = switch (mode) {
                case DATA -> 3;
                case ITEM -> 2;
                case TAG -> 1;
                case MOD -> 0;
            };
            if (rank <= bestRank) {
                continue;
            }
            boolean match;
            switch (mode) {
                case DATA -> match = ItemStack.isSameItemSameComponents(entry, stack);
                case ITEM -> match = entry.is(item);
                case TAG -> match = stack.is(tags[i]);
                default -> {
                    if (mod == null) {
                        mod = modId(item);
                    }
                    match = mod.equals(modValues[i]);
                }
            }
            if (match) {
                best = i;
                bestRank = rank;
                if (rank == 3) {
                    break;
                }
            }
        }
        return best;
    }

    /**
     * Fluid pipes: the entry whose amounts apply to this fluid, by the same rule as entryFor (fluid + data, then fluid,
     * then fluid tag, then mod; lowest slot on a tie), or -1. Only fluid entries count. No allocation.
     */
    public int entryForFluid(FluidStack stack) {
        Fluid fluid = stack.getFluid();
        String mod = null;
        int best = -1;
        int bestRank = -1;
        for (int i = 0; i < SIZE; i++) {
            if (!fluidEntry[i] || entries[i].isEmpty()) {
                continue;
            }
            MatchMode mode = modes[i];
            int rank = switch (mode) {
                case DATA -> 3;
                case ITEM -> 2;
                case TAG -> 1;
                case MOD -> 0;
            };
            if (rank <= bestRank) {
                continue;
            }
            SimpleFluidContent content = entries[i].get(com.daisychain.registry.ModDataComponents.GHOST_FLUID.get());
            boolean match;
            switch (mode) {
                case DATA -> match = content != null && content.isSameFluidSameComponents(stack);
                case ITEM -> match = content != null && content.getFluid() == fluid;
                case TAG -> match = fluidTags[i] != null && stack.is(fluidTags[i]);
                default -> {
                    if (mod == null) {
                        mod = FluidGhost.modId(fluid);
                    }
                    match = mod.equals(modValues[i]);
                }
            }
            if (match) {
                best = i;
                bestRank = rank;
                if (rank == 3) {
                    break;
                }
            }
        }
        return best;
    }

    /** An entry's own number (BATCH, KEEP or FILL), or UNSET. */
    public int number(int slot, int which) {
        return numbers[which][slot];
    }

    // ---------------------------------------------------------------- reading

    /** Step 201: true if nothing is listed in this slot. */
    public boolean isSlotEmpty(int slot) {
        return slot < 0 || slot >= SIZE || entries[slot] == null || entries[slot].isEmpty();
    }

    /** The display copy for a filter slot (empty if unused). Never hand this to a player as a real item. */
    public ItemStack display(int slot) {
        return slot >= 0 && slot < SIZE ? display[slot] : ItemStack.EMPTY;
    }

    /** True if an ITEM-mode entry already lists this item (or, for a fluid ghost, this fluid). */
    public boolean listsItem(ItemStack stack) {
        if (stack.isEmpty()) {
            return false;
        }
        SimpleFluidContent content = FluidGhost.contentOf(stack);
        if (ChemicalGhost.isGhost(stack)) {
            for (int i = 0; i < SIZE; i++) {
                if (chemicalEntry[i] && modes[i] == MatchMode.ITEM && ChemicalGhost.sameChemical(entries[i], stack)) {
                    return true;
                }
            }
            return false;
        }
        return content != null ? fluids.contains(content.getFluid()) : items.contains(stack.getItem());
    }

    /** The first empty entry, or -1 if all 54 are used. */
    public int firstEmpty() {
        for (int i = 0; i < SIZE; i++) {
            if (entries[i].isEmpty()) {
                return i;
            }
        }
        return -1;
    }

    // ---------------------------------------------------------------- editing (server)

    /**
     * Lists a ghost copy of the stack in ITEM mode (empty clears the entry).
     * Returns false and changes nothing if another entry already lists this item in ITEM mode.
     */
    public boolean set(int slot, ItemStack stack, HolderLookup.Provider registries) {
        if (slot < 0 || slot >= SIZE) {
            return false;
        }
        ItemStack ghost = ghostOf(stack, registries);
        if (!ghost.isEmpty() && isDuplicate(slot, ghost, MatchMode.ITEM, null)) {
            return false;
        }
        entries[slot] = ghost;
        modes[slot] = MatchMode.ITEM;
        tags[slot] = null;
        fluidTags[slot] = null;
        chemicalTagIds[slot] = null;
        for (int[] values : numbers) {
            values[slot] = UNSET;
        }
        rebuild();
        return true;
    }

    /**
     * Sets an entry's own Batch / Keep / Fill (UNSET = use the side's). Returns false and changes nothing if the entry
     * is empty or the value is out of range: batch 0 (Max) .. MAX_BATCH, keep and fill 0 (Off) .. MAX_STOCK.
     */
    public boolean setNumber(int slot, int which, int value) {
        if (slot < 0 || slot >= SIZE || which < BATCH || which > FILL || entries[slot].isEmpty()
                || MissingGhost.isGhost(entries[slot])) {
            return false; // step P44: a missing entry is kept exactly as saved
        }
        if (!validNumber(which, value, unitsOf(entries[slot])) || numbers[which][slot] == value) {
            return false;
        }
        numbers[which][slot] = value;
        rebuild();
        return true;
    }

    /** Item entries count items, fluid and chemical entries mB (bigger limits). */
    private static boolean validNumber(int which, int value, PipeKind kind) {
        int max = which == BATCH ? kind.maxBatch() : kind.maxStock();
        return value == UNSET || (value >= 0 && value <= max);
    }

    /**
     * Changes how an existing entry matches. Returns false and changes nothing if the entry is empty, the mode
     * isn't possible for it (DATA without stored data, TAG without a tag), or an identical entry already exists.
     */
    public boolean setMatch(int slot, MatchMode mode, @Nullable Identifier tagId) {
        if (slot < 0 || slot >= SIZE || entries[slot].isEmpty() || MissingGhost.isGhost(entries[slot])) {
            return false; // step P44: a missing entry is kept exactly as saved
        }
        if (mode == MatchMode.DATA && !hasData(entries[slot])) {
            return false;
        }
        if (mode == MatchMode.TAG && tagId == null) {
            return false;
        }
        Identifier newTag = mode == MatchMode.TAG ? tagId : null;
        if (isDuplicate(slot, entries[slot], mode, newTag)) {
            return false;
        }
        setTag(slot, mode, newTag, unitsOf(entries[slot]));
        rebuild();
        return true;
    }

    /** Stores an entry's mode and tag in the tag array of its kind (the others cleared). */
    private void setTag(int slot, MatchMode mode, @Nullable Identifier tag, PipeKind units) {
        modes[slot] = mode;
        tags[slot] = tag != null && units == PipeKind.ITEM ? TagKey.create(Registries.ITEM, tag) : null;
        fluidTags[slot] = tag != null && units == PipeKind.FLUID ? TagKey.create(Registries.FLUID, tag) : null;
        chemicalTagIds[slot] = tag != null && units == PipeKind.GAS ? tag : null;
    }

    /**
     * Which filter an entry belongs in: FLUID for fluid ghosts, GAS for chemical ghosts (step 178), ITEM for anything
     * else. Its numbers count in that kind's units.
     */
    public static PipeKind unitsOf(ItemStack entry) {
        if (FluidGhost.isGhost(entry)) {
            return PipeKind.FLUID;
        }
        return ChemicalGhost.isGhost(entry) ? PipeKind.GAS : PipeKind.ITEM;
    }

    /** The tag an entry matches (item or fluid tag), or null. */
    @Nullable
    private Identifier tagId(int slot) {
        if (tags[slot] != null) {
            return tags[slot].location();
        }
        if (chemicalTagIds[slot] != null) {
            return chemicalTagIds[slot];
        }
        return fluidTags[slot] != null ? fluidTags[slot].location() : null;
    }

    /** The mod id of an entry's item, or of its fluid / chemical for a fluid / chemical ghost. */
    public static String modOf(ItemStack entry) {
        Identifier chemical = ChemicalGhost.idOf(entry);
        if (chemical != null) {
            return chemical.getNamespace();
        }
        SimpleFluidContent content = FluidGhost.contentOf(entry);
        return content != null ? FluidGhost.modId(content.getFluid()) : modId(entry.getItem());
    }

    public void clear() {
        Arrays.fill(entries, ItemStack.EMPTY);
        Arrays.fill(modes, MatchMode.ITEM);
        Arrays.fill(tags, null);
        Arrays.fill(fluidTags, null);
        Arrays.fill(chemicalTagIds, null);
        for (int[] values : numbers) {
            Arrays.fill(values, UNSET);
        }
        rebuild();
    }

    /** True if another entry (not at exceptSlot) would match exactly the same things. */
    private boolean isDuplicate(int exceptSlot, ItemStack ghost, MatchMode mode, @Nullable Identifier tag) {
        PipeKind units = unitsOf(ghost);
        for (int i = 0; i < SIZE; i++) {
            if (i == exceptSlot || entries[i].isEmpty() || modes[i] != mode || unitsOf(entries[i]) != units) {
                continue;
            }
            boolean same = switch (mode) {
                case ITEM -> switch (units) {
                    case FLUID -> sameFluid(entries[i], ghost);
                    case GAS -> ChemicalGhost.sameChemical(entries[i], ghost);
                    default -> entries[i].is(ghost.getItem());
                };
                case DATA -> ItemStack.isSameItemSameComponents(entries[i], ghost);
                case TAG -> tag != null && tag.equals(tagId(i));
                case MOD -> modOf(entries[i]).equals(modOf(ghost));
            };
            if (same) {
                return true;
            }
        }
        return false;
    }

    /**
     * The ghost form of a stack: count 1, keeping its data unless the data is too big to store
     * (then only the item is kept, and "item + data" matching isn't available for it).
     */
    public static ItemStack ghostOf(ItemStack stack, HolderLookup.Provider registries) {
        if (stack.isEmpty()) {
            return ItemStack.EMPTY;
        }
        if (FluidGhost.isGhost(stack)) {
            // Rebuilt from its fluid: drops display markers and anything else, re-checks the data size.
            return FluidGhost.of(FluidGhost.fluidOf(stack), registries);
        }
        if (ChemicalGhost.isGhost(stack)) {
            // Rebuilt from its name only. Not checked against Mekanism, so entries survive a game without it.
            return ChemicalGhost.of(ChemicalGhost.idOf(stack));
        }
        if (MissingGhost.isGhost(stack)) {
            return ItemStack.EMPTY; // step P44: only made by load, never listed by a player
        }
        ItemStack ghost = stack.copyWithCount(1);
        ghost.remove(ModDataComponents.FILTER_MATCH.get());
        ghost.remove(ModDataComponents.FILTER_NUMBERS.get());
        if (hasData(ghost) && StackNbt.save(ghost, registries).sizeInBytes() > MAX_DATA_BYTES) {
            return new ItemStack(stack.getItem());
        }
        return ghost;
    }

    /** True if the stack carries data beyond its item's defaults (needed for "item + data" matching). */
    public static boolean hasData(ItemStack stack) {
        if (FluidGhost.isGhost(stack)) {
            return FluidGhost.hasData(stack);
        }
        if (ChemicalGhost.isGhost(stack) || MissingGhost.isGhost(stack)) {
            return false; // chemicals carry no data of their own; a missing entry is never matched
        }
        return !stack.getComponentsPatch().isEmpty();
    }

    private static boolean sameFluid(ItemStack a, ItemStack b) {
        SimpleFluidContent first = FluidGhost.contentOf(a);
        SimpleFluidContent second = FluidGhost.contentOf(b);
        return first != null && second != null && first.getFluid() == second.getFluid();
    }

    public static String modId(Item item) {
        return BuiltInRegistries.ITEM.getKey(item).getNamespace();
    }

    private void rebuild() {
        entryCount = 0;
        items.clear();
        dataByItem.clear();
        tagList.clear();
        mods.clear();
        fluids.clear();
        fluidDataByFluid.clear();
        fluidTagList.clear();
        fluidMods.clear();
        chemicals.clear();
        chemicalTagList.clear();
        chemicalMods.clear();
        Arrays.fill(chemicalOf, null);
        Arrays.fill(chemicalTagOf, null);
        hasOverrides = false;
        hasKeepOverride = false;
        hasFillOverride = false;
        Arrays.fill(modValues, null);
        for (int i = 0; i < SIZE; i++) {
            ItemStack entry = entries[i];
            SimpleFluidContent content = FluidGhost.contentOf(entry);
            Identifier chemicalId = ChemicalGhost.idOf(entry);
            fluidEntry[i] = content != null;
            chemicalEntry[i] = chemicalId != null;
            if (entry.isEmpty() || (fluidEntry[i] && content.isEmpty())) {
                display[i] = ItemStack.EMPTY;
                continue;
            }
            entryCount++;
            if (MissingGhost.isGhost(entry)) {
                display[i] = entry.copy(); // step P44: counts (the filter stays on) but matches nothing
                continue;
            }
            String value = "";
            if (chemicalEntry[i]) {
                // Looked up once here, never per transfer. Without Mekanism (or a chemical it no longer has) the entry
                // stays listed and saved but matches nothing.
                switch (modes[i]) {
                    case TAG -> {
                        value = chemicalTagIds[i].toString();
                        chemicalTagOf[i] = Chemicals.tagKey(chemicalTagIds[i]);
                        if (chemicalTagOf[i] != null) {
                            chemicalTagList.add(chemicalTagOf[i]);
                        }
                    }
                    case MOD -> {
                        value = chemicalId.getNamespace();
                        chemicalMods.add(value);
                        modValues[i] = value;
                    }
                    default -> {
                        chemicalOf[i] = Chemicals.byId(chemicalId);
                        if (chemicalOf[i] != null) {
                            chemicals.add(chemicalOf[i]);
                        }
                    }
                }
            } else if (fluidEntry[i]) {
                Fluid fluid = content.getFluid();
                switch (modes[i]) {
                    case ITEM -> fluids.add(fluid);
                    case DATA -> fluidDataByFluid.computeIfAbsent(fluid, k -> new ObjectArrayList<>()).add(content.copy());
                    case TAG -> {
                        fluidTagList.add(fluidTags[i]);
                        value = fluidTags[i].location().toString();
                    }
                    case MOD -> {
                        value = FluidGhost.modId(fluid);
                        fluidMods.add(value);
                        modValues[i] = value;
                    }
                }
            } else switch (modes[i]) {
                case ITEM -> items.add(entry.getItem());
                case DATA -> dataByItem.computeIfAbsent(entry.getItem(), k -> new ObjectArrayList<>()).add(entry);
                case TAG -> {
                    tagList.add(tags[i]);
                    value = tags[i].location().toString();
                }
                case MOD -> {
                    value = modId(entry.getItem());
                    mods.add(value);
                    modValues[i] = value;
                }
            }
            ItemStack shown = entry.copy();
            if (modes[i] != MatchMode.ITEM) {
                shown.set(ModDataComponents.FILTER_MATCH.get(), new FilterMatch((byte) modes[i].id(), value));
            }
            int batch = numbers[BATCH][i];
            int keep = numbers[KEEP][i];
            int fill = numbers[FILL][i];
            if (batch != UNSET || keep != UNSET || fill != UNSET) {
                hasOverrides = true;
                hasKeepOverride |= keep != UNSET;
                hasFillOverride |= fill != UNSET;
                shown.set(ModDataComponents.FILTER_NUMBERS.get(), new FilterNumbers(batch, keep, fill));
            }
            display[i] = shown;
        }
    }

    // ---------------------------------------------------------------- save / load

    /**
     * Writes the entries as a list of {Slot, Item, Mode, Tag, Batch, Keep, Fill} (numbers only when set).
     * Step P44: an entry whose item can't be read is kept as a missing entry and written back exactly as it was saved.
     */
    public ListTag save(HolderLookup.Provider registries) {
        return save(registries, null, "", 0);
    }

    /**
     * Step P68: an entry that can't be written (an item whose data won't encode) must not take the side's other
     * entries with it (P64 left the whole filter out). It is saved as its item id with SAVE_FAILED and comes back as a
     * missing entry, which matches nothing, like an item that's gone (P44).
     */
    public ListTag save(HolderLookup.Provider registries, @Nullable BlockPos pos, String key, int index) {
        ListTag list = new ListTag();
        for (int i = 0; i < SIZE; i++) {
            if (entries[i].isEmpty()) {
                continue;
            }
            CompoundTag missing = MissingGhost.entryOf(entries[i]);
            if (missing != null) {
                missing.putByte("Slot", (byte) i);
                list.add(missing);
                continue;
            }
            CompoundTag entry = new CompoundTag();
            entry.putByte("Slot", (byte) i);
            try {
                entry.put("Item", StackNbt.save(entries[i], registries));
            } catch (RuntimeException failure) {
                // Keep the id for the missing-entry display, never as a plain match on the bare item.
                CompoundTag item = new CompoundTag();
                item.putString("id", BuiltInRegistries.ITEM.getKey(entries[i].getItem()).toString());
                entry.put("Item", item);
                entry.putBoolean(SAVE_FAILED, true);
                Daisychain.LOGGER.warn("Daisychain: failed to encode {} at {}, side {}, resource {}, slot {} ({}). "
                                + "Saved a missing entry. Replace it to restore the rule.",
                        key, pos, index % 6, index / 6, i, failure.getClass().getSimpleName());
            }
            entry.putInt(StackNbt.VERSION_KEY, StackNbt.currentVersion()); // step P41: see load
            entry.putByte("Mode", (byte) modes[i].id());
            Identifier tag = tagId(i);
            if (tag != null) {
                entry.putString("Tag", tag.toString());
            }
            putNumber(entry, "Batch", numbers[BATCH][i]);
            putNumber(entry, "Keep", numbers[KEEP][i]);
            putNumber(entry, "Fill", numbers[FILL][i]);
            list.add(entry);
        }
        return list;
    }

    private static void putNumber(CompoundTag entry, String key, int value) {
        if (value != UNSET) {
            entry.putInt(key, value);
        }
    }

    /** A saved number, or UNSET if it's missing or out of range (e.g. edited by hand). */
    private static int readNumber(CompoundTag entry, String key, int which, PipeKind units) {
        if (!entry.getInt(key).isPresent()) {
            return UNSET;
        }
        int value = entry.getIntOr(key, 0);
        return validNumber(which, value, units) ? value : UNSET;
    }

    public void load(ListTag list, HolderLookup.Provider registries) {
        Arrays.fill(entries, ItemStack.EMPTY);
        Arrays.fill(modes, MatchMode.ITEM);
        Arrays.fill(tags, null);
        Arrays.fill(fluidTags, null);
        Arrays.fill(chemicalTagIds, null);
        for (int[] values : numbers) {
            Arrays.fill(values, UNSET);
        }
        for (int i = 0; i < list.size(); i++) {
            CompoundTag entry = list.getCompoundOrEmpty(i);
            int slot = entry.getByteOr("Slot", (byte) 0);
            if (slot < 0 || slot >= SIZE || !entry.getCompound("Item").isPresent()) {
                continue;
            }
            if (entry.getBooleanOr(SAVE_FAILED, false)) {
                entries[slot] = MissingGhost.of(entry.copy());
                continue;
            }
            // Step P41: entries saved without a data version come from 1.21.1; Minecraft's fixers update them first.
            CompoundTag item = StackNbt.upgradeItem(entry.getCompoundOrEmpty("Item"),
                    entry.getIntOr(StackNbt.VERSION_KEY, StackNbt.VERSION_1_21_1));
            ItemStack ghost = ghostOf(StackNbt.parseItem(registries, item), registries);
            if (ghost.isEmpty()) {
                // Step P44: the item can't be read (its mod was removed...). Kept as a missing entry that matches
                // nothing, so an Allow filter doesn't turn into "everything passes"; saved back unchanged.
                entries[slot] = entry.getCompoundOrEmpty("Item").isEmpty() ? ItemStack.EMPTY : MissingGhost.of(entry.copy());
                continue;
            }
            entries[slot] = ghost;
            MatchMode mode = MatchMode.byId(entry.getByteOr("Mode", (byte) 0));
            Identifier tag = null;
            if (mode == MatchMode.TAG) {
                tag = Identifier.tryParse(entry.getStringOr("Tag", ""));
            }
            if (mode == null || (mode == MatchMode.TAG && tag == null) || (mode == MatchMode.DATA && !hasData(ghost))) {
                mode = MatchMode.ITEM; // anything unreadable falls back to plain item matching
                tag = null;
            }
            PipeKind units = unitsOf(ghost);
            setTag(slot, mode, tag, units);
            numbers[BATCH][slot] = readNumber(entry, "Batch", BATCH, units);
            numbers[KEEP][slot] = readNumber(entry, "Keep", KEEP, units);
            numbers[FILL][slot] = readNumber(entry, "Fill", FILL, units);
        }
        rebuild();
    }
}
