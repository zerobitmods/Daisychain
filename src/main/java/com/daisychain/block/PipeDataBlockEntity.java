package com.daisychain.block;

import com.daisychain.filter.ItemFilter;
import com.daisychain.filter.MatchMode;
import com.daisychain.item.FacadeItem;
import com.daisychain.item.UpgradeItem;
import com.daisychain.network.EnergyInput;
import com.daisychain.network.NetworkManager;
import com.daisychain.compat.Chemicals;
import com.daisychain.network.NoEnergy;
import com.daisychain.registry.ModItems;
import com.daisychain.registry.ModBlockEntities;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.Tag;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraftforge.client.model.data.ModelData;
import net.minecraftforge.client.model.data.ModelProperty;
import net.minecraftforge.common.capabilities.Capability;
import net.minecraftforge.common.capabilities.ForgeCapabilities;
import net.minecraftforge.common.util.LazyOptional;
import net.minecraftforge.energy.IEnergyStorage;

import javax.annotation.Nullable;

/**
 * Per-side settings for one pipe. Holds settings only on pipes where a player changed something (blockstate
 * has_data=true); plain item and fluid pipes have none, so they stay as cheap as a normal block. Step F68: energy and
 * universal pipes always have one (for their energy capability), and since F104 gas pipes too while Mekanism is
 * installed (for the chemical handler Mekanism's tubes connect to); empty and ignored unless has_data. Never ticks.
 */
public final class PipeDataBlockEntity extends BlockEntity {
    /** Setting ids used by the settings screen and its network packet. */
    public static final int SETTING_REDSTONE = 0;
    public static final int SETTING_DISTRIBUTION = 1;
    public static final int SETTING_SELF_FEED = 2;
    /** 0 = allow listed items only, 1 = deny listed items. */
    public static final int SETTING_FILTER_DENY = 3;
    /** Max items per transfer; 0 = "Max" (whatever the upgrade allows). Always capped by the upgrade. */
    public static final int SETTING_BATCH = 4;
    /** Leave at least this many of each item in the source; 0 = off. */
    public static final int SETTING_KEEP = 5;
    /** Stop sending an item to a destination once it holds this many of it; 0 = off. */
    public static final int SETTING_FILL = 6;
    /** Insert sides: destinations with a higher priority get items first. */
    public static final int SETTING_PRIORITY = 7;
    /** Insert sides: the insert filter denies its listed items instead of accepting only them. */
    public static final int SETTING_INSERT_DENY = 8;
    /** Insert sides: the destination stops accepting an item once it holds this many of it; 0 = off. */
    public static final int SETTING_MAX_STOCK = 9;
    /** Pull sides (step 33a): 1 = this resource is not pulled from this side (universal pipes). */
    public static final int SETTING_PULL_OFF = 10;
    /** Insert sides (step 33a): 1 = this destination accepts none of this resource (universal pipes). */
    public static final int SETTING_INSERT_OFF = 11;
    /**
     * Insert sides (step 40): when this destination accepts anything, by the redstone signal reaching the pipe.
     * RedstoneMode ALWAYS, ON_WITH_SIGNAL or OFF_WITH_SIGNAL (Pulse is a pull-side mode only).
     */
    public static final int SETTING_INSERT_REDSTONE = 12;
    /**
     * Pull sides (step 123, "Send every"): ticks between sends for this resource; 0 = as fast as the upgrade allows.
     * A value slower than the upgrade wins; the server caps it at send_interval.max_ticks.
     */
    public static final int SETTING_INTERVAL = 13;
    /** Highest Send every a side can store (1 hour); the server config's max_ticks is the real limit. */
    public static final int MAX_SEND_INTERVAL = 72_000;
    /** Insert redstone modes: Always, On with signal, Off with signal. */
    public static final int INSERT_REDSTONE_MODES = 3;
    public static final int MIN_PRIORITY = -999;
    public static final int MAX_PRIORITY = 999;

    /** Item pipe limits; fluid and energy pipes allow more (PipeKind.maxBatch / maxStock, in mB or FE). */
    public static final int MAX_BATCH = 1_000_000;
    public static final int MAX_STOCK = 100_000;

    /**
     * Per-resource arrays hold one value per side per resource: index = resource * 6 + side (step 31). Step 170: four
     * resources (24 values); saves with three (18 values) load as they are, the chemical values reading as 0.
     */
    private static final int SLOTS = PipeKind.RESOURCE_COUNT * 6;
    /** Step 176: written by universal pipes since they carry chemicals; missing = an older save (chemicals start off). */
    private static final String CHEMICALS_KNOWN = "ChemicalsKnown";
    /** Saved / synced names of the per-resource sub-tags in a Settings Copier (items, fluids, energy, chemicals). */
    private static final String[] RESOURCE_KEYS = {"Items", "Fluids", "Energy", "Chemicals"};

    private byte extractMask;
    private byte disconnectMask;
    /** Step 163: redstone pipe sides wrenched to Output toward a block they don't connect to on their own. */
    private byte outputMask;
    private final byte[] redstone = new byte[6];
    /** Insert sides' redstone mode (step 40), separate from the pull sides' so switching a side's type changes nothing. */
    private final byte[] insertRedstone = new byte[6];
    private final byte[] distribution = new byte[6];
    private byte selfFeedMask;
    /** Installed upgrade level per side (0 = none). Kept even if the side stops pulling; dropped when the pipe breaks. */
    private final byte[] upgrades = new byte[6];
    /** Insert sides (normal sides facing an inventory): priority, shared by every resource of the side. */
    private final int[] priority = new int[6];
    /** One bit per side per resource (bit = resource * 6 + side): the filter denies its listed entries. Synced. */
    private int filterDenyBits;
    private final int[] batch = new int[SLOTS];
    private final int[] keep = new int[SLOTS];
    private final int[] fill = new int[SLOTS];
    private final int[] maxStock = new int[SLOTS];
    /** Step 123: Send every, in ticks (0 = follow the upgrade). */
    private final int[] interval = new int[SLOTS];
    /** Like filterDenyBits, for insert filters. */
    private int insertDenyBits;
    /** One bit per side per resource (step 33a): this pull side doesn't pull that resource. Synced. */
    private int pullOffBits;
    /** One bit per side per resource (step 33a): this insert side accepts none of that resource. Synced. */
    private int insertOffBits;
    /** Insert filter per side per resource, created when first edited. Saved to disk, not synced (like pull filters). */
    private final ItemFilter[] insertFilters = new ItemFilter[SLOTS];
    /**
     * Pull filter per side per resource, created when first edited. Saved to disk but NOT sent in block updates
     * (rendering doesn't need them); an open Pull side screen gets them through its slots instead. Null = no filter.
     */
    private final ItemFilter[] filters = new ItemFilter[SLOTS];
    /**
     * One bit per side whose pull filter (any resource) has entries. Synced to clients (the filters themselves aren't),
     * so both sides agree on which pull sides stay drawn without an inventory.
     */
    private byte filterMask;
    /**
     * Facades step 1 (step F53, port of 125, 2026-11-14): the block this pipe is covered with, or null. Looks only: it
     * never changes what the pipe connects to or moves. Saved and synced ("Cover"); keeps the block entity alive.
     */
    @Nullable
    private BlockState cover;

    private ChannelFace[] faces;

    // A blank Insert normally needs no data. Keep its live container valid across mode and power changes.
    private int openSideMenus;

    public void sideMenuOpened() { openSideMenus++; }

    boolean hasOpenSideMenu() { return openSideMenus > 0; }

    public void sideMenuClosed() {
        if (openSideMenus > 0 && --openSideMenus == 0 && !isRemoved() && level instanceof ServerLevel server) {
            BasePipeBlock.dropDataIfUnused(server,worldPosition);
        }
    }

    // Independent of routing. Ordinary channel 1 can have a label without creating a ChannelFace.
    public static final int CHANNEL_NAME_LIMIT = 24;
    private String[][] channelNames;

    boolean hasChannelNames() { return channelNames != null; }

    public String channelName(Direction side, int index) {
        if (channelNames == null || index < 0 || index >= ChannelFace.LIMIT) return "";
        String[] row = channelNames[side.get3DDataValue()];
        return row == null || row[index] == null ? "" : row[index];
    }

    public static boolean validChannelName(String text) {
        return text.length() <= CHANNEL_NAME_LIMIT && text.codePoints().noneMatch(c ->
                c == '§' || Character.isISOControl(c) || Character.getType(c) == Character.FORMAT
                || Character.getType(c) == Character.SURROGATE || c == 0x2028 || c == 0x2029);
    }

    public void renameChannel(Direction side, int index, String text) {
        if (owner != null || kind().isRedstone() || index < 0 || index >= ChannelFace.LIMIT
                || !validChannelName(text)) return;
        ChannelFace face = channels(side);
        if (face == null ? index != 0 : face.rule(index) == null) return;
        String name = text.strip();
        if (name.equals(channelName(side,index))) return;
        storeName(side,index,name);
        setChanged();
        if (level instanceof ServerLevel server) {
            server.sendBlockUpdated(worldPosition,getBlockState(),getBlockState(),Block.UPDATE_CLIENTS);
        }
    }

    private void storeName(Direction side, int index, String name) {
        int d = side.get3DDataValue();
        if (name.isEmpty()) {
            if (channelNames == null || channelNames[d] == null) return;
            channelNames[d][index] = null;
            for (String label : channelNames[d]) if (label != null) return;
            channelNames[d] = null;
            for (String[] row : channelNames) if (row != null) return;
            channelNames = null;
        } else {
            if (channelNames == null) channelNames = new String[6][];
            if (channelNames[d] == null) channelNames[d] = new String[ChannelFace.LIMIT];
            channelNames[d][index] = name;
        }
    }

