package com.daisychain.block;

import com.daisychain.item.FacadeItem;
import com.daisychain.item.SettingsCopierItem;
import com.daisychain.item.UpgradeItem;
import com.daisychain.item.UpgradeTier;
import com.daisychain.menu.PullSideMenu;
import com.daisychain.net.PipeAccess;
import com.daisychain.network.HandlerFailures;
import com.daisychain.network.Loaded;
import com.daisychain.network.NetworkManager;
import com.daisychain.network.PipeNetwork;
import com.daisychain.registry.ModItems;
import com.mojang.serialization.MapCodec;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.RandomSource;
import net.minecraft.world.Containers;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.redstone.Orientation;
import net.minecraft.world.level.ScheduledTickAccess;
import net.minecraft.world.level.lighting.LightEngine;
import net.minecraft.world.level.block.SoundType;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.StateDefinition;
import net.minecraft.world.level.block.state.properties.BooleanProperty;
import net.minecraft.world.level.block.state.properties.EnumProperty;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.CollisionContext;
import net.minecraft.world.phys.shapes.EntityCollisionContext;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import com.daisychain.registry.ModTags;

import javax.annotation.Nullable;

/**
 * Base class for every Daisychain pipe. A pipe segment is a plain block with a SideState per side.
 * Only pipes with player-changed settings get a (non-ticking) block entity.
 */
public abstract class BasePipeBlock extends Block implements EntityBlock {

    public static final EnumProperty<SideState> DOWN = EnumProperty.create("down", SideState.class);
    public static final EnumProperty<SideState> UP = EnumProperty.create("up", SideState.class);
    public static final EnumProperty<SideState> NORTH = EnumProperty.create("north", SideState.class);
    public static final EnumProperty<SideState> SOUTH = EnumProperty.create("south", SideState.class);
    public static final EnumProperty<SideState> WEST = EnumProperty.create("west", SideState.class);
    public static final EnumProperty<SideState> EAST = EnumProperty.create("east", SideState.class);
    /** True when this pipe has a PipeDataBlockEntity holding its side settings. */
    public static final BooleanProperty HAS_DATA = BooleanProperty.create("has_data");
    /** Step 127 (facades step 3): the cover's shape and light (the cover block itself is in PipeDataBlockEntity). */
    public static final EnumProperty<CoverShape> COVER = EnumProperty.create("cover", CoverShape.class);

    // Indexed by Direction.get3DDataValue(): DOWN=0, UP=1, NORTH=2, SOUTH=3, WEST=4, EAST=5
    private static final EnumProperty<SideState>[] PROPERTY_BY_DIRECTION = createPropertyArray();
    private static final Direction[] DIRECTIONS = Direction.values();

    // Step 146: the tube is 6 px (5 to 11), as the models draw it.
    private static final VoxelShape CORE = Block.box(5, 5, 5, 11, 11, 11);
    private static final VoxelShape[] ARMS = {
            Block.box(5, 0, 5, 11, 5, 11), // down
            Block.box(5, 11, 5, 11, 16, 11), // up
            Block.box(5, 5, 0, 11, 11, 5), // north
            Block.box(5, 5, 11, 11, 11, 16), // south
            Block.box(0, 5, 5, 5, 11, 11), // west
            Block.box(11, 5, 5, 16, 11, 11) // east
    };
    /** Pull side cap, the part of the pull piece wider than the tube (8x8, 0 to 1.5 px deep), per side. */
    private static final VoxelShape[] PULL_CAPS = {
            Block.box(4, 0, 4, 12, 1.5, 12), // down
            Block.box(4, 14.5, 4, 12, 16, 12), // up
            Block.box(4, 4, 0, 12, 12, 1.5), // north
            Block.box(4, 4, 14.5, 12, 12, 16), // south
            Block.box(0, 4, 4, 1.5, 12, 12), // west
            Block.box(14.5, 4, 4, 16, 12, 12) // east
    };
    /**
     * Step 42a: shapes that match the drawn look, made on first use and kept. Index = arms | pulls << 6, plus 1 << 12 for
     * the one with a ghost arm on every armless side. Filling a slot twice from two threads is harmless.
     */
    private static final VoxelShape[] SHAPE_CACHE = new VoxelShape[1 << 13];
    private static final AABB[] ARM_BOUNDS = {
            ARMS[0].bounds(), ARMS[1].bounds(), ARMS[2].bounds(), ARMS[3].bounds(), ARMS[4].bounds(), ARMS[5].bounds()
    };

    protected BasePipeBlock(Properties properties) {
        super(properties);
        BlockState state = stateDefinition.any().setValue(HAS_DATA, false).setValue(COVER, CoverShape.NONE);
        for (EnumProperty<SideState> property : PROPERTY_BY_DIRECTION) {
            state = state.setValue(property, SideState.NONE);
        }
        registerDefaultState(state);
    }

    @Override
    public abstract MapCodec<? extends BasePipeBlock> codec();

    /** What this pipe type carries (items, fluids, ...). */
    public abstract PipeKind kind();

    /**
     * Step 84 (zerobit): true if a pipe in this state joins this pipe's network. Pipes of the same block always do;
     * energy pipes of every tier join each other. Pipes of different types never connect.
     */
    public boolean linksWith(BlockState other) {
        return sameNetwork(this, other.getBlock());
    }

    /** True if pipes of these two blocks join one network (see linksWith). */
    public static boolean sameNetwork(Block a, Block b) {
        return a == b || (a instanceof EnergyPipeBlock && b instanceof EnergyPipeBlock);
    }

    /**
     * Step 161: true for a Daisychain pipe that moves items, fluids or energy (every pipe but the redstone pipe). Only
     * these have settings screens, upgrades, the Settings Copier, Jade pipe lines and item / fluid / energy networks.
     */
    public static boolean isResourcePipe(BlockState state) {
        return state.getBlock() instanceof BasePipeBlock pipe && !pipe.kind().isRedstone();
    }

    /** The kind of the pipe at this state, or ITEM if it isn't a Daisychain pipe. */
    public static PipeKind kindOf(BlockState state) {
        return state.getBlock() instanceof BasePipeBlock pipe ? pipe.kind() : PipeKind.ITEM;
    }

    /**
     * True if the block at targetPos offers this pipe's resource on targetSide.
     * Only called for positions that are loaded and are not this pipe type.
     */
    protected abstract boolean canConnectToBlock(Level level, BlockPos targetPos, Direction targetSide);

    /**
     * True if this pipe connects (as an insert side) to the block next to it. Never to another of our pipes: pipes of
     * other types don't connect, even now that pull sides of energy and universal pipes take pushed energy (step 109).
     */
    private boolean connectsToBlock(Level level, BlockPos neighborPos, BlockState neighborState, Direction side) {
        if (neighborState.getBlock() instanceof BasePipeBlock) {
            return connectsToOtherPipe(neighborState); // step 161: only the redstone pipe, as an output
        }
        if (neighborState.is(ModTags.NEVER_CONNECT)) {
            return false; // step 197: pack makers' "pipes leave this block alone"
        }
        return !neighborState.isAir() && canConnectToBlock(level, neighborPos, side.getOpposite());
    }

    /** connectsToBlock for a click or a screen: a block that throws when asked is nothing to connect to. */
    private boolean connectsNow(Level level, BlockPos neighborPos, BlockState neighborState, Direction side) {
        try {
            return connectsToBlock(level, neighborPos, neighborState, side);
        } catch (RuntimeException e) {
            HandlerFailures.asking(neighborPos, e);
            return false;
        }
    }

    /** Step 163: true if this side was wrenched to Output toward a block it doesn't connect to (redstone pipe only). */
    protected boolean forcedOutput(BlockGetter level, BlockPos pos, Direction side) {
        return false;
    }

    /** Step 163: the saved forced outputs of the pipe at pos (0 without settings). */
    protected static int outputMask(BlockGetter level, BlockPos pos) {
        BlockState state = level.getBlockState(pos);
        PipeDataBlockEntity data = state.getBlock() instanceof BasePipeBlock ? getData(level, pos, state) : null;
        return data == null ? 0 : data.outputMask();
    }

    /** Step 162: true if the two states of this block differ only in a signal (the redstone pipe's on / off). */
    protected boolean signalOnlyChange(BlockState oldState, BlockState newState) {
        return false;
    }

    /**
     * Step 161: true if this pipe puts an insert arm toward a Daisychain pipe of another type (never one it links
     * with). Only the redstone pipe does, so it can drive the other pipes' redstone settings.
     */
    protected boolean connectsToOtherPipe(BlockState neighborState) {
        return false;
    }

    public static EnumProperty<SideState> propertyFor(Direction direction) {
        return PROPERTY_BY_DIRECTION[direction.get3DDataValue()];
    }

    @SuppressWarnings("unchecked")
    private static EnumProperty<SideState>[] createPropertyArray() {
        return new EnumProperty[]{DOWN, UP, NORTH, SOUTH, WEST, EAST};
    }

    @Override
    protected void createBlockStateDefinition(StateDefinition.Builder<Block, BlockState> builder) {
        builder.add(DOWN, UP, NORTH, SOUTH, WEST, EAST, HAS_DATA, COVER);
    }

    // ---------------------------------------------------------------- block entity

    @Nullable
    @Override
    public BlockEntity newBlockEntity(BlockPos pos, BlockState state) {
        return state.getValue(HAS_DATA) ? new PipeDataBlockEntity(pos, state) : null;
    }

    /**
     * The pipe's settings, or null if it has none. Always use this instead of getBlockEntity directly:
     * clients can keep a stale block entity after the server removed it (has_data went false).
     */
    @Nullable
    public static PipeDataBlockEntity getData(BlockGetter level, BlockPos pos, BlockState state) {
        if (!state.getValue(HAS_DATA)) {
            return null;
        }
        return level.getBlockEntity(pos) instanceof PipeDataBlockEntity data ? data : null;
    }

    /**
     * True if this side is a pull side: drawn as one (step 34: any side marked Pull, with or without a block next to
     * it), or marked to pull while its neighbor's chunk wasn't loaded when the arms were last worked out. Its settings, upgrade and filter can be opened either way; only a real inventory gets pulled from.
     */
    public static boolean isPullSide(BlockGetter level, BlockPos pos, BlockState state, Direction side) {
        if (!(state.getBlock() instanceof BasePipeBlock)) {
            return false;
        }
        SideState sideState = state.getValue(propertyFor(side));
        if (sideState == SideState.EXTRACT) {
            return true;
        }
        // A link switched Off isn't one, even if its numbered channels would pull from a block there.
        return sideState == SideState.NONE && hasBit(extractMask(level, pos, state), side)
                && !hasBit(disconnectMask(level, pos, state), side);
    }

    private static int extractMask(BlockGetter level, BlockPos pos, BlockState state) {
        PipeDataBlockEntity data = getData(level, pos, state);
        return data == null ? 0 : data.extractMask();
    }

    private static int disconnectMask(BlockGetter level, BlockPos pos, BlockState state) {
        PipeDataBlockEntity data = getData(level, pos, state);
        return data == null ? 0 : data.disconnectMask();
    }

    /**
     * Upgrades, insert settings or a facade cover (step 125): things that need the block entity even with no pull or
     * disconnected side.
     */
    private static boolean hasStoredSettings(BlockGetter level, BlockPos pos, BlockState state) {
        PipeDataBlockEntity data = getData(level, pos, state);
        return data != null && (data.hasOpenSideMenu() || data.hasChannels() || data.hasChannelNames() || data.hasUpgrades() || data.hasInsertSettings() || data.hasPullSettings()
                || data.hasCover() || data.outputMask() != 0); // step 163: wrenched redstone outputs
    }

    /**
     * True if this side is an insert side: a normal (connected) side whose neighbor is not a pipe, i.e. an inventory
     * items can be sent into. Never loads the neighbor's chunk.
     */
    public static boolean isInsertSide(Level level, BlockPos pos, BlockState state, Direction side) {
        if (!(state.getBlock() instanceof BasePipeBlock) || state.getValue(propertyFor(side)) != SideState.CONNECTED) {
            return false;
        }
        BlockPos neighborPos = pos.relative(side);
        return level.isLoaded(neighborPos) && !(level.getBlockState(neighborPos).getBlock() instanceof BasePipeBlock);
    }