    private void saveNames(CompoundTag tag, String key, Direction side) {
        if (channelNames == null || channelNames[side.get3DDataValue()] == null) return;
        CompoundTag names = new CompoundTag();
        for (int i = 0; i < ChannelFace.LIMIT; i++) {
            String name = channelName(side,i);
            if (!name.isEmpty()) names.putString(Integer.toString(i),name);
        }
        tag.put(key,names);
    }

    private void loadNames(Direction side, CompoundTag names) {
        ChannelFace face = channels(side);
        for (int i = 0; i < ChannelFace.LIMIT; i++) {
            String name = names.getString(Integer.toString(i));
            boolean present = face == null ? i == 0 : face.rule(i) != null;
            storeName(side,i,present && validChannelName(name) ? name.strip() : "");
        }
    }

    // Extra rule settings are detached. They never tick, own upgrades or register in the world.
    private PipeDataBlockEntity owner;

    PipeDataBlockEntity newRule() {
        PipeDataBlockEntity rule = new PipeDataBlockEntity(worldPosition,getBlockState());
        rule.owner = this;
        return rule;
    }

    public boolean hasChannels() { return faces != null; }

    @Nullable
    public ChannelFace channels(Direction side) {
        return faces == null ? null : faces[side.get3DDataValue()];
    }

    /** Duplicate one rule on this face. Preserve the physical upgrade, pause state and all other rules. */
    public boolean copyChannel(Direction side, int source, int target, boolean replace) {
        if (!(level instanceof ServerLevel server) || owner != null || kind().isRedstone()
                || source < 0 || source >= ChannelFace.LIMIT || target < 0 || target >= ChannelFace.LIMIT
                || source == target) return false;
        ChannelFace face = channels(side);
        if (face == null) face = new ChannelFace(this,side);
        var from = face.rule(source);
        if (from == null || (face.rule(target) != null) != replace) return false;

        // Snapshot both directions, including parked settings. Reuse the Settings Copier's deep filter copy.
        var registry = server.registryAccess();
        var pull = from.copyRule(side,false,registry);
        var insert = from.copyRule(side,true,registry);
        if (faces == null) faces = new ChannelFace[6];
        faces[side.get3DDataValue()] = face;
        face.configure(target,(face.inserts() & (1 << source)) != 0,false,false);
        var to = face.rule(target);
        to.pasteRule(side,false,pull,registry);
        to.pasteRule(side,true,insert,registry);
        storeName(side,target,channelName(side,source));
        channelsChanged(side);
        return true;
    }

    public void configureChannel(Direction side, int index, boolean insert, boolean enabled, boolean delete) {
        if (index < 0 || index >= ChannelFace.LIMIT || kind().isRedstone() || owner != null) return;
        ChannelFace face = channels(side);
        // An ordinary side is already an enabled channel 1. Materialize it only on edit.
        if (face == null && delete && index != 0) return;
        if (faces == null) faces = new ChannelFace[6];
        if (face == null) faces[side.get3DDataValue()] = face = new ChannelFace(this,side);
        if (index == 0 && delete && level != null) {
            pasteRule(side,false,new CompoundTag(),level.registryAccess());
            pasteRule(side,true,new CompoundTag(),level.registryAccess());
        }
        if (delete) storeName(side,index,"");
        face.configure(index,insert,enabled,delete);
        channelsChanged(side);
    }

    void channelsChanged(Direction side) {
        ChannelFace face = channels(side);
        boolean pull = (face.present() & ~face.inserts()) != 0;
        boolean removed = face.present() == 0;
        if (removed || (face.present() == 1 && face.enabled() == 1 && !face.paused())) {
            faces[side.get3DDataValue()] = null;
            if (java.util.Arrays.equals(faces,new ChannelFace[6])) faces = null;
        }
        int bit = 1 << side.get3DDataValue();
        setMasks(pull ? extractMask | bit : extractMask & ~bit,removed ? disconnectMask | bit : disconnectMask);
        if (level instanceof ServerLevel server) {
            BasePipeBlock.refreshArms(server,worldPosition);
            channelsEdited();
        }
    }

    private void channelsEdited() {
        setChanged();
        if (level instanceof ServerLevel server) {
            NetworkManager.get(server).onPipeChanged(worldPosition);
            server.sendBlockUpdated(worldPosition,getBlockState(),getBlockState(),Block.UPDATE_CLIENTS);
        }
    }

    /**
     * A setting or filter of one of the channels 2 to 8 changed. The network keeps a copy of insert settings only, so just
     * those need it rebuilt; pull settings are read whenever the channel runs, like channel 1's.
     */
    private void ruleEdited(boolean insert) {
        if (insert) {
            channelsEdited();
            return;
        }
        setChanged();
        if (level instanceof ServerLevel server) {
            server.sendBlockUpdated(worldPosition, getBlockState(), getBlockState(), Block.UPDATE_CLIENTS);
            NetworkManager.get(server).wakeExtractor(worldPosition);
        }
    }

    int expectedFilters(Direction side) {
        int mask = 0;
        for (int r=0; r<PipeKind.RESOURCE_COUNT; r++) {
            if (hasFilterEntries(side,false,r)) mask |= 1 << r;
            if (hasFilterEntries(side,true,r)) mask |= 16 << r;
        }
        return mask;
    }

    void writeRule(CompoundTag tag, HolderLookup.Provider registry, boolean client) {
        saveSettings(tag);
        if (!client) {
            saveFilters(tag,"Filters",filters,registry);
            saveFilters(tag,"InsertFilters",insertFilters,registry);
        }
    }

    void readRule(CompoundTag tag, HolderLookup.Provider registry) {
        load(tag);
    }

    private void saveChannels(CompoundTag tag, HolderLookup.Provider registry, boolean client) {
        if (channelNames != null) {
            CompoundTag names = new CompoundTag();
            for (Direction side : Direction.values()) saveNames(names,side.getName(),side);
            tag.put("ChannelNames",names);
        }
        if (faces == null) return;
        CompoundTag saved = new CompoundTag();
        int mask = 0;
        for (ChannelFace face : faces) {
            if (face == null) continue;
            mask |= 1 << face.side.get3DDataValue();
            saved.put(face.side.getName(),face.save(registry,client));
        }
        // Stored separately so loss of the whole rule list cannot turn a disabled face into a default pull.
        if (!client) tag.putByte("ChannelMask",(byte) mask);
        tag.put(client ? "ChannelView" : "Channels",saved);
    }

    public PipeDataBlockEntity(BlockPos pos, BlockState state) {
        super(ModBlockEntities.PIPE_DATA.get(), pos, state);
    }

    /**
     * Step 109: energy inputs of this pipe's pull sides (see EnergyInput), made when another block first asks. Forge
     * 1.20.1 hands capabilities out as LazyOptionals; a side's is invalidated when it stops being a pull side
     * (refreshEnergyInputs) and all of them when the block entity goes away (invalidateCaps).
     */
    @SuppressWarnings("unchecked")
    private final LazyOptional<IEnergyStorage>[] energyInputs = new LazyOptional[6];

    /**
     * Step F68 (port of 141): what every other side of an energy or universal pipe shows, NoEnergy (takes and gives
     * nothing), so blocks that only stay on an energy block (Powah's Energizing Rod) can sit on the pipe. One
     * LazyOptional per side, made when first asked and invalidated when the side turns into a pull side or the block
     * entity goes away, so other mods holding it are told to ask again. Null until a side is asked.
     */
    @Nullable
    private LazyOptional<IEnergyStorage>[] noEnergy;

    /**
     * Step 109: the energy storage this pipe shows on one side: only pull sides of energy and universal pipes have one
     * (it takes pushed energy and passes it straight on). Null on every other side (step F68: getCapability shows
     * NoEnergy there).
     */
    @Nullable
    public IEnergyStorage energyInput(@Nullable Direction side) {
        return energyInputOptional(side).resolve().orElse(null);
    }

    private LazyOptional<IEnergyStorage> energyInputOptional(@Nullable Direction side) {
        if (side == null || isRemoved() || !offersEnergyInput(currentState(), side)) {
            return LazyOptional.empty();
        }
        int i = side.get3DDataValue();
        LazyOptional<IEnergyStorage> input = energyInputs[i];
        if (input == null) {
            EnergyInput storage = new EnergyInput(this, side);
            input = LazyOptional.of(() -> storage);
            energyInputs[i] = input;
        }
        return input;
    }

    /**
     * Step F68 (review): the pipe's block state as the level has it now. While a side changes, the level calls onPlace
     * (and through it refreshEnergyInputs, whose listeners may ask again at once) before this block entity is given the
     * new state, so getBlockState() can still be the old one.
     */
    private BlockState currentState() {
        return level != null ? level.getBlockState(worldPosition) : getBlockState();
    }

    private static boolean offersEnergyInput(BlockState state, Direction side) {
        return state.getBlock() instanceof BasePipeBlock pipe && pipe.kind().carries(PipeKind.ENERGY_RES)
                && state.getValue(BasePipeBlock.propertyFor(side)) == SideState.EXTRACT;
    }

    /**
     * Step 109: the pipe's block state changed (BasePipeBlock.onPlace, with the new state, which this block entity
     * doesn't hold yet): sides that no longer offer an energy input drop the one they handed out. Step F68: sides
     * that became pull sides drop the NoEnergy they handed out, so other mods ask again and find the energy input.
     */
    public void refreshEnergyInputs(BlockState newState) {
        for (Direction side : Direction.values()) {
            int i = side.get3DDataValue();
            boolean input = offersEnergyInput(newState, side);
            if (energyInputs[i] != null && !input) {
                energyInputs[i].invalidate();
                energyInputs[i] = null;
            }
            if (input && noEnergy != null && noEnergy[i] != null) {
                noEnergy[i].invalidate();
                noEnergy[i] = null;
            }
        }
    }

    /**
     * Step F68: NoEnergy on a side of an energy or universal pipe that isn't a pull side, so a block can sit there and
     * the answer never flickers (every energy and universal pipe keeps a block entity, see BasePipeBlock
     * .newBlockEntity). Empty for no side and for item and fluid pipes.
     */
    @SuppressWarnings("unchecked")
    private LazyOptional<IEnergyStorage> noEnergyOptional(@Nullable Direction side) {
        if (side == null || isRemoved() || !(currentState().getBlock() instanceof BasePipeBlock pipe)
                || !pipe.kind().carries(PipeKind.ENERGY_RES)) {
            return LazyOptional.empty();
        }
        if (noEnergy == null) {
            noEnergy = new LazyOptional[6];
        }
        int i = side.get3DDataValue();
        LazyOptional<IEnergyStorage> seat = noEnergy[i];
        if (seat == null) {
            seat = LazyOptional.of(() -> NoEnergy.INSTANCE);
            noEnergy[i] = seat;
        }
        return seat;
    }

    @Override
    public <T> LazyOptional<T> getCapability(Capability<T> cap, @Nullable Direction side) {
        if (cap == ForgeCapabilities.ENERGY) {
            LazyOptional<IEnergyStorage> input = energyInputOptional(side);
            if (input.isPresent()) {
                return input.cast();
            }
            LazyOptional<IEnergyStorage> seat = noEnergyOptional(side);
            if (seat.isPresent()) {
                return seat.cast();
            }
        } else if (side != null && !isRemoved()) {
            // Step F104 (port of 180): gas and universal pipes show Mekanism a chemical handler that holds and takes
            // nothing, so its pressurized tubes connect to the pipe and take what it hands over. The cheap type check
            // first (other mods ask often); the pipe's kind can't change while this block entity exists.
            int type = Chemicals.pipeHandlerType(cap);
            if (type >= 0 && getBlockState().getBlock() instanceof BasePipeBlock pipe
                    && pipe.kind().carries(PipeKind.CHEMICALS)) {
                return chemicalSeat(type).cast();
            }
        }
        return super.getCapability(cap, side);
    }

    /** Step F104: per chemical type, the LazyOptional handed out for the nothing-handler (invalidated with the rest). */
    @Nullable
    private LazyOptional<?>[] chemicalSeats;

    private LazyOptional<?> chemicalSeat(int type) {
        if (chemicalSeats == null) {
            chemicalSeats = new LazyOptional<?>[Chemicals.TYPES];
        }
        LazyOptional<?> seat = chemicalSeats[type];
        if (seat == null) {
            Object handler = Chemicals.nothingHandler(type);
            seat = LazyOptional.of(() -> handler);
            chemicalSeats[type] = seat;
        }
        return seat;
    }

    @Override
    public void invalidateCaps() {
        super.invalidateCaps();
        if (chemicalSeats != null) {
            // Cleared before invalidating: Mekanism's listeners ask again at once, and must get a fresh one.
            LazyOptional<?>[] old = chemicalSeats;
            chemicalSeats = null;
            for (LazyOptional<?> seat : old) {
                if (seat != null) {
                    seat.invalidate();
                }
            }
        }
        for (int i = 0; i < energyInputs.length; i++) {
            if (energyInputs[i] != null) {
                energyInputs[i].invalidate();
                energyInputs[i] = null;
            }
        }
        if (noEnergy != null) {
            for (int i = 0; i < noEnergy.length; i++) {
                if (noEnergy[i] != null) {
                    noEnergy[i].invalidate();
                    noEnergy[i] = null;
                }
            }
        }
    }

    private static int slot(Direction side, int resource) {
        return resource * 6 + side.get3DDataValue();
    }

    /** True if this pipe's sides carry that resource (callers from packets use this to refuse anything else). */
    public boolean carries(int resource) {
        return kind().carries(resource);
    }

    // ---------------------------------------------------------------- masks

    public int extractMask() {
        return extractMask;
    }

    public int disconnectMask() {
        return disconnectMask;
    }

    public boolean isDisconnected(Direction side) {
        return (disconnectMask & (1 << side.get3DDataValue())) != 0;
    }

    /**
     * Step 41: one bit per side, set when the wrench turned an insert side into a pull side (cleared when it came from
     * off). The wrench's next click goes on to the other end: insert -> pull -> off, off -> pull -> insert. Server
     * only; saved, not synced.
     */
    private byte pullFromInsertMask;

    /** Step 44: which view the pipe's side screens open in (shared by all players). 0 = the viewer's own default. */
    public static final int VIEW_DEFAULT = 0;
    public static final int VIEW_SIMPLE = 1;
    public static final int VIEW_ADVANCED = 2;
    private byte viewMode;

    public int viewMode() {
        return viewMode;
    }

    /** Server: the Advanced key was used. Synced so the next screen (any player) opens the same way. */
    public void setViewMode(int mode) {
        if (mode < VIEW_DEFAULT || mode > VIEW_ADVANCED || mode == viewMode) {
            return;
        }
        viewMode = (byte) mode;
        setChanged();
        if (level instanceof ServerLevel serverLevel) {
            BlockState state = getBlockState();
            serverLevel.sendBlockUpdated(worldPosition, state, state, Block.UPDATE_CLIENTS);
        }
    }

    public boolean pullCameFromInsert(Direction side) {
        return (pullFromInsertMask & (1 << side.get3DDataValue())) != 0;
    }

    public void setPullCameFromInsert(Direction side, boolean fromInsert) {
        int bit = 1 << side.get3DDataValue();
        pullFromInsertMask = (byte) (fromInsert ? pullFromInsertMask | bit : pullFromInsertMask & ~bit);
        setChanged();
    }

    /** Step 163: the redstone pipe's sides wrenched to Output (toward a plain block). */
    public int outputMask() {
        return outputMask;
    }

    public void setOutputMask(int mask) {
        outputMask = (byte) (mask & 0b111111);
        setChanged();
    }

    public void setMasks(int extract, int disconnect) {
        extractMask = (byte) (withChannelPulls(extract) & 0b111111);
        disconnectMask = (byte) (disconnect & 0b111111);
        setChanged();
        syncExtractor();
    }

    /**
     * A side with numbered channels pulls if any of its channels extracts, whatever mask is asked for. A pipe standing in
     * for the machine for a while, or a link switched off, must not clear the mark: the channels would never run again.
     */
    private int withChannelPulls(int extract) {
        if (faces != null) {
            for (ChannelFace face : faces) {
                if (face != null) {
                    int bit = 1 << face.side.get3DDataValue();
                    extract = (face.present() & ~face.inserts()) != 0 ? extract | bit : extract & ~bit;
                }
            }
        }
        return extract;
    }

    // ---------------------------------------------------------------- side settings

    public RedstoneMode redstoneMode(Direction side) {
        return RedstoneMode.byId(redstone[side.get3DDataValue()]);
    }

    public Distribution distribution(Direction side) {
        return Distribution.byId(distribution[side.get3DDataValue()]);
    }

    /** Max amount per transfer chosen for this side and resource; 0 = whatever the upgrade allows. */
    /** Step 123: the side's Send every for this resource, in ticks; 0 = as fast as the upgrade allows. */
    public int sendInterval(Direction side, int resource) {
        return interval[slot(side, resource)];
    }

    public int batch(Direction side, int resource) {
        return batch[slot(side, resource)];
    }

    /** Amount of each item / fluid (or energy) to leave in the source; 0 = off. */
    public int keepInSource(Direction side, int resource) {
        return keep[slot(side, resource)];
    }

    /** True for settings that belong to insert sides (the rest belong to pull sides). */
    public static boolean isInsertSetting(int setting) {
        return setting == SETTING_PRIORITY || setting == SETTING_INSERT_DENY || setting == SETTING_MAX_STOCK
                || setting == SETTING_INSERT_OFF || setting == SETTING_INSERT_REDSTONE;
    }

    /** Insert side redstone mode (step 40): Always (default), On with signal or Off with signal. */
    public RedstoneMode insertRedstoneMode(Direction side) {
        int value = insertRedstone[side.get3DDataValue()];
        return value < INSERT_REDSTONE_MODES ? RedstoneMode.byId(value) : RedstoneMode.ALWAYS;
    }

    /** False if this pull side is switched off for that resource. */
    public boolean pullsResource(Direction side, int resource) {
        return (pullOffBits & (1 << slot(side, resource))) == 0;
    }

    /** False if this insert side is switched off for that resource (the destination gets none of it). */
    public boolean acceptsResource(Direction side, int resource) {
        return (insertOffBits & (1 << slot(side, resource))) == 0;
    }

    /** True for settings with one value per resource (the rest are shared by the whole side). */
    public static boolean isResourceSetting(int setting) {
        return setting == SETTING_FILTER_DENY || setting == SETTING_BATCH || setting == SETTING_KEEP
                || setting == SETTING_FILL || setting == SETTING_INSERT_DENY || setting == SETTING_MAX_STOCK
                || setting == SETTING_PULL_OFF || setting == SETTING_INSERT_OFF;
    }

    /** Insert side Max stock for this resource (0 = off). */
    public int maxStock(Direction side, int resource) {
        return maxStock[slot(side, resource)];
    }

    /** Insert side priority (shared by every resource): higher gets things first; 0 by default. */
    public int priority(Direction side) {
        return priority[side.get3DDataValue()];
    }

    public boolean insertFilterDenies(Direction side, int resource) {
        return (insertDenyBits & (1 << slot(side, resource))) != 0;
    }

    /** The insert filter object (may be empty), or null if this side never had one. Read when a network is built. */
    @Nullable
    public ItemFilter insertFilter(Direction side, int resource) {
        return insertFilters[slot(side, resource)];
    }