    /** Server: gives the pipe its block entity if it has none yet (to hold insert settings). Arms don't change. */
    public static void ensureData(ServerLevel level, BlockPos pos) {
        BlockState state = level.getBlockState(pos);
        if (state.getBlock() instanceof BasePipeBlock && !state.getValue(HAS_DATA)) {
            level.setBlock(pos, state.setValue(HAS_DATA, true), Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
        }
    }

    /** Server: removes the block entity again if nothing on the pipe needs it (e.g. an insert screen closed unused). */
    public static void dropDataIfUnused(ServerLevel level, BlockPos pos) {
        BlockState state = level.getBlockState(pos);
        if (state.getBlock() instanceof BasePipeBlock && state.getValue(HAS_DATA)
                && (extractMask(level, pos, state) | disconnectMask(level, pos, state)) == 0
                && !hasStoredSettings(level, pos, state)) {
            refreshArms(level, pos);
        }
    }

    private static boolean hasBit(int mask, Direction direction) {
        return (mask & (1 << direction.get3DDataValue())) != 0;
    }

    /**
     * Review R2 (2026-11-09): drops a stack at a pipe (server side). Not Block.popResource: that drops nothing while
     * the doTileDrops game rule is off, so an upgrade or returned items would be deleted. This is the call vanilla uses
     * for a chest's contents, which has no such rule.
     */
    public static void dropAt(Level level, BlockPos pos, ItemStack stack) {
        if (!level.isClientSide() && !stack.isEmpty()) {
            Containers.dropItemStack(level, pos.getX(), pos.getY(), pos.getZ(), stack);
        }
    }

    // ---------------------------------------------------------------- connections

    /**
     * Works out what one side should look like. Returns null when it can't be decided
     * (the level isn't a full Level, e.g. during world generation).
     * Step 34 (zerobit): a side marked Pull is always a pull side, whatever is next to it (even air), until the wrench
     * changes it; only a pipe of the same type next to it overrides that (pipes connect, they never pull from pipes).
     */
    @Nullable
    private SideState computeSide(LevelReader level, Direction direction, BlockPos neighborPos,
                                  BlockState neighborState, int extractMask, int disconnectMask) {
        if (hasBit(disconnectMask, direction)) {
            return SideState.NONE;
        }
        if (linksWith(neighborState)) {
            boolean neighborDisconnected = hasBit(disconnectMask(level, neighborPos, neighborState), direction.getOpposite());
            return neighborDisconnected ? SideState.NONE : SideState.CONNECTED;
        }
        if (hasBit(extractMask, direction)) {
            return SideState.EXTRACT;
        }
        if (neighborState.isAir()) {
            return SideState.NONE;
        }
        if (forcedOutput(level, neighborPos.relative(direction.getOpposite()), direction)) {
            return SideState.CONNECTED; // step 163: a redstone output wrenched toward a plain block
        }
        if (!(level instanceof Level realLevel)) {
            return null;
        }
        // Step 111: a block entity can change what it offers without a block update (Mekanism's Side Config, or its
        // side config arriving just after it was placed). The first time a pipe meets one, a re-check one tick later
        // starts listening to it (see tick).
        if (realLevel instanceof ServerLevel serverLevel && neighborState.hasBlockEntity()
                && !(neighborState.getBlock() instanceof BasePipeBlock)
                && !NetworkManager.get(serverLevel).isWatched(neighborPos)) {
            serverLevel.scheduleTick(neighborPos.relative(direction.getOpposite()), this, 1);
        }
        try {
            return connectsToBlock(realLevel, neighborPos, neighborState, direction) ? SideState.CONNECTED
                    : SideState.NONE;
        } catch (RuntimeException e) {
            // Another mod's block threw when asked what it offers. The arm stays as it is and is looked at again later.
            HandlerFailures.asking(neighborPos, e);
            if (realLevel instanceof ServerLevel serverLevel) {
                serverLevel.scheduleTick(neighborPos.relative(direction.getOpposite()), this,
                        HandlerFailures.QUARANTINE_TICKS);
            }
            return null;
        }
    }

    /** Recomputes all six sides. Never loads chunks: a pull side next to an unloaded chunk stays a pull side. */
    private BlockState computeAllSides(Level level, BlockPos pos, BlockState state, int extractMask, int disconnectMask) {
        for (Direction direction : DIRECTIONS) {
            BlockPos neighborPos = pos.relative(direction);
            SideState side = hasBit(extractMask, direction) && !hasBit(disconnectMask, direction)
                    ? SideState.EXTRACT : SideState.NONE;
            if (level.isLoaded(neighborPos)) {
                SideState computed = computeSide(level, direction, neighborPos, level.getBlockState(neighborPos),
                        extractMask, disconnectMask);
                if (computed != null) {
                    side = computed;
                } else if (state.getValue(propertyFor(direction)) == SideState.CONNECTED
                        && !hasBit(disconnectMask, direction)) {
                    side = SideState.CONNECTED; // what is there couldn't be asked: keep the arm
                }
            } else if (state.getValue(propertyFor(direction)) == SideState.CONNECTED
                    && !hasBit(disconnectMask, direction)) {
                // Review R4: the neighbor's chunk isn't loaded, so what is there can't be looked at. A connected side
                // stays connected (the scheduled tick below already works this way). Dropping it cut the link to a pipe
                // across the chunk border, and it did not come back when that chunk loaded.
                side = SideState.CONNECTED;
            }
            state = state.setValue(propertyFor(direction), side);
        }
        return state;
    }

    // Reject the placement before consuming the item or changing any neighbor. Commands and
    // schematics with no acting player retain their existing placement behavior.
    @Override
    @Nullable
    public BlockState getStateForPlacement(BlockPlaceContext context) {
        Player player = context.getPlayer();
        if (player != null && context.getLevel() instanceof ServerLevel level) {
            for (Direction direction : DIRECTIONS) {
                BlockPos neighbor = context.getClickedPos().relative(direction);
                if (level.isLoaded(neighbor) && !mayJoin(level, neighbor, level.getBlockState(neighbor),
                        direction.getOpposite(), player)) {
                    ClaimCheck.tellRefused(player); // say why the pipe didn't go down
                    return null;
                }
            }
        }
        return computeAllSides(context.getLevel(), context.getClickedPos(), defaultBlockState(), 0, 0);
    }

    @Override
    protected BlockState updateShape(BlockState state, LevelReader level, ScheduledTickAccess ticks, BlockPos pos,
                                     Direction direction, BlockPos neighborPos, BlockState neighborState,
                                     RandomSource random) {
        SideState side = computeSide(level, direction, neighborPos, neighborState,
                extractMask(level, pos, state), disconnectMask(level, pos, state));
        return side == null ? state : state.setValue(propertyFor(direction), side);
    }

    // ---------------------------------------------------------------- wrench

    @Override
    protected InteractionResult useItemOn(ItemStack stack, BlockState state, Level level, BlockPos pos,
                                          Player player, InteractionHand hand, BlockHitResult hit) {
        if (stack.getItem() instanceof SettingsCopierItem) {
            // Skip the pipe's own click handling so the copier's useOn copies (or, sneaking, pastes) instead.
            return InteractionResult.PASS;
        }
        if (stack.is(ModTags.WRENCHES)) {
            // Step 65 (zerobit): sneak + right-click changes a side, like most pipe mods. Sneak-clicks reach this method
            // through DaisychainEvents.onRightClickBlock. Step 66: a plain right-click with a wrench opens the settings,
            // the same as an empty hand.
            if (!player.isSecondaryUseActive()) {
                if (hand != InteractionHand.MAIN_HAND) {
                    return InteractionResult.TRY_WITH_EMPTY_HAND;
                }
                openScreen(state, level, pos, player, hit);
                return InteractionResult.SUCCESS;
            }
            if (level instanceof ServerLevel serverLevel && mayEditHere(serverLevel, pos, player)) { // review R12
                cycleSide(serverLevel, pos, state, targetedSide(state, pos, hit), player);
            }
            return InteractionResult.SUCCESS;
        }
        // Step 93 (zerobit): sneak + right-click an energy pipe with a higher-tier energy pipe swaps it in place, keeping
        // its arms and settings. Sneak-clicks reach this method through DaisychainEvents.onRightClickBlock.
        // Step 95: not when the click is on a pull cap (sneak-clicking a pull cap with a pipe places it there).
        if (hand == InteractionHand.MAIN_HAND && player.isSecondaryUseActive() && EnergyPipeBlock.canSwap(state, stack)
                && !isPullCapHit(state, pos, hit)) {
            if (level instanceof ServerLevel serverLevel && mayEditHere(serverLevel, pos, player)) {
                EnergyPipeBlock.swapInPlace(serverLevel, pos, state, player, stack);
            }
            return InteractionResult.SUCCESS;
        }
        // Step 125 (facades): right-click with a facade covers the pipe, or swaps the cover (the old one comes back).
        // Step 130: sneak + right-click covers the linked pipes of the same type (FacadeMassApply). Sneak-clicks reach
        // this method through DaisychainEvents.onRightClickBlock.
        if (stack.getItem() instanceof FacadeItem && hand == InteractionHand.MAIN_HAND) {
            if (level instanceof ServerLevel serverLevel) {
                if (player.isSecondaryUseActive()) {
                    if (mayChange(serverLevel, pos, player)) { // FacadeMassApply asks claims itself, for every pipe
                        FacadeMassApply.apply(serverLevel, pos, player, stack);
                    }
                } else if (mayEditHere(serverLevel, pos, player)) {
                    applyFacade(serverLevel, pos, player, stack);
                }
            }
            return InteractionResult.SUCCESS;
        }
        if (stack.getItem() instanceof UpgradeItem upgrade && hand == InteractionHand.MAIN_HAND) {
            if (kind().isRedstone()) {
                return InteractionResult.SUCCESS; // step 161: redstone pipes take no upgrades
            }
            if (level instanceof ServerLevel serverLevel && mayEditHere(serverLevel, pos, player)) { // review R12
                installUpgrade(serverLevel, pos, state, targetedSide(state, pos, hit), player, stack, upgrade);
            }
            return InteractionResult.SUCCESS;
        }
        // Sneak + right-click with both hands empty pops the upgrade out of the side you clicked.
        // (With anything in either hand, vanilla skips the block when sneaking, so this only fires empty-handed.)
        if (stack.isEmpty() && hand == InteractionHand.MAIN_HAND && player.isSecondaryUseActive()) {
            PipeDataBlockEntity data = getData(level, pos, state);
            if (data != null && data.hasCover()) {
                // Step 125: a cover comes off first (into the hand), wherever the pipe is clicked; an upgrade under
                // it comes out on the next click.
                if (level instanceof ServerLevel serverLevel && mayEditHere(serverLevel, pos, player)) {
                    removeCover(serverLevel, pos, player);
                }
                return InteractionResult.SUCCESS;
            }
            Direction side = targetedSide(state, pos, hit);
            if (data != null && data.upgradeLevel(side) > 0) {
                if (level instanceof ServerLevel serverLevel && mayEditHere(serverLevel, pos, player)) { // review R12
                    removeUpgrade(serverLevel, pos, side, player);
                }
                return InteractionResult.SUCCESS;
            }
        }
        if (kind().isRedstone()) {
            // Step 161: no settings screens, so any other item does its own thing (redstone dust, a lever, a block
            // placed against the pipe).
            return InteractionResult.TRY_WITH_EMPTY_HAND;
        }
        // Step 95 (zerobit): a plain right-click on a pull cap opens that side's settings, even holding a pipe, so a pull
        // side is never lost to a misclick. Sneak + right-click places the pipe there, like any other block.
        if (hand == InteractionHand.MAIN_HAND && !player.isSecondaryUseActive() && isPullCapHit(state, pos, hit)) {
            openScreen(state, level, pos, player, hit);
            return InteractionResult.SUCCESS;
        }
        // Pipes are placed against pipes as normal, so building lines stays quick.
        // (Sneak + right-click always skips this method in vanilla, so sneaking places any block.)
        if (hand != InteractionHand.MAIN_HAND
                || (stack.getItem() instanceof BlockItem blockItem && blockItem.getBlock() instanceof BasePipeBlock)) {
            return InteractionResult.TRY_WITH_EMPTY_HAND;
        }
        // Empty hand or any other item (including other blocks): open the settings.
        openScreen(state, level, pos, player, hit);
        return InteractionResult.SUCCESS;
    }

    /** Fallback for when the main hand holds nothing (normally useItemOn already handled it). */
    @Override
    protected InteractionResult useWithoutItem(BlockState state, Level level, BlockPos pos, Player player, BlockHitResult hit) {
        if (!player.getMainHandItem().isEmpty() || !isResourcePipe(state)) { // step 161: redstone pipes: no screens
            return InteractionResult.PASS;
        }
        openScreen(state, level, pos, player, hit);
        return InteractionResult.SUCCESS;
    }

    /**
     * zerobit's layout (step 25): clicking the arm of a pull or insert side opens that side's settings (a server-side
     * menu, because it has real slots). Clicking the pipe's center, or an arm that joins another pipe, opens the
     * "Pipe sides" screen (client only), which shows and changes all six sides. Both screens have tabs to switch.
     * Client and server make the same choice from the same synced state, so only one screen opens.
     */
    private static void openScreen(BlockState state, Level level, BlockPos pos, Player player, BlockHitResult hit) {
        if (!isResourcePipe(state)) {
            return; // step 161: a redstone pipe has no settings screens (the wrench sets its sides)
        }
        if (player instanceof ServerPlayer clicker && level instanceof ServerLevel serverLevel) {
            // Step P67: a claim can let a player click (interact) but not change (build) here. Every edit from the
            // screens is checked for build rights, so say so now and open nothing, rather than a screen whose
            // edits all do nothing. (The client-only "Pipe sides" screen may still show; it can't change anything.)
            if (!mayEditHere(serverLevel, pos, clicker)) {
                return;
            }
            // Review R3: the server ran this click (no claim mod or spawn protection stopped it), so the packets of
            // the screens it opens are accepted for this pipe (net/PipeAccess).
            PipeAccess.grant(clicker, pos);
        }
        Direction side = targetedSide(state, pos, hit);
        boolean sideSettings = !isCoreHit(state, pos, hit.getLocation())
                && (isPullSide(level, pos, state, side) || isInsertSide(level, pos, state, side));
        if (sideSettings) {
            if (player instanceof ServerPlayer serverPlayer && level instanceof ServerLevel serverLevel) {
                PullSideMenu.openSettings(serverPlayer, serverLevel, pos, side);
            }
        } else if (level.isClientSide()) {
            com.daisychain.client.ClientAccess.openPipeSidesScreen(pos);
        }
    }

    /** True if the click landed on the pipe's center (core) rather than on one of its arms. */
    public static boolean isCoreHit(BlockState state, BlockPos pos, Vec3 clickLocation) {
        Vec3 local = clickLocation.subtract(pos.getX(), pos.getY(), pos.getZ());
        return !onCoverSurface(state, local) && hitSide(state, local) == null;
    }

    /**
     * Step 127 (facades step 3): the click landed on the outside of a covered pipe (its full-block face), so the face
     * clicked is the side meant. With a wrench in hand the outline is the pipe's own shape again: those clicks are inside
     * the block, or on an arm's end, which is the same side as the face.
     */
    private static boolean onCoverSurface(BlockState state, Vec3 local) {
        if (!(state.getBlock() instanceof BasePipeBlock) || state.getValue(COVER) == CoverShape.NONE) {
            return false;
        }
        double eps = 1.0E-4;
        return local.x < eps || local.x > 1.0 - eps || local.y < eps || local.y > 1.0 - eps
                || local.z < eps || local.z > 1.0 - eps;
    }

    @Override
    protected void neighborChanged(BlockState state, Level level, BlockPos pos, Block neighborBlock,
                                   @Nullable Orientation orientation, boolean movedByPiston) {
        super.neighborChanged(state, level, pos, neighborBlock, orientation, movedByPiston);
        // Step 111: a block entity next to us said it changed (Mekanism does this on 1.20.1 when a side's config changes;
        // other mods too). Its block state may be the same, so updateShape never runs: re-check the arms next tick.
        // 26.1 port: the changed neighbor's position isn't passed any more, so any neighbor with a block entity counts
        // (six block reads; the tick is scheduled at most once). Step P39: only when the block that sent the update has
        // a block entity (vanilla passes the sender's block), as 1.21.1 checked the changed neighbor; redstone dust, a
        // growing crop or a cauldron beside a pipe that touches a chest no longer schedule a re-check.
        if (level instanceof ServerLevel serverLevel && neighborBlock instanceof EntityBlock
                && !(neighborBlock instanceof BasePipeBlock)) {
            for (Direction direction : Direction.values()) {
                BlockState neighborState = level.getBlockState(pos.relative(direction));
                if (neighborState.hasBlockEntity() && !(neighborState.getBlock() instanceof BasePipeBlock)) {
                    serverLevel.scheduleTick(pos, this, 1);
                    break;
                }
            }
        }
        // Only pipes with settings can have pull sides or redstone-controlled pull sides.
        if (level instanceof ServerLevel serverLevel && state.getValue(HAS_DATA)) {
            NetworkManager manager = NetworkManager.getExisting(serverLevel);
            if (manager != null) {
                manager.onRedstoneMaybeChanged(pos);
                manager.onNeighborChanged(pos); // a pull side asleep with nothing next to it may have something now
            }
        }
    }

    /** Which side of the pipe the player clicked: an arm if they hit one, otherwise the core face. */
    public static Direction targetedSide(BlockState state, BlockPos pos, BlockHitResult hit) {
        return targetedSide(state, pos, hit.getLocation(), hit.getDirection());
    }

    /** Same, from the clicked point and face (used by items, whose click context has these). */
    public static Direction targetedSide(BlockState state, BlockPos pos, Vec3 clickLocation, Direction clickedFace) {
        Vec3 local = clickLocation.subtract(pos.getX(), pos.getY(), pos.getZ());
        if (onCoverSurface(state, local)) {
            return clickedFace; // step 127: a covered pipe's face is its side
        }
        Direction side = hitSide(state, local);
        return side != null ? side : clickedFace;
    }

    /**
     * Step 42b: which side's arm (or pull cap, or ghost arm) the point is on, or null for the middle part (the core).
     * Uses the drawn shape: a side's part starts where the core ends (5 px from the edge; step 55: the core is the same
     * 6 px everywhere) and is as wide as its arm (6 px) or its pull cap (8 px).
     */
    @Nullable
    private static Direction hitSide(BlockState state, Vec3 local) {
        double x = local.x * 16.0;
        double y = local.y * 16.0;
        double z = local.z * 16.0;
        int pulls = state.getBlock() instanceof BasePipeBlock ? pullMask(state) : 0;
        double inner = 5.0;
        double eps = 1.0E-3;
        for (Direction direction : Direction.values()) {
            int i = direction.get3DDataValue();
            boolean pull = (pulls & (1 << i)) != 0;
            double crossMin = (pull ? 4.0 : 5.0) - eps;
            double crossMax = (pull ? 12.0 : 11.0) + eps;
            double along;
            double a;
            double b;
            switch (direction.getAxis()) {
                case X -> {
                    along = x;
                    a = y;
                    b = z;
                }
                case Y -> {
                    along = y;
                    a = x;
                    b = z;
                }
                default -> {
                    along = z;
                    a = x;
                    b = y;
                }
            }
            double depth = direction.getAxisDirection() == Direction.AxisDirection.NEGATIVE ? along : 16.0 - along;
            if (depth < inner - eps && a >= crossMin && a <= crossMax && b >= crossMin && b <= crossMax) {
                return direction;
            }
        }
        return null;
    }

    /** Side modes (also sent by SetSideModePayload, step 48). Normal reads as Insert next to a block, Link next to a pipe. */
    public static final int MODE_NORMAL = 0;
    public static final int MODE_PULL = 1;
    public static final int MODE_DISCONNECTED = 2;
    /** Step 163: a redstone pipe's output toward a block it doesn't connect to on its own. Never sent by a screen. */
    static final int MODE_OUTPUT = 3;
    private static final String[] MODE_KEYS = {"normal", "pull", "disconnected", "output"};
    /**
     * Sides facing a block. Step 41 (zerobit): Pull sits in the middle, so the first click from Insert or from Off is
     * Pull, and the click after that goes on to the other end: off -> pull -> insert -> pull -> off ... (see
     * nextInventoryMode).
     */
    private static final int[] INVENTORY_MODES = {MODE_NORMAL, MODE_PULL, MODE_DISCONNECTED};
    /** Nothing next to the side: normal and off look the same (a ghost arm), so it's just ghost <-> pull. */
    private static final int[] EMPTY_MODES = {MODE_NORMAL, MODE_PULL};
    private static final int[] PIPE_MODES = {MODE_NORMAL, MODE_DISCONNECTED};
    /** Step 163: a redstone pipe next to a plain block: nothing -> output -> input -> nothing. */
    private static final int[] REDSTONE_BLOCK_MODES = {MODE_NORMAL, MODE_OUTPUT, MODE_PULL};

    /** True if this side has numbered channels that can be opened even when no container sits next to it. */
    public static boolean hasEditableChannels(Level level, BlockPos pos, BlockState state, Direction side) {
        if (!(state.getBlock() instanceof BasePipeBlock pipe)) {
            return false;
        }
        PipeDataBlockEntity data = getData(level, pos, state);
        if (data == null || data.channels(side) == null || data.isDisconnected(side)) {
            return false;
        }
        BlockPos neighborPos = pos.relative(side);
        return level.isLoaded(neighborPos) && !pipe.linksWith(level.getBlockState(neighborPos));
    }

    /**
     * Step 48: which modes a side may be set to, as bits (1 << MODE_...): next to a pipe of this type, normal (link) or
     * disconnected; next to a block this pipe connects to, normal (insert), pull or disconnected; otherwise (air or a
     * block it can't use) normal or pull. 0 when the neighbor isn't loaded, and on a side with numbered channels (they
     * decide what it does; one that is off can be switched on again). Used by the server to check a request and by
     * the Pipe sides screen to grey out the other keys (client side it asks the client level, same rule).
     */
    public int allowedModes(Level level, BlockPos pos, Direction side) {
        BlockPos neighborPos = pos.relative(side);
        if (!level.isLoaded(neighborPos)) {
            return 0;
        }
        BlockState neighborState = level.getBlockState(neighborPos);
        if (linksWith(neighborState)) {
            return (1 << MODE_NORMAL) | (1 << MODE_DISCONNECTED);
        }
        PipeDataBlockEntity data = getData(level, pos, level.getBlockState(pos));
        if (data != null && data.channels(side) != null) {
            return data.isDisconnected(side) ? 1 << MODE_NORMAL : 0;
        }
        boolean inventory = connectsNow(level, neighborPos, neighborState, side);
        return inventory ? (1 << MODE_NORMAL) | (1 << MODE_PULL) | (1 << MODE_DISCONNECTED)
                : (1 << MODE_NORMAL) | (1 << MODE_PULL);
    }

    /** Step 48: a mode key on the Pipe sides screen (already validated as a request). Only allowed modes apply. */
    public void setSideModeFromScreen(ServerLevel level, BlockPos pos, Direction side, Player player, int mode) {
        BlockState state = level.getBlockState(pos);
        if (state.getBlock() == this && (allowedModes(level, pos, side) & (1 << mode)) != 0) {
            setSideMode(level, pos, state, side, player, mode, false);
        }
    }

    /** Steps a side to its next mode. Inventories: see nextInventoryMode. Pipes: normal <-> disconnected. */
    private void cycleSide(ServerLevel level, BlockPos pos, BlockState state, Direction side, Player player) {
        BlockPos neighborPos = pos.relative(side);
        if (!level.isLoaded(neighborPos)) {
            return;
        }
        BlockState neighborState = level.getBlockState(neighborPos);
        boolean neighborIsPipe = linksWith(neighborState);
        boolean neighborIsInventory = !neighborIsPipe && connectsNow(level, neighborPos, neighborState, side);

        PipeDataBlockEntity data = getData(level,pos,state);
        if (!neighborIsPipe && data != null && data.channels(side) != null) {
            if (data.isDisconnected(side)) { // switched off while a pipe stood here
                setSideMode(level, pos, state, side, player, MODE_NORMAL, false);
                return;
            }
            data.channels(side).togglePause();
            player.sendOverlayMessage(Component.translatable(data.channels(side) == null || !data.channels(side).paused()
                    ? "message.daisychain.channels_resumed" : "message.daisychain.channels_paused"));
            return;
        }
        int bit = 1 << side.get3DDataValue();
        int current = (disconnectMask(level, pos, state) & bit) != 0 ? MODE_DISCONNECTED
                : (extractMask(level, pos, state) & bit) != 0 ? MODE_PULL
                : (outputMask(level, pos) & bit) != 0 ? MODE_OUTPUT : MODE_NORMAL;

        // Step 34 (zerobit): any side that doesn't face a pipe of the same type can be made a pull side, even with
        // nothing there yet. Pipe-to-pipe sides only switch between normal and disconnected.
        int[] modes = neighborIsPipe ? PIPE_MODES : neighborIsInventory ? INVENTORY_MODES
                : kind().isRedstone() && !neighborState.isAir() ? REDSTONE_BLOCK_MODES : EMPTY_MODES;
        int index = 0;
        for (int i = 0; i < modes.length; i++) {
            if (modes[i] == current) {
                index = i;
            }
        }
        // An empty side marked off counts as "ghost" (normal): the next click makes it Pull; leaving Pull makes it
        // normal again, so a block placed there later connects as insert (zerobit's choice).
        int target = modes == INVENTORY_MODES ? nextInventoryMode(level, pos, state, side, current)
                : modes[(index + 1) % modes.length];
        setSideMode(level, pos, state, side, player, target, true);
    }

    /**
     * Sets one side to a mode: the shared part of a wrench click / cycle and the Pipe sides screen's mode keys (step 48).
     * Hands back a pull side's upgrade when it stops pulling, keeps a neighbor pipe's matching side in step, and
     * (announce) says the new mode in the action bar.
     */
    protected void setSideMode(ServerLevel level, BlockPos pos, BlockState state, Direction side, @Nullable Player player, int target,
                               boolean announce) {
        boolean was = changingSideMode;
        changingSideMode = true; // step 163: arms this changes are the player's choice, not a new connection
        try {
            setSideModeInner(level, pos, state, side, player, target, announce);
        } finally {
            changingSideMode = was;
        }
    }

    /** Step 163: true while a side's mode is being set (wrench, screen, a redstone source side becoming an input). */
    protected static boolean changingSideMode;

    private void setSideModeInner(ServerLevel level, BlockPos pos, BlockState state, Direction side, @Nullable Player player, int target,
                             boolean announce) {
        PipeDataBlockEntity settings = getData(level,pos,state);
        if (settings != null && settings.channels(side) != null && level.isLoaded(pos.relative(side))
                && !linksWith(level.getBlockState(pos.relative(side)))) {
            // Its numbered channels decide what the side does. The one thing left to change here: the link that was
            // switched off while a pipe stood next to it, or the side would stay dead with no way to reach its settings.
            if (settings.isDisconnected(side) && target != MODE_DISCONNECTED) {
                settings.setMasks(settings.extractMask(), settings.disconnectMask() & ~(1 << side.get3DDataValue()));
                settings.channelsChanged(side);
            }
            return;
        }
        BlockPos neighborPos = pos.relative(side);
        if (!level.isLoaded(neighborPos)) {
            return;
        }
        BlockState neighborState = level.getBlockState(neighborPos);
        boolean neighborIsPipe = linksWith(neighborState);
        if (neighborIsPipe && player != null && !ClaimCheck.mayChange(level, neighborPos, player)) {
            ClaimCheck.tellRefused(player);
            return; // a mirrored link edit must be allowed at both ends before either end changes
        }
        boolean neighborIsInventory = !neighborIsPipe && connectsNow(level, neighborPos, neighborState, side);

        int extract = extractMask(level, pos, state);
        int disconnect = disconnectMask(level, pos, state);
        int bit = 1 << side.get3DDataValue();
        int output = outputMask(level, pos);
        int current = (disconnect & bit) != 0 ? MODE_DISCONNECTED : (extract & bit) != 0 ? MODE_PULL
                : (output & bit) != 0 ? MODE_OUTPUT : MODE_NORMAL;
        if (current == target) {
            return;
        }
        if ((output & bit) != 0 || target == MODE_OUTPUT) {
            // Step 163: a redstone output toward a plain block is kept in the settings, which must exist first.
            ensureData(level, pos);
            PipeDataBlockEntity outputData = getData(level, pos, level.getBlockState(pos));
            if (outputData != null) {
                outputData.setOutputMask(target == MODE_OUTPUT ? output | bit : output & ~bit);
            }
        }

        extract &= ~bit;
        disconnect &= ~bit;
        if (target == MODE_PULL) {
            extract |= bit;
        } else if (target == MODE_DISCONNECTED) {
            disconnect |= bit;
        }
        if (neighborIsPipe) {
            setNeighborPipeDisconnected(level, neighborPos, neighborState, side.getOpposite(), target == MODE_DISCONNECTED);
        }
        // Step 67 (zerobit): a side that stops pulling keeps its upgrade "parked" (it does nothing until the side pulls
        // again) and keeps its pull settings, so switching back restores everything. Parked upgrades show in the insert
        // screen and the Pipe sides screen, and drop when the pipe breaks.

        applyConfig(level, pos, extract, disconnect);
        if (neighborIsInventory && target == MODE_PULL) {
            // Remember which end it came from, so the next click goes on to the other one (step 41).
            PipeDataBlockEntity pullData = getData(level, pos, level.getBlockState(pos));
            if (pullData != null) {
                pullData.setPullCameFromInsert(side, current == MODE_NORMAL);
            }
        }
        // The neighbor pipe may have been waiting on our settings; recompute it now that both are stored.
        if (neighborIsPipe) {
            BlockState updatedNeighbor = level.getBlockState(neighborPos);
            applyConfig(level, neighborPos, extractMask(level, neighborPos, updatedNeighbor),
                    disconnectMask(level, neighborPos, updatedNeighbor));
        }
        if (!announce || player == null) {
            return;
        }
        // "Normal" reads as Insert next to an inventory and Connected next to another pipe (zerobit, step 23a).
        String modeKey = MODE_KEYS[target];
        if (target == MODE_NORMAL && neighborIsInventory) {
            modeKey = "insert";
        } else if (target == MODE_NORMAL && neighborIsPipe) {
            modeKey = "connected";
        }
        if (kind().isRedstone()) { // step 161: a redstone pipe's pull side reads a signal, its insert side sends it
            modeKey = modeKey.equals("pull") ? "input" : modeKey.equals("insert") ? "output" : modeKey;
        }
        player.sendOverlayMessage(Component.translatable("message.daisychain.side_mode",
                Component.translatable("message.daisychain.direction." + side.getSerializedName()),
                Component.translatable("message.daisychain.mode." + modeKey)));
    }

    /**
     * Step 41: insert -> pull and off -> pull; from pull, on to the end it didn't come from. A pull side set some other
     * way (nothing remembered) goes back to insert.
     */
    private static int nextInventoryMode(ServerLevel level, BlockPos pos, BlockState state, Direction side, int current) {
        if (current != MODE_PULL) {
            return MODE_PULL;
        }
        PipeDataBlockEntity data = getData(level, pos, state);
        return data != null && data.pullCameFromInsert(side) ? MODE_DISCONNECTED : MODE_NORMAL;
    }

    private void setNeighborPipeDisconnected(ServerLevel level, BlockPos neighborPos, BlockState neighborState,
                                             Direction sideTowardUs, boolean disconnected) {
        int extract = extractMask(level, neighborPos, neighborState);
        int disconnect = disconnectMask(level, neighborPos, neighborState);
        int bit = 1 << sideTowardUs.get3DDataValue();
        disconnect = disconnected ? (disconnect | bit) : (disconnect & ~bit);
        storeMasks(level, neighborPos, extract, disconnect);
    }

    /** Saves the masks into the block entity, creating it first if needed. Does not recompute the arms. */
    private void storeMasks(ServerLevel level, BlockPos pos, int extract, int disconnect) {
        BlockState state = level.getBlockState(pos);
        if (!(state.getBlock() instanceof BasePipeBlock)) {
            return;
        }
        boolean needsData = (extract | disconnect) != 0 || hasStoredSettings(level, pos, state);
        if (needsData && !state.getValue(HAS_DATA)) {
            // Only adds the block entity; the arms are recomputed afterwards by applyConfig.
            level.setBlock(pos, state.setValue(HAS_DATA, true), Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
        }
        if (level.getBlockEntity(pos) instanceof PipeDataBlockEntity data) {
            data.setMasks(extract, disconnect);
        }
    }

    /** Server: works the arms out again from the current masks, and whether the pipe still needs its block entity. */
    public static void refreshArms(ServerLevel level, BlockPos pos) {
        BlockState state = level.getBlockState(pos);
        if (state.getBlock() instanceof BasePipeBlock pipe) {
            pipe.applyConfig(level, pos, extractMask(level, pos, state), disconnectMask(level, pos, state));
        }
    }

    /** Saves the masks and updates the pipe's arms to match. */
    private void applyConfig(ServerLevel level, BlockPos pos, int extract, int disconnect) {
        storeMasks(level, pos, extract, disconnect);
        BlockState state = level.getBlockState(pos);
        if (!(state.getBlock() instanceof BasePipeBlock)) {
            return;
        }
        extract = extractMask(level, pos, state); // what was really stored: numbered channels decide for their own side
        // Installed upgrades and insert settings also keep the block entity alive, so they're never lost.
        boolean needsData = (extract | disconnect) != 0 || hasStoredSettings(level, pos, state);
        BlockState newState = computeAllSides(level, pos, state.setValue(HAS_DATA, needsData), extract, disconnect);
        if (newState != state) {
            level.setBlock(pos, newState, Block.UPDATE_ALL);
        } else {
            // Arms unchanged, but clients still need the new settings.
            level.sendBlockUpdated(pos, state, state, Block.UPDATE_CLIENTS);
        }
    }

    // ---------------------------------------------------------------- lifecycle

    @Override
    public void onPlace(BlockState state, Level level, BlockPos pos, BlockState oldState, boolean movedByPiston) {
        super.onPlace(state, level, pos, oldState, movedByPiston);
        // Called for new pipes and for arm/settings changes on existing pipes.
        if (level instanceof ServerLevel && oldState != state && oldState.is(this) && oldState.getValue(HAS_DATA)
                && !state.getValue(HAS_DATA)) {
            dataFlagCleared(oldState, level, pos);
        }
        if (level instanceof ServerLevel serverLevel && oldState != state) {
            if (oldState.is(this) && signalOnlyChange(oldState, state)) {
                return; // step 162: a redstone pipe switched on / off; its arms and settings are the same
            }
            if (oldState.is(this)
                    && oldState.setValue(HAS_DATA, state.getValue(HAS_DATA)).setValue(COVER, state.getValue(COVER)) == state) {
                // Review R13: only the "has settings" flag changed (a settings screen was opened, or closed unused).
                // The arms and what the pipe offers are the same, so the network isn't rebuilt. Insert settings
                // update their destinations in place (step 117, NetworkManager.onInsertSettingsChanged).
                // Step 127: the same for a cover going on or off; a cover never changes what the pipe connects to.
                if (oldState.getValue(HAS_DATA) != state.getValue(HAS_DATA)) {
                    NetworkManager.get(serverLevel).onPipeDataFlagChanged(pos);
                }
                return;
            }
            NetworkManager manager = NetworkManager.get(serverLevel);
            manager.onPipeChanged(pos);
            NetworkManager.Placement placement = manager.takePlacement(pos);
            if (placement != null) {
                claimSpotFromNeighbors(serverLevel, pos, true, placement.player()); // step 118: the place event has passed
            } else if (!(oldState.getBlock() instanceof BasePipeBlock) && !swappingTier) {
                // Step 124: a new pipe put here without a player (/setblock, /fill, a building tool or schematic). No
                // place event can undo it, so neighbors that pulled from this spot stop and their upgrades pop out,
                // as for a player's placement. Their "Off" marks toward it stay: a pasted build keeps its Off links.
                // Tier swaps (old block is a pipe) never get here.
                claimSpotFromNeighbors(serverLevel, pos, false, null);
            }
            // Step 109: a side may have become or stopped being a pull side, which decides whether that side offers an
            // energy input; blocks that cached it ask again.
            serverLevel.invalidateCapabilities(pos);
            // Step 101: a pipe put here by something else (a building tool's paste, a schematic) can say "pull side" in
            // its block state with no pull settings stored. Check again in 2 ticks (our own code stores the settings by
            // then, e.g. a tier swap) and, if it still doesn't match, work the arms out from what is stored.
            // Step 127: the same for a pasted pipe whose block state says "covered": the cover state is set from the
            // stored cover (none if nothing is stored).
            if (!oldState.is(state.getBlock())
                    && (armsDisagreeWithSettings(serverLevel, pos, state) || state.getValue(COVER) != CoverShape.NONE)) {
                serverLevel.scheduleTick(pos, this, 2);
            }
            noteNewSides(serverLevel, pos, state, oldState);
        }
    }

    /**
     * Steps 163 / 169: sides that just connected to a block (a new pipe's sides, or a side that had no arm) are noted for
     * the next tick, which makes them pull sides if startsAsPull says so (a lever for a redstone pipe, a generator for an
     * energy pipe). Never a side the player set (changingSideMode), a pipe that replaced another pipe (tier swap), or a
     * new pipe pasted with its own settings.
     */
    private void noteNewSides(ServerLevel level, BlockPos pos, BlockState state, BlockState oldState) {
        if (!checksNewSides() || changingSideMode) {
            return;
        }
        boolean fresh = !(oldState.getBlock() instanceof BasePipeBlock);
        if (fresh ? state.getValue(HAS_DATA) : !oldState.is(this)) {
            return;
        }
        boolean any = false;
        for (Direction direction : DIRECTIONS) {
            if (state.getValue(propertyFor(direction)) == SideState.CONNECTED
                    && (fresh || oldState.getValue(propertyFor(direction)) == SideState.NONE)
                    && !(level.getBlockState(pos.relative(direction)).getBlock() instanceof BasePipeBlock)) {
                NewSides.note(level, pos, direction);
                any = true;
            }
        }
        if (any) {
            level.scheduleTick(pos, this, 1);
        }
    }

    /** Steps 163 / 169: true for pipes whose new sides may start as pull sides (redstone and energy pipes). */
    protected boolean checksNewSides() {
        return false;
    }

    /**
     * Steps 163 / 169: true if this side, which just connected to the block next to it, should start as a pull side.
     * Asked one tick after it connected (so a block entity's side settings have arrived).
     */
    protected boolean startsAsPull(ServerLevel level, BlockPos pos, Direction side, BlockState neighborState) {
        return false;
    }

    /** Steps 163 / 169: makes the noted new sides pull sides where startsAsPull says so. */
    private void applyNewSides(ServerLevel level, BlockPos pos) {
        int sides = NewSides.take(level, pos);
        if (sides == 0) {
            return;
        }
        for (Direction direction : DIRECTIONS) {
            BlockState now = level.getBlockState(pos);
            if ((sides & (1 << direction.get3DDataValue())) == 0 || !now.is(this)
                    || now.getValue(propertyFor(direction)) != SideState.CONNECTED) {
                continue;
            }
            BlockState neighbor = Loaded.stateIfLoaded(level, pos.relative(direction));
            if (neighbor != null && !(neighbor.getBlock() instanceof BasePipeBlock)
                    && startsAsPull(level, pos, direction, neighbor)) {
                setSideMode(level, pos, now, direction, null, MODE_PULL, false);
            }
        }
    }

    /** Step 101: a side drawn as a pull side that isn't one in the stored settings. */
    private static boolean armsDisagreeWithSettings(ServerLevel level, BlockPos pos, BlockState state) {
        int extract = extractMask(level, pos, state);
        for (Direction direction : DIRECTIONS) {
            if (state.getValue(propertyFor(direction)) == SideState.EXTRACT && !hasBit(extract, direction)) {
                return true;
            }
        }
        return false;
    }

    /**
     * A scheduled re-check (pipes never tick on their own). Scheduled by onPlace for a pasted pipe whose arms disagree
     * with its settings (step 101), and since step 111 when a block entity next to the pipe may offer something
     * different now: the pipe is new next to it, its capabilities changed (NeighborWatch), it sent a neighbor update,
     * or its chunk loaded.
     */
    @Override
    protected void tick(BlockState state, ServerLevel level, BlockPos pos, RandomSource random) {
        tickArms(state, level, pos);
        applyNewSides(level, pos); // steps 163 / 169
    }

    private void tickArms(BlockState state, ServerLevel level, BlockPos pos) {
        if (syncCoverState(level, pos)) { // step 127: also scheduled when a chunk loads with a cover state out of date
            state = level.getBlockState(pos);
            if (!(state.getBlock() instanceof BasePipeBlock)) {
                return;
            }
        }
        NetworkManager manager = NetworkManager.get(level);
        for (Direction direction : DIRECTIONS) {
            BlockPos neighborPos = pos.relative(direction);
            // Review R4: never waits for a neighbor chunk that is still loading (see network/Loaded).
            BlockState neighborState = Loaded.stateIfLoaded(level, neighborPos);
            if (neighborState != null && neighborState.hasBlockEntity()
                    && !(neighborState.getBlock() instanceof BasePipeBlock)) {
                manager.watch(neighborPos);
            }
        }
        if (armsDisagreeWithSettings(level, pos, state)) {
            refreshArms(level, pos);
            return;
        }
        // Same rules as updateShape, side by side. A side next to an unloaded chunk keeps what it had (a link to a pipe
        // in a chunk that isn't loaded must not be dropped).
        int extract = extractMask(level, pos, state);
        int disconnect = disconnectMask(level, pos, state);
        BlockState newState = state;
        for (Direction direction : DIRECTIONS) {
            BlockPos neighborPos = pos.relative(direction);
            // Review R4: never waits for a neighbor chunk that is still loading (see network/Loaded).
            BlockState neighborState = Loaded.stateIfLoaded(level, neighborPos);
            if (neighborState == null) {
                continue;
            }
            SideState side = computeSide(level, direction, neighborPos, neighborState, extract, disconnect);
            if (side != null) {
                newState = newState.setValue(propertyFor(direction), side);
            }
        }
        if (newState != state) {
            level.setBlock(pos, newState, Block.UPDATE_ALL);
        }
    }

    @Override
    public void setPlacedBy(Level level, BlockPos pos, BlockState state, @Nullable LivingEntity placer, ItemStack stack) {
        super.setPlacedBy(level, pos, state, placer, stack);
        if (!(level instanceof ServerLevel serverLevel)) {
            return;
        }
        Player player = placer instanceof Player actor ? actor : null;
        if (serverLevel.captureBlockSnapshots) {
            // Step 118 (review R12): a player's placement, and the place event can still cancel it (claims, spawn
            // protection). The loader holds onPlace back until the event has passed, so the neighbors are changed
            // there (onPlace -> NetworkManager.takePlacement), never for a placement that gets undone.
            NetworkManager.get(serverLevel).markPlacement(pos, player);
            return;
        }
        // No cancellable event around this placement (onPlace has already run): change the neighbors now.
        claimSpotFromNeighbors(serverLevel, pos, true, player);
    }

    /** Only probe claims when joining would actually change stored settings or drop an upgrade. */
    private boolean mayJoin(ServerLevel level, BlockPos pos, BlockState state, Direction side, Player player) {
        if (!linksWith(state)) {
            return true;
        }
        PipeDataBlockEntity data = getData(level, pos, state);
        boolean changes = hasBit(extractMask(level, pos, state) | disconnectMask(level, pos, state), side)
                || (data != null && data.upgradeLevel(side) > 0);
        return !changes || ClaimCheck.mayChange(level, pos, player);
    }

    /**
     * A freshly placed pipe takes over its spot: neighbor pipes that pulled from it stop (their upgrade pops out),
     * parked upgrades on sides that now join it pop out, and (byPlayer only) old "disconnected" marks toward it are
     * forgotten. byPlayer: a player's or item's placement (setPlacedBy). Otherwise (step 124) a pipe put there by other
     * code (/setblock, building tools, schematics); tier swaps never call this.
     */
    private void claimSpotFromNeighbors(ServerLevel level, BlockPos pos, boolean byPlayer, @Nullable Player player) {
        for (Direction direction : DIRECTIONS) {
            BlockPos neighborPos = pos.relative(direction);
            if (!level.isLoaded(neighborPos)) {
                continue;
            }
            BlockState neighborState = level.getBlockState(neighborPos);
            if (player != null && !mayJoin(level, neighborPos, neighborState, direction.getOpposite(), player)) {
                continue; // recheck after the loader's placement event, including any permission changes
            }
            if (linksWith(neighborState)
                    && hasBit(extractMask(level, neighborPos, neighborState), direction.getOpposite())) {
                // The neighbor pulled from this spot. Pipes connect instead of pulling from each other, so its pull
                // mark goes; its filter and amounts stay stored, and its upgrade pops out so it's never hidden.
                dropPullTowardNewPipe(level, neighborPos, neighborState, direction.getOpposite());
                neighborState = level.getBlockState(neighborPos);
            }
            if (linksWith(neighborState)) {
                // Step 67: a parked upgrade on a side that now joins another pipe could never work again: pop it out.
                popParkedUpgrade(level, neighborPos, neighborState, direction.getOpposite());
                neighborState = level.getBlockState(neighborPos);
            }
            if (byPlayer && linksWith(neighborState)
                    && hasBit(disconnectMask(level, neighborPos, neighborState), direction.getOpposite())) {
                setNeighborPipeDisconnected(level, neighborPos, neighborState, direction.getOpposite(), false);
                BlockState updated = level.getBlockState(neighborPos);
                applyConfig(level, neighborPos, extractMask(level, neighborPos, updated),
                        disconnectMask(level, neighborPos, updated));
            }
        }
    }

    /** Step 67: drops a parked (not pulling) upgrade on that side as an item at the pipe. */
    private static void popParkedUpgrade(ServerLevel level, BlockPos pipePos, BlockState pipeState, Direction side) {
        PipeDataBlockEntity data = getData(level, pipePos, pipeState);
        if (data == null || hasBit(extractMask(level, pipePos, pipeState), side)) {
            return;
        }
        UpgradeItem item = ModItems.upgradeFor(data.upgradeLevel(side));
        if (item != null) {
            data.setUpgradeLevel(side, 0);
            dropAt(level, pipePos, new ItemStack(item)); // review R2
        }
    }

    /** A same-type pipe was placed where this pipe's pull side pointed: clear the pull mark, pop the upgrade. */
    private void dropPullTowardNewPipe(ServerLevel level, BlockPos pipePos, BlockState pipeState, Direction side) {
        PipeDataBlockEntity data = getData(level, pipePos, pipeState);
        if (data == null) {
            return;
        }
        int upgrade = data.upgradeLevel(side);
        if (upgrade > 0) {
            data.setUpgradeLevel(side, 0);
            UpgradeItem item = ModItems.upgradeFor(upgrade);
            if (item != null) {
                dropAt(level, pipePos, new ItemStack(item)); // review R2
            }
        }
        BlockState updated = level.getBlockState(pipePos);
        applyConfig(level, pipePos, extractMask(level, pipePos, updated) & ~(1 << side.get3DDataValue()),
                disconnectMask(level, pipePos, updated));
    }

    /**
     * 26.1 port: replaces 1.21.1's onRemove for a pipe replaced by another block. Runs on the server after the block
     * changed whenever neighbors are updated: breaking, explosions, /setblock, /fill, /clone (not their "strict" mode,
     * which skips all side effects). Dropping upgrades and covers is in PipeDataBlockEntity.preRemoveSideEffects.
     */
    @Override
    protected void affectNeighborsAfterRemoval(BlockState state, ServerLevel level, BlockPos pos, boolean movedByPiston) {
        NetworkManager.get(level).onPipeChanged(pos);
        PipeAccess.invalidate(level, pos);
        NetworkManager.get(level).takePlacement(pos); // step 118: a cancelled placement is undone here
        super.affectNeighborsAfterRemoval(state, level, pos, movedByPiston);
    }

    /**
     * 26.1 port: broken, exploded or replaced (called from PipeDataBlockEntity.preRemoveSideEffects, server only):
     * drop any installed upgrades and the cover so they're never deleted. Not during a tier swap (step 93): the
     * settings, upgrades included, move to the new pipe there.
     */
    static void dropContentsOnRemoval(Level level, BlockPos pos, PipeDataBlockEntity data) {
        if (!swappingTier) {
            data.dropUpgrades(level, pos);
            data.dropCover(level, pos); // step 125: the facade drops exactly once, like the upgrades
        }
    }

    /**
     * 26.1 port: the other half of 1.21.1's onRemove. The same pipe with no settings left: drop the block entity so plain
     * pipes stay cheap (26.1 keeps a block entity when only the state changes). Step 192: the mod only clears HAS_DATA
     * once nothing is stored, but /setblock, /fill or a building tool can put the same pipe down without it: drop what
     * it held instead of deleting it with the block entity. Called from onPlace (server).
     */
    private static void dataFlagCleared(BlockState oldState, Level level, BlockPos pos) {
        if (!swappingTier) {
            PipeDataBlockEntity data = getData(level, pos, oldState);
            if (data != null) {
                data.dropUpgrades(level, pos);
                data.dropCover(level, pos);
                if (level instanceof ServerLevel serverLevel) {
                    forgetInsertSettings(serverLevel, pos, data);
                }
            }
        }
        level.removeBlockEntity(pos);
    }

    /**
     * The network keeps a copy of each destination's insert settings, and doesn't look at a pipe again when only its
     * settings went. Dropped with settings still in it, a pipe must be read again, or they would go on counting.
     */
    private static void forgetInsertSettings(ServerLevel level, BlockPos pos, PipeDataBlockEntity data) {
        if (data.hasInsertSettings() || data.hasChannels()) {
            NetworkManager.get(level).onPipeChanged(pos);
        }
    }

    /**
     * Step 95: the click landed on a drawn pull cap (a pull side's arm, not the pipe's middle). Uses only the block state,
     * so client and server always agree.
     */
    public static boolean isPullCapHit(BlockState state, BlockPos pos, BlockHitResult hit) {
        if (!(state.getBlock() instanceof BasePipeBlock) || isCoreHit(state, pos, hit.getLocation())) {
            return false;
        }
        return state.getValue(propertyFor(targetedSide(state, pos, hit))) == SideState.EXTRACT;
    }

    /** Step 93: true only while EnergyPipeBlock.swapInPlace replaces a pipe (server thread). */
    static boolean swappingTier;

    // ---------------------------------------------------------------- upgrades

    /** Right-click a pull side with an upgrade: installs it, swapping out (and giving back) any other tier. */
    private void installUpgrade(ServerLevel level, BlockPos pos, BlockState state, Direction side, Player player,
                                ItemStack stack, UpgradeItem upgrade) {
        if (this instanceof EnergyPipeBlock) {
            // Step 84: energy pipes get their speed from their tier (craft faster pipes), not from upgrades.
            player.sendOverlayMessage(Component.translatable("message.daisychain.upgrade_energy"));
            return;
        }
        if (state.getValue(propertyFor(side)) != SideState.EXTRACT) {
            player.sendOverlayMessage(Component.translatable("message.daisychain.upgrade_pull_only"));
            return;
        }
        PipeDataBlockEntity data = getData(level, pos, state);
        if (data == null) {
            return;
        }
        int current = data.upgradeLevel(side);
        int newLevel = upgrade.tier().level();
        if (current == newLevel) {
            player.sendOverlayMessage(Component.translatable("message.daisychain.upgrade_already"));
            return;
        }
        if (newLevel < current) {
            // Upgrades only ever go up (zerobit): to fit a lower tier, take the better one out first.
            player.sendOverlayMessage(Component.translatable("message.daisychain.upgrade_lower"));
            return;
        }
        if (!player.getAbilities().instabuild) {
            stack.shrink(1);
        }
        giveUpgradeBack(player, current);
        data.setUpgradeLevel(side, newLevel);
        player.sendOverlayMessage(Component.translatable("message.daisychain.upgrade_installed",
                Component.translatable("message.daisychain.direction." + side.getSerializedName()),
                Component.translatable("upgrade.daisychain.tier." + upgrade.tier().id())));
    }

    /** Takes the side's upgrade out: into an empty main hand, else the inventory, else dropped at the player's feet. */
    private void removeUpgrade(ServerLevel level, BlockPos pos, Direction side, Player player) {
        BlockState state = level.getBlockState(pos);
        PipeDataBlockEntity data = getData(level, pos, state);
        if (data == null) {
            return;
        }
        int current = data.upgradeLevel(side);
        UpgradeItem item = ModItems.upgradeFor(current);
        if (item == null) {
            return;
        }
        data.setUpgradeLevel(side, 0);
        ItemStack removed = new ItemStack(item);
        if (player.getMainHandItem().isEmpty()) {
            player.setItemInHand(InteractionHand.MAIN_HAND, removed);
        } else if (!player.getInventory().add(removed)) {
            player.drop(removed, false);
        }
        player.sendOverlayMessage(Component.translatable("message.daisychain.upgrade_removed",
                Component.translatable("upgrade.daisychain.tier." + UpgradeTier.byLevel(current).id())));
        // If nothing else needs the settings data any more, let the pipe drop it again.
        BlockState updated = level.getBlockState(pos);
        applyConfig(level, pos, extractMask(level, pos, updated), disconnectMask(level, pos, updated));
    }

    /**
     * Sneak + right-click a pipe with upgrades: installs one into every pull side on that network that has a
     * lower tier (or none), until the stack runs out. Replaced upgrades go back to the player.
     */
    public static void installOnNetwork(ServerLevel level, BlockPos pos, Player player, ItemStack stack, UpgradeItem upgrade) {
        if (!player.mayBuild()) {
            return; // step 187: adventure mode and the like
        }
        if (level.getBlockState(pos).getBlock() instanceof EnergyPipeBlock) {
            player.sendOverlayMessage(Component.translatable("message.daisychain.upgrade_energy"));
            return;
        }
        PipeNetwork network = NetworkManager.get(level).getOrBuild(pos);
        if (network == null) {
            return;
        }
        boolean creative = player.getAbilities().instabuild;
        int newLevel = upgrade.tier().level();
        int installed = 0;
        for (PipeNetwork.Endpoint endpoint : network.endpoints()) {
            if (!creative && stack.isEmpty()) {
                break;
            }
            if (!endpoint.extract()) {
                continue;
            }
            BlockPos pipePos = endpoint.pipePos();
            if (!level.isLoaded(pipePos)) {
                continue;
            }
            PipeDataBlockEntity data = getData(level, pipePos, level.getBlockState(pipePos));
            if (data == null || data.upgradeLevel(endpoint.side()) >= newLevel) {
                continue;
            }
            if (!ClaimCheck.mayChange(level, pipePos, player)) {
                continue; // step 187: in a claim this player can't build in (like the copier's network paste)
            }
            int current = data.upgradeLevel(endpoint.side());
            if (!creative) {
                stack.shrink(1);
            }
            giveUpgradeBack(player, current);
            data.setUpgradeLevel(endpoint.side(), newLevel);
            installed++;
        }
        player.sendOverlayMessage(installed > 0
                ? Component.translatable("message.daisychain.network_upgraded", installed)
                : Component.translatable("message.daisychain.network_nothing"));
    }

    /** Gives a replaced upgrade back to the player (or drops it at their feet if their inventory is full). */
    public static void giveUpgradeBack(Player player, int level) {
        UpgradeItem item = ModItems.upgradeFor(level);
        if (item == null) {
            return;
        }
        ItemStack stack = new ItemStack(item);
        if (!player.getInventory().add(stack)) {
            player.drop(stack, false);
        }
    }

    // ---------------------------------------------------------------- facades (step 125)

    /**
     * Step 125: may this player put on, swap or take off a cover here? Claim mods and spawn protection usually stop the
     * click earlier (the right-click event); this is the second check, as for tier swaps.
     */
    static boolean mayChange(ServerLevel level, BlockPos pos, Player player) {
        return player.mayBuild() && level.mayInteract(player, pos);
    }

    /**
     * May this player change the pipe they just clicked? A claim can allow the click (use) but not changes (build), so it
     * is asked about changes too; a refusal says so.
     */
    private static boolean mayEditHere(ServerLevel level, BlockPos pos, Player player) {
        if (ClaimCheck.mayChange(level, pos, player)) {
            return true;
        }
        ClaimCheck.tellRefused(player);
        return false;
    }

    /**
     * Covers the pipe with the facade's block, or swaps the cover: the old facade goes to the inventory (or drops at the
     * player's feet). The facade is used up only after the cover is on; creative mode doesn't use it up.
     */
    private static void applyFacade(ServerLevel level, BlockPos pos, Player player, ItemStack stack) {
        BlockState cover = FacadeItem.coverOf(stack);
        if (!FacadeItem.canCover(cover)) {
            // An empty facade, or one edited in creative to hold a block that can't be a cover. Step 134: or a
            // transparent facade on a server that turned them off.
            player.sendOverlayMessage(FacadeItem.refusedMessage(cover));
            return;
        }
        PipeDataBlockEntity data = getData(level, pos, level.getBlockState(pos));
        BlockState old = data == null ? null : data.cover();
        if (old == cover) {
            player.sendOverlayMessage(Component.translatable("message.daisychain.facade_same"));
            return;
        }
        ensureData(level, pos);
        data = getData(level, pos, level.getBlockState(pos));
        if (data == null) {
            return; // the pipe has no settings storage: nothing changed, nothing used
        }
        data.setCover(cover);
        if (!player.getAbilities().instabuild) {
            stack.shrink(1);
        }
        if (old != null) {
            giveOrDrop(player, FacadeItem.of(old, 1));
        }
        SoundType sound = cover.getSoundType(level, pos, player);
        level.playSound(null, pos, sound.getPlaceSound(), SoundSource.BLOCKS, (sound.getVolume() + 1.0F) / 2.0F,
                sound.getPitch() * 0.8F);
    }

    /**
     * Takes the cover off: onto a stack of the same facades in the inventory if one has room, else into the empty main
     * hand, else anywhere in the inventory, else dropped at the player's feet.
     */
    private static void removeCover(ServerLevel level, BlockPos pos, Player player) {
        PipeDataBlockEntity data = getData(level, pos, level.getBlockState(pos));
        BlockState cover = data == null ? null : data.cover();
        if (cover == null) {
            return;
        }
        ItemStack removed = FacadeItem.of(cover, 1);
        data.setCover(null);
        // Step 125b: join a matching stack first, so repeated removals don't fill a new slot each time.
        if (player.getMainHandItem().isEmpty() && player.getInventory().getSlotWithRemainingSpace(removed) < 0) {
            player.setItemInHand(InteractionHand.MAIN_HAND, removed);
        } else {
            giveOrDrop(player, removed);
        }
        SoundType sound = cover.getSoundType(level, pos, player);
        level.playSound(null, pos, sound.getBreakSound(), SoundSource.BLOCKS, (sound.getVolume() + 1.0F) / 2.0F,
                sound.getPitch() * 0.8F);
        dropDataIfUnused(level, pos); // a pipe with nothing else stored goes back to a plain block
    }

    static void giveOrDrop(Player player, ItemStack stack) {
        if (!player.getInventory().add(stack)) {
            player.drop(stack, false);
        }
    }

    // ---------------------------------------------------------------- mining

    /** Ticks to break a pipe: the same with any tool, enchantment, Haste or Mining Fatigue (4 ticks = 0.2 s). */
    private static final float BREAK_TICKS = 3.5F;

    /**
     * Fixed break speed. Vanilla would make bare hands slow and pickaxes near-instant, and apply Haste, Mining
     * Fatigue, underwater and in-air penalties; pipes ignore all of that. (Creative mode still breaks instantly.)
     */
    @Override
    public float getDestroyProgress(BlockState state, Player player, BlockGetter level, BlockPos pos) {
        return 1.0F / BREAK_TICKS;
    }

    // ---------------------------------------------------------------- shapes

    /**
     * Outline and click shape. A player holding a wrench also gets the "ghost" arms of disconnected sides, so they can
     * be clicked to reconnect (and the client draws them, see client/WrenchGhostRenderer). Reuses the 64 prebuilt
     * shapes: no allocation.
     */
    @Override
    public VoxelShape getShape(BlockState state, BlockGetter level, BlockPos pos, CollisionContext context) {
        Player player = context instanceof EntityCollisionContext entityContext
                && entityContext.getEntity() instanceof Player p ? p : null;
        boolean holdingWrench = player != null && isHoldingWrench(player);
        // Step 127 (facades step 3): a covered pipe is a full block, except to a player holding a wrench, who works on
        // the pipe inside (step 4 draws the cover see-through then).
        CoverShape cover = state.getValue(COVER);
        net.minecraft.world.item.Item held = player != null ? player.getMainHandItem().getItem() : null;
        // Step 143: the Settings Copier and upgrades also get the pipe's own outline, like the wrench: they work on one
        // side's arm, and the arm that matters (a pull or insert side) faces its inventory, so its full-block face
        // can't be clicked. Step 144: on every cover, not only the transparent one.
        boolean armTool = held instanceof SettingsCopierItem || held instanceof UpgradeItem;
        if (cover != CoverShape.NONE && !holdingWrench && !armTool) {
            // Step 142: a transparent cover is there only for a player who is sneaking (to take it off) or holds a
            // facade (to swap it); otherwise clicks go through to the block behind. Anything that isn't a player
            // (mobs, other mods' ray traces, the context-free calls) gets the full block.
            if (cover == CoverShape.GHOST && player != null && !player.isSecondaryUseActive()
                    && !(held instanceof FacadeItem)) {
                return Shapes.empty();
            }
            return Shapes.block();
        }
        // Step 66: only while sneaking, since only a sneak-click changes a side (a plain click opens the settings).
        // And not while the player has the holograms turned off (client side only; toggled with the Bloom Wrench).
        boolean wrench = holdingWrench && player.isSecondaryUseActive()
                && !(clientGhostsHidden && player.level().isClientSide());
        if (wrench) {
            int pulls = pullMask(state);
            int mixed = mixedSides(level, pos, state, pulls);
            if (mixed == 0) return cachedShape(connectionMask(state), pulls, true);
            // Real arms retain their selection profile. Only missing arms get a wrench target. Asked for several times
            // a frame, so it is kept with the other Mixed outlines (bit 30: the one with wrench targets).
            int arms = connectionMask(state);
            int inserts = insertMask(level, pos, state);
            return MIXED_OUTLINES.computeIfAbsent(1 << 30 | mixedKey(arms, pulls, inserts, 0, mixed), ignored -> {
                VoxelShape shape = buildOutline(arms, pulls, inserts, 0, mixed);
                for (int i = 0; i < 6; i++) {
                    if ((arms & (1 << i)) == 0) shape = Shapes.or(shape, ARMS[i]);
                }
                return shape;
            });
        }
        // Step 146: the outline follows the drawn pipe, notches
        // included. What things bump into (getCollisionShape) stays the plain boxes.
        return outlineFor(level, pos, state, true);
    }

    /**
     * What entities bump into: never includes ghost arms. A covered pipe is a full block for everyone (step 127).
     * Step 142: a transparent cover has nothing to bump into, whatever anyone holds or does (sneaking never makes it
     * solid, so nobody standing inside gets stuck). Decided from the state alone, so vanilla's per-state cache (support
     * for torches, pathfinding, "is a full block") gets the same answer.
     */
    @Override
    protected VoxelShape getCollisionShape(BlockState state, BlockGetter level, BlockPos pos, CollisionContext context) {
        CoverShape cover = state.getValue(COVER);
        if (cover == CoverShape.GHOST) {
            return Shapes.empty();
        }
        if (cover != CoverShape.NONE) {
            return Shapes.block();
        }
        return cachedShape(connectionMask(state), pullMask(state), false);
    }

    // ---------------------------------------------------------------- covers (step 127, facades step 3)

    /**
     * What a cover block means for the pipe's block state: SOLID for opaque full blocks, CLEAR for see-through ones.
     * Step 142: a transparent facade is GHOST (lets light through like glass, nothing to walk into or click unless
     * sneaking or holding a facade or wrench; step 134a made it CLEAR).
     */
    public static CoverShape coverShapeOf(@Nullable BlockState cover) {
        if (cover == null || cover.isAir()) {
            return CoverShape.NONE;
        }
        if (FacadeItem.isTransparent(cover)) {
            return CoverShape.GHOST;
        }
        return cover.isSolidRender() ? CoverShape.SOLID : CoverShape.CLEAR;
    }

    /** True for a pipe with an opaque cover: it blocks light, conducts redstone and takes spawns like stone. */
    public static boolean isSolidCover(BlockState state) {
        return state.getBlock() instanceof BasePipeBlock && state.getValue(COVER) == CoverShape.SOLID;
    }

    /**
     * Step 138: the same answer for the block-property checks (redstone conductor, suffocation, view blocking, spawns).
     * Vanilla asks these of every block next to a container whose contents change (comparator updates), hundreds of
     * thousands of times a second on a busy server. A bare pipe answers from the cached collision shape (not a full
     * block), as before step 127; only a covered pipe (full block) reads its cover value.
     */
    public static boolean isSolidCover(BlockState state, BlockGetter level, BlockPos pos) {
        return state.isCollisionShapeFullBlock(level, pos) && isSolidCover(state);
    }

    /**
     * Server: sets the block state's cover value from the stored cover (none without one). Returns true if it changed.
     * Called when a cover goes on or off, and from tick() for pasted pipes and chunks saved before step 127.
     */
    public static boolean syncCoverState(ServerLevel level, BlockPos pos) {
        BlockState state = level.getBlockState(pos);
        if (!(state.getBlock() instanceof BasePipeBlock)) {
            return false;
        }
        PipeDataBlockEntity data = getData(level, pos, state);
        CoverShape wanted = coverShapeOf(data == null ? null : data.cover());
        if (state.getValue(COVER) == wanted) {
            return false;
        }
        // UPDATE_ALL: neighbors hear about it (a torch on a cover that comes off drops) and light is checked again.
        return level.setBlock(pos, state.setValue(COVER, wanted), Block.UPDATE_ALL);
    }

    /** Step 136: the cover on a covered pipe, or null. Reads the block entity only when the state says it's covered. */
    @Nullable
    private static BlockState coverAt(BlockState state, BlockGetter level, BlockPos pos) {
        if (state.getValue(COVER) == CoverShape.NONE) {
            return null;
        }
        PipeDataBlockEntity data = getData(level, pos, state);
        return data == null ? null : data.cover();
    }

    /** Step 136 (facades step 5): pick block on a covered pipe gives a facade of its cover; bare pipes as before. */
    @Override
    public ItemStack getCloneItemStack(LevelReader level, BlockPos pos, BlockState state, boolean includeData,
                                       Player player) {
        BlockState cover = coverAt(state, level, pos);
        return cover != null ? FacadeItem.of(cover, 1) : super.getCloneItemStack(level, pos, state, includeData, player);
    }

    /**
     * Step 136: footsteps, hitting, breaking and landing on a covered pipe sound like the cover. Uses the cover's
     * plain sound type, not the position-aware one: at this spot there is a pipe, not the cover block, so a modded
     * cover that looks at the world here would see the wrong block.
     */
    @Override
    public SoundType getSoundType(BlockState state, LevelReader level, BlockPos pos, @Nullable Entity entity) {
        BlockState cover = coverAt(state, level, pos);
        return cover != null ? cover.getSoundType() : super.getSoundType(state, level, pos, entity);
    }

    /** Opaque covers block light like stone; see-through ones let it through like glass. Uncovered: as before. */
    @Override
    protected int getLightDampening(BlockState state) {
        return state.getValue(COVER) == CoverShape.SOLID ? LightEngine.MAX_LEVEL : super.getLightDampening(state);
    }

    @Override
    protected boolean propagatesSkylightDown(BlockState state) {
        // Not super: it works out the outline, and the game asks this for every state at startup, which made and kept
        // outlines for all of them (12 MB). A bare pipe never fills its block, so the cover alone decides.
        return state.getValue(COVER) != CoverShape.SOLID;
    }

    /** Smooth lighting: an opaque cover darkens corners next to it like a full block; pipes and glass don't. */
    @Override
    protected float getShadeBrightness(BlockState state, BlockGetter level, BlockPos pos) {
        return state.getValue(COVER) == CoverShape.SOLID ? 0.2F : 1.0F;
    }

    /**
     * Client drawing: an opaque cover hides the faces of pipes (and other non-solid-layer blocks) next to it, so walls
     * of covered pipes don't draw the faces between them. (Pipes don't occlude the vanilla way: noOcclusion.)
     */
    @Override
    public boolean hidesNeighborFace(BlockGetter level, BlockPos pos, BlockState state, BlockState neighborState,
                                     Direction dir) {
        return state.getValue(COVER) == CoverShape.SOLID;
    }

    /** Pipes' own faces may be hidden by a neighbor's opaque cover (see hidesNeighborFace). */
    @Override
    public boolean supportsExternalFaceHiding(BlockState state) {
        return true;
    }

    /** Set every client tick from the hologram setting. Never set on a dedicated server. */
    private static volatile boolean clientGhostsHidden;

    public static void setClientGhostsHidden(boolean hidden) {
        clientGhostsHidden = hidden;
    }

    public static boolean clientGhostsHidden() {
        return clientGhostsHidden;
    }

    /** True if the player's main hand holds a wrench (the hand that clicks pipes). */
    public static boolean isHoldingWrench(Player player) {
        return player.getMainHandItem().is(ModTags.WRENCHES);
    }

    /**
     * Sides set to disconnected on this pipe (one bit per side). Only reads the pipe's own block entity, never a
     * neighbor, so it can't load chunks.
     */
    public static int ghostArmMask(BlockGetter level, BlockPos pos, BlockState state) {
        if (!(state.getBlock() instanceof BasePipeBlock)) {
            return 0;
        }
        // Step 34a (zerobit): every side without an arm gets a ghost arm, so any side can be clicked with the wrench.
        return ~connectionMask(state) & 0b111111;
    }

    /** Game tests only (step 163): wrenches these redstone pipe sides to Output toward whatever is there. */
    public static void setOutputsForTest(ServerLevel level, BlockPos pos, int outputMask) {
        ensureData(level, pos);
        PipeDataBlockEntity data = getData(level, pos, level.getBlockState(pos));
        if (data != null) {
            data.setOutputMask(outputMask);
        }
        refreshArms(level, pos);
    }

    /**
     * Test worlds only (/daisychain stress, step 35): makes exactly these sides pull and recomputes the arms, as if each had
     * been wrenched. Server only.
     */
    public static void setPullSidesForTest(ServerLevel level, BlockPos pos, int pullMask) {
        BlockState state = level.getBlockState(pos);
        if (state.getBlock() instanceof BasePipeBlock pipe) {
            pipe.applyConfig(level, pos, pullMask & 0b111111, disconnectMask(level, pos, state));
        }
    }

    /**
     * Game tests only (step 141): makes exactly these sides pull and these sides Off, as if each had been wrenched.
     * Server only.
     */
    public static void setSidesForTest(ServerLevel level, BlockPos pos, int pullMask, int offMask) {
        BlockState state = level.getBlockState(pos);
        if (state.getBlock() instanceof BasePipeBlock pipe) {
            pipe.applyConfig(level, pos, pullMask & 0b111111, offMask & 0b111111);
        }
    }

    /** Sides set to disconnected (Off): their ghost arms are drawn red instead of blue. Client and server. */
    public static int offMask(BlockGetter level, BlockPos pos, BlockState state) {
        return state.getBlock() instanceof BasePipeBlock ? disconnectMask(level, pos, state) & 0b111111 : 0;
    }

    /** The box of one arm, in block coordinates (0 to 1). Index = Direction.get3DDataValue(). */
    public static AABB armBounds(int side) {
        return ARM_BOUNDS[side];
    }

    private static int connectionMask(BlockState state) {
        int mask = 0;
        for (int i = 0; i < PROPERTY_BY_DIRECTION.length; i++) {
            if (state.getValue(PROPERTY_BY_DIRECTION[i]) != SideState.NONE) {
                mask |= 1 << i;
            }
        }
        return mask;
    }

    private static int pullMask(BlockState state) {
        int mask = 0;
        for (int i = 0; i < PROPERTY_BY_DIRECTION.length; i++) {
            if (state.getValue(PROPERTY_BY_DIRECTION[i]) == SideState.EXTRACT) {
                mask |= 1 << i;
            }
        }
        return mask;
    }

    /**
     * Step 146: insert sides, as PipeBlockModel.sideBits finds them: a connected (not pulling) side whose
     * neighbor isn't a pipe. Not in the block state, so it's read from the neighbors (only for the outline).
     */
    private static int insertMask(BlockGetter level, BlockPos pos, BlockState state) {
        int mask = 0;
        BlockPos.MutableBlockPos at = new BlockPos.MutableBlockPos();
        for (int i = 0; i < PROPERTY_BY_DIRECTION.length; i++) {
            if (state.getValue(PROPERTY_BY_DIRECTION[i]) != SideState.CONNECTED) {
                continue;
            }
            BlockState next = neighborIfLoaded(level, at.setWithOffset(pos, Direction.from3DDataValue(i)));
            if (next == null) {
                continue;
            }
            Block neighbor = next.getBlock();
            if (!sameNetwork(neighbor, state.getBlock())) { // step 161: a redstone output toward another pipe type too
                mask |= 1 << i;
            }
        }
        return mask;
    }

    /**
     * Step 146: a neighbor's state for the outline, or null if its chunk isn't really loaded. The outline is asked for by
     * ray traces, also other mods' on the server at the edge of the loaded area; reading through a ServerLevel there
     * would load the chunk (or wait for it). The client's level never loads chunks (air when it has none).
     */
    @Nullable
    private static BlockState neighborIfLoaded(BlockGetter level, BlockPos at) {
        return level instanceof ServerLevel server ? Loaded.stateIfLoaded(server, at) : level.getBlockState(at);
    }

    /** Step 146: outlines by (arms | pulls << 6), then insert sides; made on first use and kept. */
    private static final VoxelShape[][] OUTLINE_CACHE = new VoxelShape[1 << 12][];
    /**
     * Step 146: the outline as drawn, for renderers. caps: false while the wrench shows covered pipes (then a
     * pipe doesn't end its arms toward them, PipeBlockModel).
     */
    public static VoxelShape outlineFor(BlockGetter level, BlockPos pos, BlockState state, boolean caps) {
        if (!(state.getBlock() instanceof BasePipeBlock)) {
            return Shapes.block();
        }
        int pulls = pullMask(state);
        return outline(connectionMask(state), pulls, insertMask(level, pos, state),
                caps ? capMask(level, pos, state) : 0, mixedSides(level, pos, state, pulls));
    }

    private static int mixedSides(BlockGetter level, BlockPos pos, BlockState state, int pulls) {
        PipeDataBlockEntity data = pulls == 0 ? null : getData(level, pos, state);
        return data == null ? 0 : data.mixedMask() & pulls;
    }

    /**
     * Step 146: link arms that end like a dead end, as PipeBlockModel.sideBits finds them (step 128): this
     * pipe uncovered, the neighbor a covered pipe, the side not pulling.
     */
    private static int capMask(BlockGetter level, BlockPos pos, BlockState state) {
        if (state.getValue(COVER) != CoverShape.NONE) {
            return 0;
        }
        int mask = 0;
        BlockPos.MutableBlockPos at = new BlockPos.MutableBlockPos();
        for (int i = 0; i < PROPERTY_BY_DIRECTION.length; i++) {
            if (state.getValue(PROPERTY_BY_DIRECTION[i]) != SideState.CONNECTED) {
                continue;
            }
            BlockState neighbor = neighborIfLoaded(level, at.setWithOffset(pos, Direction.from3DDataValue(i)));
            if (neighbor != null && sameNetwork(neighbor.getBlock(), state.getBlock()) // step 161: linked pipes only
                    && neighbor.getValue(COVER) != CoverShape.NONE) {
                mask |= 1 << i;
            }
        }
        return mask;
    }

    /** Step 146: the middle cube as the models draw it, by arm mask (PipeCoreShapes); made on first use. */
    private static final VoxelShape[] CORE_OUTLINE = new VoxelShape[64];

    private static VoxelShape coreOutline(int arms) {
        VoxelShape shape = CORE_OUTLINE[arms];
        if (shape == null) {
            shape = Shapes.empty();
            for (double[] b : PipeCoreShapes.BOXES[arms]) {
                shape = Shapes.or(shape, Block.box(b[0], b[1], b[2], b[3], b[4], b[5]));
            }
            shape = shape.optimize();
            CORE_OUTLINE[arms] = shape;
        }
        return shape;
    }

    /** Step 146: the middle cube's outline as drawn (the Settings Copier's "whole network" highlight). */
    public static VoxelShape coreOutlineFor(BlockState state) {
        return state.getBlock() instanceof BasePipeBlock ? coreOutline(connectionMask(state)) : CORE;
    }

    // Only allocate Mixed combinations actually selected. Keep the ordinary shape cache unchanged.
    private static final java.util.concurrent.ConcurrentMap<Integer, VoxelShape> MIXED_OUTLINES =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static int mixedKey(int arms, int pulls, int inserts, int caps, int mixed) {
        return arms | pulls << 6 | inserts << 12 | caps << 18 | mixed << 24;
    }

    private static VoxelShape outline(int arms, int pulls, int inserts, int caps, int mixed) {
        if (mixed != 0) {
            return MIXED_OUTLINES.computeIfAbsent(mixedKey(arms, pulls, inserts, caps, mixed),
                    ignored -> buildOutline(arms, pulls, inserts, caps, mixed));
        }
        int index = arms | pulls << 6;
        VoxelShape[] row = OUTLINE_CACHE[index];
        if (row == null) {
            row = new VoxelShape[1 << 12];
            OUTLINE_CACHE[index] = row; // two threads making a row at once: one is dropped, harmless
        }
        int inner = inserts | caps << 6;
        VoxelShape shape = row[inner];
        if (shape == null) {
            shape = buildOutline(arms, pulls, inserts, caps, 0);
            row[inner] = shape;
        }
        return shape;
    }

    /**
     * Step 146: the outline as PipeBlockModel draws the pipe (6 px tube 5..11, 1 px edge notches; the 0.75 px
     * middle-line groove is left out). Middle cube: PipeCoreShapes (generated from the models' own rules), or solid
     * for a pipe that would be a dead end / lone pipe without its one block side (the *_END / *_LONE pieces). Arms: link / dead end = notched tube; pull
     * = 8x8 plate 0..1.5, ring set in 0.5 px 1.5..2.5, solid block 2.5..5; insert (P3) = solid cap 0..1.5, ring
     * set in 0.5 px 1.5..2.5, solid block 2.5..5 (step 157). Hard-coded to this look.
     */
    private static VoxelShape buildOutline(int arms, int pulls, int inserts, int caps, int mixed) {
        int blockSides = pulls | inserts;
        int endSide = -1;
        for (int side = 0; side < 6; side++) {
            int bit = 1 << side;
            int rest = arms & ~bit;
            if ((arms & bit) != 0 && (blockSides & bit) != 0 && (rest == 0 || rest == 1 << (side ^ 1))) {
                endSide = endSide == -1 ? side : -2;
            }
        }
        VoxelShape shape = CORE;
        if (endSide < 0) { // a *_END / *_LONE piece fills the cube; else the cube as the models draw it
            shape = coreOutline(arms);
        }
        for (int side = 0; side < 6; side++) {
            int bit = 1 << side;
            if ((arms & bit) == 0) {
                continue;
            }
            if ((mixed & bit) != 0) {
                for (MixedCollar part : MixedCollar.PROFILE) {
                    double half = part.width() / 2;
                    shape = Shapes.or(shape, sideBox(side, 8 - half, 8 + half, part.start(), part.end()));
                }
                shape = Shapes.or(shape, sideBox(side, 5, 11, MixedCollar.NECK.end(), 5));
            } else if ((pulls & bit) != 0) {
                shape = Shapes.or(shape, sideBox(side, 4, 12, 0, 1.5), sideBox(side, 5.5, 10.5, 1.5, 2.5),
                        sideBox(side, 5, 11, 2.5, 5));
            } else if ((inserts & bit) != 0) {
                // Step 157: solid behind the ring on every insert side, as the insert pieces draw it (was notched
                // unless it was the pipe's only block side, so a pipe between two blocks had edges across its faces).
                shape = Shapes.or(shape, sideBox(side, 5, 11, 0, 1.5), sideBox(side, 5.5, 10.5, 1.5, 2.5),
                        sideBox(side, 5, 11, 2.5, 5));
            } else if ((caps & bit) != 0) {
                shape = Shapes.or(shape, sideBox(side, 5, 11, 0.125, 5)); // ends like a dead end: a full block
            } else {
                shape = Shapes.or(shape, notchedArm(side, 0, 5));
            }
        }
        return shape.optimize();
    }

    /** The tube with its four long edges notched 1 px, from depth d0 to d1 (px from the block face on that side). */
    private static VoxelShape notchedArm(int side, double d0, double d1) {
        return Shapes.or(sideBox(side, 5, 11, 6, 10, d0, d1), sideBox(side, 6, 10, 5, 11, d0, d1));
    }

    private static VoxelShape sideBox(int side, double lo, double hi, double d0, double d1) {
        return sideBox(side, lo, hi, lo, hi, d0, d1);
    }

    /** A box on one side: a / b across the arm (px), d0..d1 deep from that side's block face (px). */
    private static VoxelShape sideBox(int side, double a0, double a1, double b0, double b1, double d0, double d1) {
        return switch (side) {
            case 0 -> Block.box(a0, d0, b0, a1, d1, b1); // down
            case 1 -> Block.box(a0, 16 - d1, b0, a1, 16 - d0, b1); // up
            case 2 -> Block.box(a0, b0, d0, a1, b1, d1); // north
            case 3 -> Block.box(a0, b0, 16 - d1, a1, b1, 16 - d0); // south
            case 4 -> Block.box(d0, b0, a0, d1, b1, a1); // west
            default -> Block.box(16 - d1, b0, a0, 16 - d0, b1, a1); // east
        };
    }

    private static VoxelShape cachedShape(int arms, int pulls, boolean ghosts) {
        int index = arms | pulls << 6 | (ghosts ? 1 << 12 : 0);
        VoxelShape shape = SHAPE_CACHE[index];
        if (shape == null) {
            shape = buildShape(arms, pulls, ghosts);
            SHAPE_CACHE[index] = shape;
        }
        return shape;
    }

    /**
     * Same as the model (client/PipeBlockModel, step 55): the 6 px core plus an arm per connection. Pull sides add the
     * 8x8 cap. Step 146: everything else the model draws stays inside the tube, so this covers it too: a dead
     * end (its end block is tube-wide), inserts (whether a side is an insert isn't in the block state; the P3 insert's
     * groove is set in, not out), the *_END / *_LONE pieces (they fill the core) and a lone pipe (the 6 px cube).
     * Mixed uses the same simple entity collision as Extract. Its stepped outline is used for clicks.
     */
    private static VoxelShape buildShape(int arms, int pulls, boolean ghosts) {
        VoxelShape shape = CORE;
        for (int i = 0; i < 6; i++) {
            if ((arms & (1 << i)) != 0) {
                shape = Shapes.or(shape, ARMS[i]);
            }
        }
        for (int i = 0; i < 6; i++) {
            if ((pulls & (1 << i)) != 0) {
                shape = Shapes.or(shape, PULL_CAPS[i]);
            }
        }
        if (ghosts) {
            for (int i = 0; i < 6; i++) {
                if ((arms & (1 << i)) == 0) {
                    shape = Shapes.or(shape, ARMS[i]);
                }
            }
        }
        return shape.optimize();
    }
}