    /** True if any side has an insert setting, so the pipe must keep its block entity. */
    public boolean hasInsertSettings() {
        if (insertDenyBits != 0 || insertOffBits != 0) {
            return true;
        }
        for (int i = 0; i < 6; i++) {
            if (priority[i] != 0 || insertRedstone[i] != 0) {
                return true;
            }
        }
        for (int i = 0; i < SLOTS; i++) {
            if (maxStock[i] != 0 || (insertFilters[i] != null && insertFilters[i].isActive())) {
                return true;
            }
        }
        return false;
    }

    /** Destinations stop receiving an item / fluid (or energy) once they hold this much of it; 0 = off. */
    public int fillDestinationTo(Direction side, int resource) {
        return fill[slot(side, resource)];
    }

    public boolean allowsSelfFeed(Direction side) {
        return (selfFeedMask & (1 << side.get3DDataValue())) != 0;
    }

    /** A setting's value; per-resource settings read that resource's value, shared ones ignore it. */
    public int getSetting(Direction side, int setting, int resource) {
        return switch (setting) {
            case SETTING_REDSTONE -> redstoneMode(side).ordinal();
            case SETTING_DISTRIBUTION -> distribution(side).ordinal();
            case SETTING_SELF_FEED -> allowsSelfFeed(side) ? 1 : 0;
            case SETTING_FILTER_DENY -> filterDenies(side, resource) ? 1 : 0;
            case SETTING_BATCH -> batch(side, resource);
            case SETTING_KEEP -> keepInSource(side, resource);
            case SETTING_FILL -> fillDestinationTo(side, resource);
            case SETTING_PRIORITY -> priority(side);
            case SETTING_INSERT_DENY -> insertFilterDenies(side, resource) ? 1 : 0;
            case SETTING_MAX_STOCK -> maxStock(side, resource);
            case SETTING_PULL_OFF -> pullsResource(side, resource) ? 0 : 1;
            case SETTING_INSERT_OFF -> acceptsResource(side, resource) ? 0 : 1;
            case SETTING_INSERT_REDSTONE -> insertRedstoneMode(side).ordinal();
            case SETTING_INTERVAL -> sendInterval(side, resource);
            default -> 0;
        };
    }

    /**
     * Applies one setting. Out-of-range values and resources this pipe doesn't carry are ignored. Server only; syncs to
     * clients. Number limits follow the resource (items, mB or FE).
     */
    public void applySetting(Direction side, int setting, int value, int resource) {
        if (!carries(resource)) {
            return;
        }
        int i = side.get3DDataValue();
        int r = slot(side, resource);
        int keptBefore = keptPullMask();
        PipeKind units = PipeKind.ofResource(resource);
        switch (setting) {
            case SETTING_REDSTONE -> {
                if (value < 0 || value >= RedstoneMode.values().length) return;
                redstone[i] = (byte) value;
            }
            case SETTING_DISTRIBUTION -> {
                if (value < 0 || value >= Distribution.values().length) return;
                distribution[i] = (byte) value;
            }
            case SETTING_SELF_FEED -> {
                if (value != 0 && value != 1) return;
                selfFeedMask = (byte) (value == 1 ? selfFeedMask | (1 << i) : selfFeedMask & ~(1 << i));
            }
            case SETTING_FILTER_DENY -> {
                if (value != 0 && value != 1) return;
                filterDenyBits = value == 1 ? filterDenyBits | (1 << r) : filterDenyBits & ~(1 << r);
            }
            case SETTING_BATCH -> {
                if (value < 0 || value > units.maxBatch()) return;
                batch[r] = value;
            }
            case SETTING_KEEP -> {
                if (value < 0 || value > units.maxStock()) return;
                keep[r] = value;
            }
            case SETTING_FILL -> {
                if (value < 0 || value > units.maxStock()) return;
                fill[r] = value;
            }
            case SETTING_PRIORITY -> {
                if (value < MIN_PRIORITY || value > MAX_PRIORITY) return;
                priority[i] = value;
            }
            case SETTING_INSERT_DENY -> {
                if (value != 0 && value != 1) return;
                insertDenyBits = value == 1 ? insertDenyBits | (1 << r) : insertDenyBits & ~(1 << r);
            }
            case SETTING_MAX_STOCK -> {
                if (value < 0 || value > units.maxStock()) return;
                maxStock[r] = value;
            }
            case SETTING_PULL_OFF -> {
                if (value != 0 && value != 1) return;
                pullOffBits = value == 1 ? pullOffBits | (1 << r) : pullOffBits & ~(1 << r);
            }
            case SETTING_INSERT_OFF -> {
                if (value != 0 && value != 1) return;
                insertOffBits = value == 1 ? insertOffBits | (1 << r) : insertOffBits & ~(1 << r);
            }
            case SETTING_INSERT_REDSTONE -> {
                if (value < 0 || value >= INSERT_REDSTONE_MODES) return;
                insertRedstone[i] = (byte) value;
            }
            case SETTING_INTERVAL -> {
                if (value < 0 || value > MAX_SEND_INTERVAL) return;
                interval[r] = value;
            }
            default -> {
                return;
            }
        }
        if (owner != null) {
            owner.ruleEdited(isInsertSetting(setting));
            return;
        }
        setChanged();
        if (level instanceof ServerLevel serverLevel) {
            BlockState state = getBlockState();
            serverLevel.sendBlockUpdated(worldPosition, state, state, Block.UPDATE_CLIENTS);
            NetworkManager.get(serverLevel).wakeExtractor(worldPosition);
            if (keptPullMask() != keptBefore) {
                BasePipeBlock.refreshArms(serverLevel, worldPosition); // a pull side with no inventory may appear/disappear
            }
            if (isInsertSetting(setting)) {
                // Step 117: the network's destinations are updated in place (no rebuild).
                NetworkManager.get(serverLevel).onInsertSettingsChanged(worldPosition);
            }
        }
    }

    /** What this pipe carries (decides which resources its sides have). */
    public PipeKind kind() {
        return BasePipeBlock.kindOf(getBlockState());
    }

    // ---------------------------------------------------------------- filters

    public boolean filterDenies(Direction side, int resource) {
        return (filterDenyBits & (1 << slot(side, resource))) != 0;
    }

    /** The side's filter if it has at least one entry, else null (everything passes). Server: used every transfer. */
    @Nullable
    public ItemFilter activeFilter(Direction side, int resource) {
        ItemFilter filter = filters[slot(side, resource)];
        return filter != null && filter.isActive() ? filter : null;
    }

    /** Pull filters or insert filters. Every filter-editing method below takes which one. */
    private ItemFilter[] filterArray(boolean insert) {
        return insert ? insertFilters : filters;
    }

    /** What the side's filter slot shows (a copy that also says how it matches), or empty. */
    public ItemStack filterEntry(Direction side, int slot, boolean insert, int resource) {
        ItemFilter filter = filterArray(insert)[slot(side, resource)];
        return filter == null ? ItemStack.EMPTY : filter.display(slot);
    }

    /** True if the side's pull filter (or insert filter) for this resource has at least one entry. */
    public boolean hasFilterEntries(Direction side, boolean insert, int resource) {
        ItemFilter filter = filterArray(insert)[slot(side, resource)];
        return filter != null && filter.isActive();
    }

    /**
     * Server only. Lists a ghost copy in plain item mode (never takes the real item). Empty clears the entry.
     * Ignored if the item is already listed in plain item mode in another slot. Items go only in item filters, fluid
     * ghosts only in fluid filters, chemical ghosts only in chemical filters (F102); energy has no filter.
     */
    public void setFilterEntry(Direction side, int slot, ItemStack stack, boolean insert, int resource) {
        Level world = owner == null ? level : owner.level;
        if (slot < 0 || slot >= ItemFilter.SIZE || world == null || !carries(resource)) {
            return;
        }
        PipeKind units = PipeKind.ofResource(resource);
        if (!stack.isEmpty() && (!units.hasFilter() || ItemFilter.unitsOf(stack) != units)) {
            return;
        }
        ItemFilter[] array = filterArray(insert);
        int i = slot(side, resource);
        if (array[i] == null) {
            if (stack.isEmpty()) {
                return;
            }
            array[i] = new ItemFilter();
        }
        if (array[i].set(slot, stack, world.registryAccess())) {
            onFilterChanged(insert);
        }
    }

    /**
     * Step F124 (201): "Add from block". Lists each item (or fluid) in the block on this side in this side's filter, once
     * each, in the free slots, until the filter is full. Looks at most maxSlots slots or tanks, once, on a click (never
     * per tick). Returns how many entries were added. Items and fluids only (chemicals and energy have no such list here).
     */
    public int addFromNeighbor(ServerLevel world, BlockPos pipePos, Direction side, boolean insert, int resource,
                               int maxSlots) {
        if (!carries(resource) || (resource != PipeKind.ITEMS && resource != PipeKind.FLUIDS)) {
            return 0;
        }
        BlockPos neighbor = pipePos.relative(side);
        if (!com.daisychain.network.Loaded.isLoaded(world, neighbor)) {
            return 0;
        }
        ItemFilter current = filterArray(insert)[slot(side, resource)];
        if (current != null && current.isFull()) {
            return 0; // nothing could be added: don't read the block
        }
        net.minecraft.world.level.block.entity.BlockEntity blockEntity = world.getBlockEntity(neighbor);
        java.util.List<ItemStack> found = new java.util.ArrayList<>();
        // An item is listed once whatever its data, so only its first stack is copied (and measured by the filter).
        java.util.Set<Item> seen = new it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet<>();
        if (resource == PipeKind.ITEMS) {
            net.minecraftforge.items.IItemHandler handler = blockEntity == null ? null : blockEntity.getCapability(
                    net.minecraftforge.common.capabilities.ForgeCapabilities.ITEM_HANDLER, side.getOpposite())
                    .resolve().orElse(null);
            if (handler != null) {
                for (int slot = 0; slot < Math.min(handler.getSlots(), maxSlots); slot++) {
                    ItemStack stack = handler.getStackInSlot(slot);
                    if (!stack.isEmpty() && seen.add(stack.getItem())) {
                        found.add(stack.copyWithCount(1));
                    }
                }
            }
        } else {
            // Vanilla cauldrons have no block entity and Forge 1.20.1 gives them no fluid handler: use the one the
            // pipes use (CapCache), so a cauldron lists its water or lava here too.
            net.minecraftforge.fluids.capability.IFluidHandler handler = blockEntity != null ? blockEntity.getCapability(
                    net.minecraftforge.common.capabilities.ForgeCapabilities.FLUID_HANDLER, side.getOpposite())
                    .resolve().orElse(null)
                    : com.daisychain.network.CauldronFluidHandler.isCauldron(world.getBlockState(neighbor))
                    ? new com.daisychain.network.CauldronFluidHandler(world, neighbor) : null;
            if (handler != null) {
                for (int tank = 0; tank < Math.min(handler.getTanks(), maxSlots); tank++) {
                    net.minecraftforge.fluids.FluidStack fluid = handler.getFluidInTank(tank);
                    if (!fluid.isEmpty()) {
                        found.add(com.daisychain.filter.FluidGhost.of(fluid, world.registryAccess()));
                    }
                }
            }
        }
        if (found.isEmpty()) {
            return 0;
        }
        ItemFilter[] array = filterArray(insert);
        int i = slot(side, resource);
        if (array[i] == null) {
            array[i] = new ItemFilter();
        }
        ItemFilter filter = array[i];
        int added = 0;
        int free = 0;
        for (ItemStack entry : found) {
            while (free < ItemFilter.SIZE && !filter.isSlotEmpty(free)) {
                free++;
            }
            if (free >= ItemFilter.SIZE) {
                break; // the filter is full
            }
            if (filter.set(free, entry, world.registryAccess())) { // refused if already listed
                added++;
            }
        }
        if (added > 0) {
            onFilterChanged(insert);
        }
        return added;
    }

    /**
     * Server only. Changes how one entry matches (already validated by the caller: mode, tag exists, menu open).
     * The filter itself refuses impossible or duplicate entries.
     */
    public void setFilterMatch(Direction side, int slot, MatchMode mode, @Nullable ResourceLocation tag, boolean insert,
                               int resource) {
        if (!carries(resource)) {
            return;
        }
        ItemFilter filter = filterArray(insert)[slot(side, resource)];
        if (filter != null && filter.setMatch(slot, mode, tag)) {
            onFilterChanged(insert);
        }
    }

    /**
     * Server only. Sets one filter entry's own Batch / Keep / Fill (ItemFilter.UNSET = use the side's value).
     * The filter refuses empty entries and out-of-range values.
     */
    public void setFilterNumber(Direction side, int slot, int which, int value, boolean insert, int resource) {
        if (!carries(resource)) {
            return;
        }
        ItemFilter filter = filterArray(insert)[slot(side, resource)];
        if (filter != null && filter.setNumber(slot, which, value)) {
            onFilterChanged(insert);
        }
    }

    /** Server only. Empties the side's filter for this resource (so everything passes again). */
    public void clearFilter(Direction side, boolean insert, int resource) {
        if (!carries(resource)) {
            return;
        }
        ItemFilter filter = filterArray(insert)[slot(side, resource)];
        if (filter != null && filter.isActive()) {
            filter.clear();
            onFilterChanged(insert);
        }
    }

    private void onFilterChanged(boolean insert) {
        if (owner != null) {
            filterMask = computeFilterMask();
            owner.ruleEdited(insert);
            return;
        }
        if (insert) {
            setChanged();
            if (level instanceof ServerLevel serverLevel) {
                // Step 117: the destination picks up the (possibly new) filter object in place.
                NetworkManager.get(serverLevel).onInsertSettingsChanged(worldPosition);
            }
            return;
        }
        byte before = filterMask;
        filterMask = computeFilterMask();
        setChanged();
        if (before != filterMask && level instanceof ServerLevel serverLevel) {
            BasePipeBlock.refreshArms(serverLevel, worldPosition); // a pull side with no inventory may appear/disappear
        }
        if (level instanceof ServerLevel serverLevel) {
            // Items that were blocked may pass now (or the other way round): run the side again soon.
            NetworkManager.get(serverLevel).wakeExtractor(worldPosition);
        }
    }

    /** Sides whose pull filter has entries for any resource. */
    private byte computeFilterMask() {
        int mask = 0;
        for (int i = 0; i < SLOTS; i++) {
            if (filters[i] != null && filters[i].isActive()) {
                mask |= 1 << (i % 6);
            }
        }
        return (byte) mask;
    }

    /** Folds the per-resource bits (resource * 6 + side; 24 since step 170) into 6 side bits. */
    private static int sidesOf(int bits) {
        return (bits | (bits >>> 6) | (bits >>> 12) | (bits >>> 18)) & 0b111111;
    }

    /**
     * Pull sides with anything set: an upgrade, a filter, or any setting changed from its default (redstone,
     * distribution, send back, filter mode, batch, keep, fill, for any resource). These keep their arm and cap even
     * with no inventory next to them (zerobit's choice, step 21f). All of these are synced, so clients compute the same
     * mask.
     */
    public int keptPullMask() {
        return pullSettingSides() & extractMask;
    }

    /**
     * Step 67 (zerobit): true if any side stores pull settings or an upgrade, pulling or not. Such a pipe keeps its
     * block entity, so a side switched away from Pull (by accident or not) gets everything back when it pulls again.
     */
    public boolean hasPullSettings() {
        return pullSettingSides() != 0;
    }

    /** Sides with any pull setting or upgrade stored (see keptPullMask), whatever their mode now. */
    private int pullSettingSides() {
        int mask = filterMask | selfFeedMask | sidesOf(filterDenyBits) | sidesOf(pullOffBits);
        for (int i = 0; i < 6; i++) {
            if (upgrades[i] != 0 || redstone[i] != 0 || distribution[i] != 0) {
                mask |= 1 << i;
            }
        }
        for (int i = 0; i < SLOTS; i++) {
            if (batch[i] != 0 || keep[i] != 0 || fill[i] != 0 || interval[i] != 0) {
                mask |= 1 << (i % 6);
            }
        }
        return mask;
    }

    // ---------------------------------------------------------------- Settings Copier (step 24)

    /**
     * One side's pull settings (insert = false) or insert settings, for the Settings Copier. Shared settings are at the
     * top; each resource this pipe carries gets its own sub-tag (Items / Fluids / Energy / Chemicals) with its filter mode, amounts
     * and filter. Pull settings include the upgrade level, so pasting can install the same tier from the player's
     * inventory. Missing keys mean "default".
     */
    public CompoundTag copySide(Direction side, boolean insert, HolderLookup.Provider registries) {
        CompoundTag result = copyRule(side,insert,registries);
        saveNames(result,"ChannelNames",side);
        ChannelFace face = channels(side);
        if (face != null) {
            CompoundTag channels = face.save(registries,true);
            for (int i=0; i<ChannelFace.LIMIT; i++) {
                var rule = face.rule(i);
                if (rule == null) continue;
                CompoundTag entry = new CompoundTag();
                entry.put("Pull",rule.copyRule(side,false,registries));
                entry.put("Insert",rule.copyRule(side,true,registries));
                entry.putInt("Expected",rule.expectedFilters(side));
                channels.put(Integer.toString(i),entry);
            }
            result.put("Channels",channels);
        }
        return result;
    }

    private CompoundTag copyRule(Direction side, boolean insert, HolderLookup.Provider registries) {
        int i = side.get3DDataValue();
        CompoundTag tag = new CompoundTag();
        if (insert) {
            tag.putInt("Priority", priority[i]);
            tag.putByte("Redstone", insertRedstone[i]);
        } else {
            tag.putByte("Redstone", redstone[i]);
            tag.putByte("Distribution", distribution[i]);
            tag.putBoolean("SendBack", allowsSelfFeed(side));
            tag.putByte("Upgrade", upgrades[i]);
        }
        PipeKind kind = kind();
        for (int resource = 0; resource < PipeKind.RESOURCE_COUNT; resource++) {
            if (!kind.carries(resource)) {
                continue;
            }
            int r = slot(side, resource);
            CompoundTag part = new CompoundTag();
            ItemFilter filter;
            part.putBoolean("Off", insert ? !acceptsResource(side, resource) : !pullsResource(side, resource));
            if (insert) {
                part.putBoolean("Deny", insertFilterDenies(side, resource));
                part.putInt("MaxStock", maxStock[r]);
                filter = insertFilters[r];
            } else {
                part.putBoolean("Deny", filterDenies(side, resource));
                part.putInt("Batch", batch[r]);
                part.putInt("Keep", keep[r]);
                part.putInt("Fill", fill[r]);
                part.putInt("Interval", interval[r]);
                filter = filters[r];
            }
            if (filter != null && filter.isActive()) {
                part.put("Filter", filter.save(registries));
            }
            tag.put(RESOURCE_KEYS[resource], part);
        }
        return tag;
    }

    /**
     * The copied values for one resource: its sub-tag, or (copies made before step 31 held one resource at the top) the
     * top-level tag for the pipe's own resource.
     */
    public static CompoundTag copiedResource(CompoundTag tag, int resource, PipeKind kind) {
        if (tag.contains(RESOURCE_KEYS[resource], Tag.TAG_COMPOUND)) {
            return tag.getCompound(RESOURCE_KEYS[resource]);
        }
        return kind.resource() == resource ? tag : new CompoundTag();
    }

    /**
     * Step 177: true for the chemicals of a pull side copy taken from a universal pipe before universal pipes carried
     * chemicals (it has items, fluids and energy but no chemicals). Pasting it leaves chemicals off, as such a pipe's own
     * sides start (step 176), so pasting an old copy doesn't start pulling chemicals out of a machine.
     */
    private static boolean copiedBeforeChemicals(CompoundTag tag, int resource, PipeKind kind) {
        return resource == PipeKind.CHEMICALS && kind == PipeKind.UNIVERSAL
                && !tag.contains(RESOURCE_KEYS[PipeKind.CHEMICALS], Tag.TAG_COMPOUND)
                && tag.contains(RESOURCE_KEYS[PipeKind.ITEMS], Tag.TAG_COMPOUND)
                && tag.contains(RESOURCE_KEYS[PipeKind.FLUIDS], Tag.TAG_COMPOUND)
                && tag.contains(RESOURCE_KEYS[PipeKind.ENERGY_RES], Tag.TAG_COMPOUND);
    }

    /**
     * Server only. Replaces one side's pull settings (insert = false) or insert settings with copied ones, filters
     * included. Every value is checked again (the tag comes from an item, which a creative player can edit): out-of-range
     * values become the default. Upgrades are not touched here; the caller installs them from the player's inventory.
     */
    public void pasteSide(Direction side, boolean insert, CompoundTag tag, HolderLookup.Provider registries) {
        if (owner != null || kind().isRedstone()) return;
        if (tag.contains("Channels")) {
            CompoundTag saved = tag.getCompound("Channels");
            int present = saved.getInt("Present");
            int enabled = saved.getInt("Enabled");
            int inserts = saved.getInt("Insert");
            if (saved.getInt("Version") != 1 || present==0 || (present & ~255)!=0
                    || (enabled & ~present)!=0 || (inserts & ~present)!=0
                    || !saved.contains("Insert",Tag.TAG_INT) || !saved.contains("Paused",Tag.TAG_BYTE)
                    || insert != ((present & ~inserts)==0)) return;
            ChannelFace face = new ChannelFace(this,side);
            if ((present & 1) == 0) face.configure(0,false,false,true);
            // Validate detached copies before changing either direction on the real face.
            for (int index=0; index<ChannelFace.LIMIT; index++) {
                int bit = 1 << index;
                if ((present & bit)==0) continue;
                CompoundTag entry = saved.getCompound(Integer.toString(index));
                if (!entry.contains("Expected",Tag.TAG_INT) || !entry.contains("Pull",Tag.TAG_COMPOUND)
                        || !entry.contains("Insert",Tag.TAG_COMPOUND)) return;
                face.configure(index,(inserts & bit)!=0,(enabled & bit)!=0,false);
                var rule = index == 0 ? newRule() : face.rule(index);
                rule.pasteRule(side,false,entry.getCompound("Pull"),registries);
                rule.pasteRule(side,true,entry.getCompound("Insert"),registries);
                if (rule.expectedFilters(side) != entry.getInt("Expected")) return;
            }
            if (faces == null) faces = new ChannelFace[6];
            faces[side.get3DDataValue()] = face;
            face.restorePause(saved.getBoolean("Paused"));
            loadNames(side,tag.getCompound("ChannelNames"));
            pasteRule(side,false,saved.getCompound("0").getCompound("Pull"),registries);
            pasteRule(side,true,saved.getCompound("0").getCompound("Insert"),registries);
            channelsChanged(side);
            return;
        }
        if (channels(side) != null) {
            faces[side.get3DDataValue()] = null;
            if (java.util.Arrays.equals(faces,new ChannelFace[6])) faces = null;
            channelsEdited();
        }
        loadNames(side,tag.getCompound("ChannelNames"));
        pasteRule(side,insert,tag,registries);
    }

    private void pasteRule(Direction side, boolean insert, CompoundTag tag, HolderLookup.Provider registries) {
        int i = side.get3DDataValue();
        int bit = 1 << i;
        int keptBefore = keptPullMask();
        if (insert) {
            int newPriority = tag.getInt("Priority");
            priority[i] = newPriority >= MIN_PRIORITY && newPriority <= MAX_PRIORITY ? newPriority : 0;
            int newRedstone = tag.getByte("Redstone"); // copies made before step 40 have none: Always
            insertRedstone[i] = (byte) (newRedstone >= 0 && newRedstone < INSERT_REDSTONE_MODES ? newRedstone : 0);
        } else {
            int newRedstone = tag.getByte("Redstone");
            redstone[i] = (byte) (newRedstone >= 0 && newRedstone < RedstoneMode.values().length ? newRedstone : 0);
            int newDistribution = tag.getByte("Distribution");
            distribution[i] = (byte) (newDistribution >= 0 && newDistribution < Distribution.values().length
                    ? newDistribution : 0);
            selfFeedMask = (byte) (tag.getBoolean("SendBack") ? selfFeedMask | bit : selfFeedMask & ~bit);
        }
        PipeKind kind = kind();
        for (int resource = 0; resource < PipeKind.RESOURCE_COUNT; resource++) {
            if (!kind.carries(resource)) {
                continue;
            }
            CompoundTag part = copiedResource(tag, resource, kind);
            PipeKind units = PipeKind.ofResource(resource);
            int r = slot(side, resource);
            ListTag entries = part.getList("Filter", Tag.TAG_COMPOUND);
            ItemFilter pasted = null;
            if (!entries.isEmpty() && units.hasFilter()) {
                ItemFilter filter = new ItemFilter();
                filter.load(entries, registries);
                pasted = filter.isActive() ? filter : null;
            }
            boolean deny = part.getBoolean("Deny");
            boolean off = part.getBoolean("Off") || (!insert && copiedBeforeChemicals(tag, resource, kind));
            if (insert) {
                insertOffBits = off ? insertOffBits | (1 << r) : insertOffBits & ~(1 << r);
                maxStock[r] = inRange(part.getInt("MaxStock"), units.maxStock());
                insertDenyBits = deny ? insertDenyBits | (1 << r) : insertDenyBits & ~(1 << r);
                insertFilters[r] = pasted;
            } else {
                pullOffBits = off ? pullOffBits | (1 << r) : pullOffBits & ~(1 << r);
                filterDenyBits = deny ? filterDenyBits | (1 << r) : filterDenyBits & ~(1 << r);
                batch[r] = inRange(part.getInt("Batch"), units.maxBatch());
                keep[r] = inRange(part.getInt("Keep"), units.maxStock());
                fill[r] = inRange(part.getInt("Fill"), units.maxStock());
                interval[r] = inRange(part.getInt("Interval"), MAX_SEND_INTERVAL); // copies before step 123: 0
                filters[r] = pasted;
            }
        }
        filterMask = computeFilterMask();
        setChanged();
        if (level instanceof ServerLevel serverLevel) {
            BlockState state = getBlockState();
            serverLevel.sendBlockUpdated(worldPosition, state, state, Block.UPDATE_CLIENTS);
            NetworkManager.get(serverLevel).wakeExtractor(worldPosition);
            if (keptPullMask() != keptBefore) {
                BasePipeBlock.refreshArms(serverLevel, worldPosition); // a pull side with no inventory may appear/disappear
            }
            if (insert) {
                // Step 117: the network's destinations are updated in place (no rebuild).
                NetworkManager.get(serverLevel).onInsertSettingsChanged(worldPosition);
            }
        }
    }

    private static int inRange(int value, int max) {
        return value >= 0 && value <= max ? value : 0;
    }

    // ---------------------------------------------------------------- upgrades

    public int upgradeLevel(Direction side) {
        return owner == null ? upgrades[side.get3DDataValue()] : owner.upgradeLevel(side);
    }

    public boolean hasUpgrades() {
        for (byte level : upgrades) {
            if (level != 0) {
                return true;
            }
        }
        return false;
    }

    /** Server only. Callers hand out or take the matching item themselves. */
    public void setUpgradeLevel(Direction side, int level) {
        if (level < 0 || level > 5) {
            return;
        }
        boolean hadOne = upgrades[side.get3DDataValue()] != 0;
        upgrades[side.get3DDataValue()] = (byte) level;
        setChanged();
        if (this.level instanceof ServerLevel serverLevel) {
            BlockState state = getBlockState();
            serverLevel.sendBlockUpdated(worldPosition, state, state, Block.UPDATE_CLIENTS);
            NetworkManager.get(serverLevel).wakeExtractor(worldPosition);
            if (hadOne != (level != 0)) {
                BasePipeBlock.refreshArms(serverLevel, worldPosition); // a pull side with no inventory may appear/disappear
            }
        }
    }

    /** Drops every installed upgrade as an item at the pipe and clears them. Never deletes upgrades. */
    public void dropUpgrades(Level world, BlockPos pos) {
        for (int i = 0; i < upgrades.length; i++) {
            UpgradeItem item = ModItems.upgradeFor(upgrades[i]);
            if (item != null) {
                BasePipeBlock.dropAt(world, pos, new ItemStack(item)); // review R2: not popResource (doTileDrops)
            }
            upgrades[i] = 0;
        }
        setChanged();
    }

    // ---------------------------------------------------------------- facade cover (step F53)

    /** The block this pipe is covered with, or null. */
    @Nullable
    public BlockState cover() {
        return cover;
    }

    public boolean hasCover() {
        return cover != null;
    }

    /**
     * Step 129c: counts covered pipes appearing, changing or going away on the client (loaded, cover changed, broken,
     * unloaded). The wrench see-through overlay (client/WrenchCoverOverlay) rebuilds when it changes. Plain int: only
     * the client thread writes and reads it.
     */
    private static int clientCoverChanges;

    public static int clientCoverChanges() {
        return clientCoverChanges;
    }

    /**
     * Server only. Sets or (null) clears the cover. Callers hand out or take the facade item themselves, and check that
     * the block is allowed (FacadeItem.canCover). Sends the change to clients.
     */
    public void setCover(@Nullable BlockState newCover) {
        BlockState value = newCover == null || newCover.isAir() ? null : newCover;
        if (value == cover) {
            return;
        }
        cover = value;
        setChanged();
        if (level instanceof ServerLevel serverLevel) {
            BasePipeBlock.syncCoverState(serverLevel, worldPosition); // step 127: full block, light
            BlockState state = serverLevel.getBlockState(worldPosition);
            serverLevel.sendBlockUpdated(worldPosition, state, state, Block.UPDATE_CLIENTS);
        }
    }

    /** Step 127: false if the block state's cover value doesn't match the stored cover (saved before step 127). */
    public boolean coverStateMatches() {
        BlockState state = getBlockState();
        return !(state.getBlock() instanceof BasePipeBlock)
                || state.getValue(BasePipeBlock.COVER) == BasePipeBlock.coverShapeOf(cover);
    }

    /**
     * Facades step 2 (step F54, port of 126): the cover handed to the pipe's model (client/PipeBakedModel) when its chunk
     * section is drawn. Lives here, not in the client package, because this class is loaded on servers too.
     */
    public static final ModelProperty<BlockState> COVER_MODEL = new ModelProperty<>();

    public static final ModelProperty<Integer> MIXED_MODEL = new ModelProperty<>();

    public int mixedMask() {
        int bits = 0;
        if (faces != null) {
            for (int i = 0; i < faces.length; i++) {
                if (faces[i] != null && faces[i].mixed()) bits |= 1 << i;
            }
        }
        return bits;
    }

    /** Step 126: client main thread. The model draws the cover block instead of the pipe when there is one. */
    @Override
    public ModelData getModelData() {
        BlockState shown = cover;
        int mixed = mixedMask();
        if (shown == null && mixed == 0) return ModelData.EMPTY;
        var builder = ModelData.builder();
        if (shown != null) builder.with(COVER_MODEL, shown);
        if (mixed != 0) builder.with(MIXED_MODEL, mixed);
        return builder.build();
    }

    /** Drops the cover as a facade item at the pipe and clears it. Never deletes it (same rules as dropUpgrades). */
    public void dropCover(Level world, BlockPos pos) {
        if (cover != null) {
            BasePipeBlock.dropAt(world, pos, FacadeItem.of(cover, 1)); // review R2: not popResource (doTileDrops)
            cover = null;
            setChanged();
        }
    }

    // ---------------------------------------------------------------- lifecycle

    @Override
    public void onLoad() {
        super.onLoad();
        if (level != null && level.isClientSide() && cover != null) {
            clientCoverChanges++; // step 129c
        }
        syncExtractor();
        if (level instanceof ServerLevel serverLevel && (redrawOnLoad || !coverStateMatches())) {
            // Step F55: a covered pipe saved before covers were in the block state; its tick sets it.
            serverLevel.scheduleTick(worldPosition, getBlockState().getBlock(), 1);
        }
    }

    /** Set while loading if the saved arms don't fit the settings any more; the pipe's next tick redraws them. */
    private boolean redrawOnLoad;

    /** Step F54: set when the chunk unloads (just before setRemoved), so setRemoved leaves Forge's model data alone. */
    private boolean chunkUnloading;

    @Override
    public void onChunkUnloaded() {
        super.onChunkUnloaded();
        chunkUnloading = true;
    }

    @Override
    public void setRemoved() {
        super.setRemoved();
        if (level != null && level.isClientSide() && cover != null) {
            clientCoverChanges++; // step 129c: broken or unloaded
        }
        if (level != null && level.isClientSide() && cover != null && !chunkUnloading) {
            // Step F54 (126b): the block entity went away while covered (the cover was its last setting). Ask Forge to
            // drop the cover it stored for this spot; otherwise break particles would still show the old cover.
            requestModelDataUpdate();
        }
        // Called when the pipe is broken and when its chunk unloads.
        if (level instanceof ServerLevel serverLevel) {
            NetworkManager manager = NetworkManager.getExisting(serverLevel);
            if (manager != null) {
                manager.setExtractor(worldPosition, 0, null);
            }
        }
    }

    /** Tells the network manager which sides of this pipe pull. Server only. */
    /**
     * Step 93: takes over another pipe's settings (a tier swap). Same as loading from disk, then the pull sides are
     * registered again at once (onLoad may already have run with no settings). Server only.
     */
    void takeOver(CompoundTag saved) {
        load(saved);
        setChanged();
        syncExtractor();
    }

    private void syncExtractor() {
        if (level instanceof ServerLevel serverLevel && !isRemoved()) {
            NetworkManager.get(serverLevel).setExtractor(worldPosition, extractMask, this);
        }
    }

    // ---------------------------------------------------------------- save / sync

    /** Disk save: the settings plus the filters. */
    @Override
    protected void saveAdditional(CompoundTag tag) {
        super.saveAdditional(tag);
        HolderLookup.Provider registries = null; // 1.20.1: item NBT needs no registry lookup
        saveSettings(tag);
        saveFilters(tag, "Filters", filters, registries);
        saveFilters(tag, "InsertFilters", insertFilters, registries);
        tag.putByte("PullFromInsert", pullFromInsertMask);
        saveChannels(tag,registries,false);
    }

    private static void saveFilters(CompoundTag tag, String key, ItemFilter[] array, HolderLookup.Provider registries) {
        ListTag list = new ListTag();
        for (int i = 0; i < SLOTS; i++) {
            if (array[i] != null && array[i].isActive()) {
                CompoundTag entry = new CompoundTag();
                entry.putByte("Side", (byte) (i % 6));
                entry.putByte("Resource", (byte) (i / 6));
                entry.put("Entries", array[i].save(registries));
                list.add(entry);
            }
        }
        if (!list.isEmpty()) {
            tag.put(key, list);
        }
    }

    /**
     * Everything clients need (sent in block updates): no filters.
     * Review R14 (2026-11-09): a value that is all zero (its default) is left out, and every loader already reads a
     * missing key as zero, in old and new versions alike. A pipe with one plain pull side saves and sends a few bytes
     * instead of about 600. "Extract" is always written: a client ignores an update with nothing in it, and would
     * then keep the values it had.
     */
    private void saveSettings(CompoundTag tag) {
        tag.putByte("Extract", extractMask);
        putByteIfSet(tag, "Disconnect", disconnectMask);
        putByteIfSet(tag, "Output", outputMask); // step 163
        putBytesIfSet(tag, "Redstone", redstone);
        putBytesIfSet(tag, "Distribution", distribution);
        putByteIfSet(tag, "SelfFeed", selfFeedMask);
        putBytesIfSet(tag, "Upgrades", upgrades);
        putIntIfSet(tag, "FilterDeny", filterDenyBits);
        putByteIfSet(tag, "FilterMask", filterMask);
        putIntsIfSet(tag, "Batch", batch);
        putIntsIfSet(tag, "Keep", keep);
        putIntsIfSet(tag, "Fill", fill);
        putIntsIfSet(tag, "Priority", priority);
        putIntIfSet(tag, "InsertDeny", insertDenyBits);
        putIntsIfSet(tag, "MaxStock", maxStock);
        putIntsIfSet(tag, "Interval", interval);
        putIntIfSet(tag, "PullOff", pullOffBits);
        putIntIfSet(tag, "InsertOff", insertOffBits);
        putBytesIfSet(tag, "InsertRedstone", insertRedstone);
        putByteIfSet(tag, "View", viewMode);
        if (kind() == PipeKind.UNIVERSAL) {
            tag.putBoolean(CHEMICALS_KNOWN, true); // step F100: saved since universal pipes carry chemicals
        }
        if (cover != null) {
            tag.put("Cover", NbtUtils.writeBlockState(cover)); // step F53
        }
    }

    // Each writes the same kind of tag as before (the loaders tell old saves apart by the kind of tag).
    private static void putByteIfSet(CompoundTag tag, String key, byte value) {
        if (value != 0) {
            tag.putByte(key, value);
        }
    }

    private static void putIntIfSet(CompoundTag tag, String key, int value) {
        if (value != 0) {
            tag.putInt(key, value);
        }
    }

    private static void putBytesIfSet(CompoundTag tag, String key, byte[] values) {
        for (byte value : values) {
            if (value != 0) {
                tag.putByteArray(key, values);
                return;
            }
        }
    }

    private static void putIntsIfSet(CompoundTag tag, String key, int[] values) {
        for (int value : values) {
            if (value != 0) {
                tag.putIntArray(key, values);
                return;
            }
        }
    }

    @Override
    public void load(CompoundTag tag) {
        super.load(tag);
        HolderLookup.Provider registries = null; // 1.20.1: item NBT needs no registry lookup
        extractMask = (byte) (tag.getByte("Extract") & 0b111111);
        disconnectMask = (byte) (tag.getByte("Disconnect") & 0b111111);
        outputMask = (byte) (tag.getByte("Output") & 0b111111); // step F88; none before
        copyValidated(tag.getByteArray("Redstone"), redstone, RedstoneMode.values().length);
        copyValidated(tag.getByteArray("InsertRedstone"), insertRedstone, INSERT_REDSTONE_MODES); // none before step 40
        int view = tag.getByte("View");
        viewMode = (byte) (view >= VIEW_DEFAULT && view <= VIEW_ADVANCED ? view : VIEW_DEFAULT);
        if (tag.contains("PullFromInsert")) { // disk only: block updates to clients don't carry it
            pullFromInsertMask = (byte) (tag.getByte("PullFromInsert") & 0b111111);
        }
        copyValidated(tag.getByteArray("Distribution"), distribution, Distribution.values().length);
        selfFeedMask = (byte) (tag.getByte("SelfFeed") & 0b111111);
        copyValidated(tag.getByteArray("Upgrades"), upgrades, 6);
        int[] savedPriority = tag.getIntArray("Priority");
        for (int i = 0; i < 6; i++) {
            int value = i < savedPriority.length ? savedPriority[i] : 0;
            priority[i] = value >= MIN_PRIORITY && value <= MAX_PRIORITY ? value : 0;
        }
        // Saves from before step 31 hold one value per side for the pipe's own resource: put them there.
        PipeKind kind = kind();
        int legacyResource = kind.firstResource();
        filterDenyBits = loadBits(tag, "FilterDeny", legacyResource, kind);
        insertDenyBits = loadBits(tag, "InsertDeny", legacyResource, kind);
        pullOffBits = loadBits(tag, "PullOff", legacyResource, kind);
        insertOffBits = loadBits(tag, "InsertOff", legacyResource, kind);
        if (kind == PipeKind.UNIVERSAL && !tag.getBoolean(CHEMICALS_KNOWN)) {
            // Step 176: a universal pipe saved before it carried chemicals. Its sides start with chemicals switched off,
            // so an update never changes what a working setup pulls; the player turns them on per side.
            pullOffBits |= 0b111111 << (PipeKind.CHEMICALS * 6);
        }
        loadNumbers(tag.getIntArray("Batch"), batch, legacyResource, kind, true);
        loadNumbers(tag.getIntArray("Keep"), keep, legacyResource, kind, false);
        loadNumbers(tag.getIntArray("Fill"), fill, legacyResource, kind, false);
        loadNumbers(tag.getIntArray("MaxStock"), maxStock, legacyResource, kind, false);
        loadIntervals(tag.getIntArray("Interval"), interval, kind); // none before step 123
        loadFilters(tag, "InsertFilters", insertFilters, legacyResource, kind, registries);
        // Block updates to clients don't include filters, so a missing list just means "none here".
        boolean hadFilters = loadFilters(tag, "Filters", filters, legacyResource, kind, registries);
        // Disk saves have the filters themselves; client updates only carry the mask.
        filterMask = hadFilters ? computeFilterMask() : (byte) (tag.getByte("FilterMask") & 0b111111);
        int previousMixed = mixedMask();
        faces = null;
        int expectedFaces = tag.getByte("ChannelMask") & 63;
        if (owner == null && !kind.isRedstone()
                && (expectedFaces != 0 || tag.contains("Channels") || tag.contains("ChannelView"))) {
            boolean client = expectedFaces == 0 && !tag.contains("Channels");
            CompoundTag saved = tag.getCompound(client ? "ChannelView" : "Channels");
            faces = new ChannelFace[6];
            for (Direction side : Direction.values()) {
                int index = side.get3DDataValue();
                if (saved.contains(side.getName()) || (expectedFaces & (1 << index)) != 0) {
                    faces[index] = ChannelFace.read(this,side,saved.getCompound(side.getName()),registries,client);
                }
            }
        }
        // Saves where a channel side had lost its pull mark (see withChannelPulls): put it back, and redraw the arms.
        byte savedExtract = extractMask;
        extractMask = (byte) withChannelPulls(savedExtract);
        redrawOnLoad = extractMask != savedExtract;
        channelNames = null;
        if (owner == null && !kind.isRedstone() && tag.contains("ChannelNames",Tag.TAG_COMPOUND)) {
            CompoundTag names = tag.getCompound("ChannelNames");
            for (Direction side : Direction.values()) {
                if (names.contains(side.getName())) loadNames(side,names.getCompound(side.getName()));
            }
        }
        // Step 125: disk saves and client updates both carry the cover when there is one; missing = none.
        BlockState coverBefore = cover;
        cover = tag.contains("Cover", Tag.TAG_COMPOUND) ? readCover(tag.getCompound("Cover")) : null;
        if (level != null && level.isClientSide() && (cover != coverBefore || mixedMask() != previousMixed)) {
            requestModelDataUpdate();
            if (cover != coverBefore) clientCoverChanges++;
        }
        // Step F103: settings written into a pipe that is already in the world (/setblock with data, a schematic or
        // building-tool paste). Forge ran onLoad when the block was placed, before these settings arrived: the pull
        // sides were registered empty and the arms were drawn without them (a pull side shown as a plain connection).
        // Register them again now, and redraw the arms from the settings next tick (BasePipeBlock.tick). A chunk loading
        // from disk calls load before the block entity has a level, so this does nothing there (onLoad registers them).
        // The network is rebuilt too: its destinations still had the old insert filters and priorities.
        if (level instanceof ServerLevel serverLevel && !isRemoved()) {
            syncExtractor();
            NetworkManager.get(serverLevel).onPipeChanged(worldPosition);
            serverLevel.scheduleTick(worldPosition, getBlockState().getBlock(), 1);
        }
    }

    /** A saved cover, or null if its block no longer exists (its mod was removed: reads as air). */
    @Nullable
    private static BlockState readCover(CompoundTag tag) {
        BlockState state = NbtUtils.readBlockState(BuiltInRegistries.BLOCK.asLookup(), tag);
        return state.isAir() ? null : state;
    }

    /** Step 123: Send every values, one per side per resource (always the full layout); bad values become 0. */
    private static void loadIntervals(int[] from, int[] to, PipeKind kind) {
        for (int i = 0; i < SLOTS; i++) {
            to[i] = i < from.length && kind.carries(i / 6) ? inRange(from[i], MAX_SEND_INTERVAL) : 0;
        }
    }

    /** Reads per-resource bits; an old byte value (6 side bits) belongs to the pipe's own resource. */
    private static int loadBits(CompoundTag tag, String key, int legacyResource, PipeKind kind) {
        int bits = tag.getTagType(key) == Tag.TAG_BYTE ? (tag.getByte(key) & 0b111111) << (legacyResource * 6)
                : tag.getInt(key);
        int allowed = 0;
        for (int resource = 0; resource < PipeKind.RESOURCE_COUNT; resource++) {
            if (kind.carries(resource)) {
                allowed |= 0b111111 << (resource * 6);
            }
        }
        return bits & allowed;
    }

    /**
     * Copies saved numbers in, each checked against its resource's limit (items, mB or FE); resources this pipe doesn't
     * carry stay 0. An old 6-value array belongs to the pipe's own resource.
     */
    private static void loadNumbers(int[] from, int[] to, int legacyResource, PipeKind kind, boolean isBatch) {
        // An in-memory NBT round trip can reuse the live array. Read each slot before overwriting it.
        boolean legacy = from.length == 6;
        for (int i = 0; i < SLOTS; i++) {
            int resource = i / 6;
            if (!kind.carries(resource)) {
                to[i] = 0;
                continue;
            }
            int index = legacy ? (resource == legacyResource ? i % 6 : -1) : i;
            int value = index >= 0 && index < from.length ? from[index] : 0;
            PipeKind units = PipeKind.ofResource(resource);
            to[i] = inRange(value, isBatch ? units.maxBatch() : units.maxStock());
        }
    }

    /** Loads a filter list into the array (cleared first). Returns true if the tag had the list at all. */
    private static boolean loadFilters(CompoundTag tag, String key, ItemFilter[] array, int legacyResource,
                                       PipeKind kind, HolderLookup.Provider registries) {
        java.util.Arrays.fill(array, null);
        ListTag list = tag.getList(key, Tag.TAG_COMPOUND);
        for (int k = 0; k < list.size(); k++) {
            CompoundTag entry = list.getCompound(k);
            int side = entry.getByte("Side");
            int resource = entry.contains("Resource") ? entry.getByte("Resource") : legacyResource;
            if (side >= 0 && side < 6 && kind.carries(resource) && PipeKind.ofResource(resource).hasFilter()) {
                ItemFilter filter = new ItemFilter();
                filter.load(entry.getList("Entries", Tag.TAG_COMPOUND), registries);
                array[resource * 6 + side] = filter.isActive() ? filter : null;
            }
        }
        return !list.isEmpty();
    }

    private static void copyValidated(byte[] from, byte[] to, int valueCount) {
        for (int i = 0; i < to.length; i++) {
            byte value = i < from.length ? from[i] : 0;
            to[i] = value >= 0 && value < valueCount ? value : 0;
        }
    }

    // Clients need the settings too: for predicted pipe arms and for the settings screen.
    @Override
    public CompoundTag getUpdateTag() {
        CompoundTag tag = new CompoundTag();
        saveSettings(tag);
        saveChannels(tag,null,true);
        return tag;
    }

    @Override
    public Packet<ClientGamePacketListener> getUpdatePacket() {
        return ClientboundBlockEntityDataPacket.create(this);
    }

    /**
     * Client: settings arrived from the server. If an upgrade changed, redraw this block so the
     * ring behind the pull cap shows the new tier color; the same when the cover changed (step 125).
     * Mixed can change without changing the physical Extract block state.
     */
    @Override
    public void onDataPacket(Connection net, ClientboundBlockEntityDataPacket packet) {
        int before = packedUpgrades();
        int mixedBefore = mixedMask();
        BlockState coverBefore = cover;
        super.onDataPacket(net, packet);
        if (level != null && level.isClientSide() && (packedUpgrades() != before || cover != coverBefore
                || mixedBefore != mixedMask())) {
            BlockState state = getBlockState();
            level.sendBlockUpdated(worldPosition, state, state, Block.UPDATE_IMMEDIATE);
        }
    }

    /** All six upgrade levels in one int (3 bits each), to spot changes without allocating. */
    private int packedUpgrades() {
        int packed = 0;
        for (int i = 0; i < upgrades.length; i++) {
            packed |= (upgrades[i] & 0b111) << (i * 3);
        }
        return packed;
    }
}
