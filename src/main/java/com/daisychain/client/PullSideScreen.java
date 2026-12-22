package com.daisychain.client;

import net.minecraft.client.input.InputWithModifiers;
import net.minecraft.client.input.InputQuirks;
import net.neoforged.neoforge.client.network.ClientPacketDistributor;

import net.minecraft.client.input.CharacterEvent;
import net.minecraft.client.input.KeyEvent;
import net.minecraft.client.input.MouseButtonEvent;
import com.daisychain.compat.Chemicals;
import com.daisychain.block.Distribution;
import com.daisychain.block.EnergyPipeBlock;
import com.daisychain.block.BasePipeBlock;
import com.daisychain.block.PipeDataBlockEntity;
import com.daisychain.block.PipeKind;
import com.daisychain.block.RedstoneMode;
import com.daisychain.config.DaisychainClientConfig;
import com.daisychain.config.DaisychainConfig;
import com.daisychain.config.UpgradeSpeeds;
import com.daisychain.item.UpgradeItem;
import com.daisychain.Daisychain;
import com.daisychain.filter.FilterMatch;
import com.daisychain.filter.FilterNumbers;
import com.daisychain.filter.ChemicalGhost;
import com.daisychain.filter.FluidGhost;
import com.daisychain.filter.ItemFilter;
import com.daisychain.filter.MatchMode;
import com.daisychain.item.UpgradeTier;
import com.daisychain.menu.PullSideMenu;
import com.daisychain.network.SideStatus;
import com.daisychain.net.CopyChannelPayload;
import com.daisychain.net.RenameChannelPayload;
import com.daisychain.net.SetFilterMatchPayload;
import com.daisychain.net.SetFilterNumberPayload;
import com.daisychain.net.UpdatePullSettingPayload;
import com.daisychain.registry.ModDataComponents;
import net.minecraft.ChatFormatting;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractButton;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.narration.NarrationElementOutput;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.protocol.game.ServerboundContainerClosePacket;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.resources.Identifier;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.fluids.SimpleFluidContent;

import org.lwjgl.glfw.GLFW;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Settings for one pull side or insert side, in the Daisychain GUI from the design spec (step 44, v8 "GUI v3").
 * <ul>
 *   <li>Simple view: one panel with 9 filter slots and a control row (upgrade, filter mode, redstone or priority,
 *   Advanced key).</li>
 *   <li>Advanced view: the same panel with 3 filter rows and 2 pages (all 54 entries), plus a drawer on the right with
 *   the other settings. The view is stored on the pipe (shared by all players); a pipe with none opens in the
 *   player's own default (daisychain-client.toml).</li>
 * </ul>
 * The drawer (step 46) follows spec 5.2: dim labels on the left, choice keys and number fields right-aligned. Buttons
 * ask the server to change a setting; what is shown is always what the server last confirmed (or a just-clicked value
 * for a second).
 * <p>
 * Step 47 (spec 5.3): clicking a filter entry opens it inside the drawer (in both views; in Simple view the drawer
 * appears just for the entry, without the amounts): how it matches (Item / +Data / Tag / Mod), a tag list with search and pages, and the
 * entry's own amounts, each with a reset key. The entry's slot gets a white ring. Back, Done, Esc or E return to the
 * settings. This replaced the separate FilterEntryScreen.
 */
public final class PullSideScreen extends AbstractContainerScreen<PullSideMenu> {
    /** Step 69: the parked upgrade's pause badge (ARGB). */
    private static final int PARKED_BADGE = 0xFF1E1E22;
    private static final int PARKED_BADGE_BARS = 0xFFDCDCE1;


    private static final int MAIN_WIDTH = 176;
    /** Step 176: the last resource tab ends at 150; 4 px of panel below it, as the energy tab had at 132. */
    private static final int UNIVERSAL_MIN_HEIGHT = 154;
    private static final int DRAWER_GAP = 4;
    private static final int DRAWER_WIDTH = 150;
    private static final int DRAWER_PAD = 7;
    /** Drawer content runs from x 7 to x 143 (spec 5.2). */
    private static final int DRAWER_RIGHT = 143;
    /** Number fields are at least this wide; a column of fields shares one width (spec 4). */
    private static final int FIELD_WIDTH = 60;
    private static final int ROW_HEIGHT = 13;
    private static final int PITCH = 18;
    private static final int[] PRIORITY_LEVELS = {-10, 0, 10};
    /** Typing targets at or above this are a filter entry's own number (ENTRY_EDIT + BATCH/KEEP/FILL). */
    private static final int ENTRY_EDIT = 100;
    /** Entry amounts: the field ends at x 129, the reset key sits at x 130 (spec 5.3). */
    private static final int ENTRY_FIELD_RIGHT = 129;
    private static final int TAG_ROWS = 3;
    private static final int SEARCH_WIDTH = 76;
    private static final MatchMode[] MODE_ORDER = {MatchMode.ITEM, MatchMode.DATA, MatchMode.TAG, MatchMode.MOD};
    /** Step 178: chemicals carry no data, so their entries have three match keys. */
    private static final MatchMode[] CHEMICAL_MODE_ORDER = {MatchMode.ITEM, MatchMode.TAG, MatchMode.MOD};
    private static final int[] ENTRY_SETTINGS = {
            PipeDataBlockEntity.SETTING_BATCH, PipeDataBlockEntity.SETTING_KEEP, PipeDataBlockEntity.SETTING_FILL};
    private static final String[] ENTRY_LABELS = {
            "screen.daisychain.drawer.batch", "screen.daisychain.drawer.keep", "screen.daisychain.drawer.fill"};

    private final BlockPos pos;
    private final Direction side;
    /** True when this screen is for an insert side. */
    private boolean insert;
    private int shownChannel;
    /** Set once the view has been picked (first init); later inits (resize, Advanced key) keep the menu's view. */
    private boolean viewChosen;
    /** Where the main panel is on screen (the menu origin topPos is this minus the view's panel offset). */
    private int panelX;
    private int panelY;
    private int mainHeight;
    /** Width of the main panel plus the open drawer (26.1: stands in for the now-final imageWidth). */
    private int boxWidth;
    private int filterRows;
    private boolean advanced;
    private NumberButton priorityButton;
    private NumberButton maxStockButton;
    /** Paused state the Max stock button was last labelled for (null = not yet). */
    private Boolean stockPausedShown;
    /** Drawer choice rows (step 46): Send to, Send back (pull) and Redstone (insert, step 40). */
    private final DaisyKey[] sendToKeys = new DaisyKey[3];
    private final DaisyKey[] sendBackKeys = new DaisyKey[2];
    private final DaisyKey[] insertRedstoneKeys = new DaisyKey[PipeDataBlockEntity.INSERT_REDSTONE_MODES];
    private DaisyKey clearFilterKey;
    /** Steps 201 / 202: "Add from block", on its own row above Clear filter (items and fluids). */
    private DaisyKey addFromBlockKey;
    private static final int CHANNEL_HEADER = 56;
    private static final int SEND_ROW = 4, BACK_ROW = 20, BATCH_ROW = 39, KEEP_ROW = 55, FILL_ROW = 71,
            INTERVAL_ROW = 87;
    private boolean tabsAbove;
    private int panelWidth, drawerWidth, gap;
    /** Value text of each drawer number field, set by refreshLabels. */
    private Component batchText = Component.empty();
    private Component keepText = Component.empty();
    /** Step 123: Send every. */
    private Component intervalText = Component.empty();
    private boolean intervalWarn;
    private NumberButton intervalButton;
    private Component fillText = Component.empty();
    private Component priorityText = Component.empty();
    private Component stockText = Component.empty();
    private boolean keepWarn;
    private boolean fillWarn;
    private boolean stockWarn;
    private NumberButton batchButton;
    private NumberButton keepButton;
    private NumberButton fillButton;
    private DaisyKey filterModeKey;
    private DaisyKey sideKey;
    private DaisyKey advancedKey;
    private final DaisyKey[] pageKeys = new DaisyKey[2];
    /** Type-a-number box, shown over a number button while editing (Ctrl/Cmd+click the button). */
    private EditBox numberEditor;
    private EditBox nameEditor;
    private DaisyKey resumeKey, deleteKey, allKey;
    private DaisyKey copyKey;
    private boolean copying;
    private int copyTarget = -1;
    private boolean overview;
    private final DaisyKey[] channelKeys = new DaisyKey[8];
    private int editingSetting = -1;
    private NumberButton editingButton;
    /**
     * Set by a Ctrl/Cmd+click on a number button; the box opens once that click has finished, because Minecraft moves
     * keyboard focus to the clicked button after its click handler returns (which stole focus from the box before).
     */
    private int pendingEditSetting = -1;
    private NumberButton pendingEditButton;
    /** Paused state the Keep button was last labelled for (null = not yet). */
    private Boolean keepPausedShown;
    /** Paused state the Fill button was last labelled for (null = not yet). */
    private Boolean fillPausedShown;
    /**
     * Number settings just changed here but maybe not confirmed by the server yet: show and build on these for a
     * second, so fast clicking doesn't lose steps while packets are on their way. Indexed by setting id.
     */
    private final int[] localValue = new int[14];
    private final int[] localTicks = new int[14];
    /** Universal pipes (step 33a): the Items / Fluids / Energy tabs, the on/off key, and the resource they were built for. */
    private final DaisyTab[] resourceTabs = new DaisyTab[PipeKind.RESOURCE_COUNT];
    private DaisyKey resourceToggle;
    private int shownResource = -1;
    /** Clear filter and a channel's Del ask for a second click. */
    private final ConfirmClick clearConfirm = new ConfirmClick();
    private final ConfirmClick deleteConfirm = new ConfirmClick();
    /**
     * Ticks to wait for the server's answer to a channel key. Those keys work on whatever channel the server has selected,
     * so a second click before the answer would delete, toggle or turn round the wrong thing. The answer ends the wait.
     */
    private int channelWait;
    /**
     * Ticks in a row the pipe's data hasn't been found. Opening an insert side can create the pipe's block entity on
     * the server, and that block update may reach the client a moment after the screen opens; closing at once made the
     * screen vanish at random. The server's own check (stillValid) still closes it for real problems.
     */
    private int missingTicks;
    /** Simple view: something only the Advanced view shows is set (dot on the Advanced key). */
    private boolean hiddenInUse;
    private ItemStack neighborIcon = ItemStack.EMPTY;
    private Component neighborName = Component.empty();

    // ---- step 47: the filter entry open in the drawer
    /** The open entry (0-53), or -1 when the drawer shows the side's settings. */
    private int openEntry = -1;
    /** The drawer's height (always the main panel's since step 47b). */
    private int drawerHeight;
    private DaisyKey entryBackKey;
    private final DaisyKey[] matchKeys = new DaisyKey[MODE_ORDER.length];
    private final TagRow[] tagRows = new TagRow[TAG_ROWS];
    private EditBox tagSearch;
    private String tagSearchText = "";
    private DaisyKey tagPrevKey;
    private DaisyKey tagNextKey;
    private final NumberButton[] entryFields = new NumberButton[3];
    private final DaisyKey[] entryResetKeys = new DaisyKey[3];
    private final Component[] entryText = {Component.empty(), Component.empty(), Component.empty()};
    private final int[] entryLocalValue = new int[3];
    private final int[] entryLocalTicks = new int[3];
    private List<String> entryOwnTags = List.of();
    private List<String> allTags = List.of();
    private List<String> shownTags = List.of();
    private int tagPage;
    /** True while the tag list is shown: the entry matches a tag, or Tag was clicked and one is being picked. */
    private boolean pickingTag;
    private Component entryStatus = Component.empty();
    private int entryStatusTicks;

    public PullSideScreen(PullSideMenu menu, Inventory inventory, Component title) {
        super(menu, inventory, title);
        this.pos = menu.pos();
        this.side = menu.side();
        this.insert = menu.isInsert();
        this.shownChannel = menu.channel();
    }

    private int sideColor() {
        return insert ? DaisyGui.INSERT : DaisyGui.PULL;
    }

    private int sideInk() {
        return insert ? DaisyGui.INSERT_INK : DaisyGui.PULL_INK;
    }

    /** Step 47c: a chosen key (or the mode tag) is filled with this soft tint of the side color, text in sideInk. */
    private int sideTint() {
        return insert ? DaisyGui.INSERT_TINT : DaisyGui.PULL_TINT;
    }

    @Override
    protected void init() {
        if (!viewChosen) {
            viewChosen = true;
            PipeDataBlockEntity stored = root();
            int view = stored == null ? PipeDataBlockEntity.VIEW_DEFAULT : stored.viewMode();
            boolean simple = menu.channel() == 0 && (view == PipeDataBlockEntity.VIEW_SIMPLE
                    || (view == PipeDataBlockEntity.VIEW_DEFAULT && !DaisychainClientConfig.defaultAdvanced()));
            menu.setView(simple);
            sendMenuButton(simple ? PullSideMenu.BUTTON_VIEW_SIMPLE : PullSideMenu.BUTTON_VIEW_ADVANCED);
        }
        advanced = !menu.isSimpleView();
        boolean hasFilter = menu.hasFilter();
        filterRows = !hasFilter ? 0 : advanced ? 3 : 1;
        mainHeight = filterRows * PITCH + 132;
        if (menu.hasResourceTabs()) {
            // Step 176: four resource tabs (64 .. 150) under the two view tabs; a panel without a filter grows to hold them.
            mainHeight = Math.max(mainHeight, UNIVERSAL_MIN_HEIGHT);
        }
        if (!hasFilter) {
            openEntry = -1;
        }
        boolean entryMode = openEntry >= 0;
        if (advanced && !entryMode && !hasFilter) mainHeight = Math.max(mainHeight,162);
        drawerHeight = mainHeight;
        int panelOffset = !hasFilter ? PullSideMenu.PANEL_OFFSET_NO_FILTER
                : advanced ? PullSideMenu.PANEL_OFFSET_ADVANCED : PullSideMenu.PANEL_OFFSET_SIMPLE;
        boolean hasDrawer = advanced || entryMode;
        tabsAbove = hasDrawer && width < MAIN_WIDTH + DRAWER_GAP + DRAWER_WIDTH + 26;
        // At minimum GUI width (320), use the outer padding for space. Slot positions never move.
        boolean tight = hasDrawer && width < MAIN_WIDTH + DRAWER_GAP + DRAWER_WIDTH;
        panelWidth = tight ? 173 : MAIN_WIDTH;
        drawerWidth = tight ? 145 : DRAWER_WIDTH;
        gap = tight ? 2 : DRAWER_GAP;
        boxWidth = panelWidth + (hasDrawer ? gap + drawerWidth : 0);
        super.init();
        leftPos = (width - boxWidth) / 2;
        topPos = (height - mainHeight) / 2;
        if (!advanced && entryMode) {
            // Simple view with an entry open: the main panel stays where Simple puts it and the drawer opens to its
            // right, moved left only as far as the window needs.
            leftPos = Math.min((width - MAIN_WIDTH) / 2, width - boxWidth - 2);
        }
        int tabSpace = tabsAbove ? 0 : Math.min(64,width-boxWidth-2);
        leftPos = Math.max(leftPos,tabSpace);
        panelX = leftPos;
        panelY = topPos;
        topPos = panelY - panelOffset; // the menu's slot positions are relative to this
        hiddenInUse = false;

        // Tabs: this side (here) and all sides.
        addRenderableWidget(new DaisyTab(panelX, panelY + 8, DaisyGui.FACE, true,
                Component.translatable("screen.daisychain.tab.this_side"), () -> { }));
        addRenderableWidget(new DaisyTab(panelX, panelY + 34, DaisyGui.CUBE, false,
                Component.translatable("screen.daisychain.tab.all_sides"), this::openAllSides))
                .setTooltip(Tooltip.create(Component.translatable("screen.daisychain.tab.all_sides")));
        // Universal pipes (step 33a, restyled in step 49): one tab per resource (20 tall, 22 apart) below the two
        // tabs, with a red slash when that resource is off on this side; the on/off (power) key is in the control row.
        shownResource = menu.resource();
        java.util.Arrays.fill(resourceTabs, null);
        resourceToggle = null;
        if (menu.hasResourceTabs()) {
            String[][] icons = {DaisyGui.ITEMS, DaisyGui.FLUIDS, DaisyGui.ENERGY, DaisyGui.FLASK};
            for (int r = 0; r < PipeKind.RESOURCE_COUNT; r++) {
                if (!menu.kind().carries(r) || (r == PipeKind.CHEMICALS && !Chemicals.mekanismLoaded())) {
                    continue; // step 176: no chemicals tab without Mekanism
                }
                int resource = r;
                resourceTabs[r] = addRenderableWidget(new DaisyTab(panelX, panelY + 64 + r * 22, 20, icons[r],
                        r == menu.resource(), resourceName(r), () -> showResource(resource),
                        () -> resourceOff(resource)));
            }
        }

        if (tabsAbove) {
            // JEI utility icons occupy the top-left corner at the minimum GUI scale.
            int tabX = panelX + (boxWidth - (menu.hasResourceTabs() ? 6 : 2) * 26) / 2;
            for (var widget : children()) {
                if (widget instanceof DaisyTab tab) {
                    tab.setX(tabX);
                    tab.setY(panelY - tab.getHeight());
                    tabX += 26;
                }
            }
        }

        // Control row, on the slot columns: (0 upgrade slot) (3-4 pages) 6 filter mode, 7 redstone / priority, 8 Advanced.
        int rowY = controlRowY();
        int sideColor = sideColor();
        java.util.Arrays.fill(pageKeys, null);
        if (advanced && hasFilter) {
            for (int p = 0; p < 2; p++) {
                int page = p;
                pageKeys[p] = addRenderableWidget(DaisyKey.text(column(3 + p), rowY, 18, 18,
                        () -> DaisyGui.styled(Integer.toString(page + 1)), () -> menu.page() == page, sideTint(),
                        sideInk(), () -> showPage(page)).segmented());
            }
        }
        filterModeKey = addRenderableWidget(DaisyKey.icon(column(6), rowY,
                () -> filterDenies() ? DaisyGui.BAN : DaisyGui.CHECK,
                () -> filterDenies() ? DaisyGui.WARN : DaisyGui.GREEN, () -> false, () -> false, 0,
                () -> cycle(filterSetting(), 2, 1), () -> cycle(filterSetting(), 2, -1)));
        filterModeKey.visible = hasFilter;
        if (menu.hasResourceTabs()) {
            // Next to the filter mode key; on panels without a filter (energy) it takes the filter key's column.
            int offSetting = insert ? PipeDataBlockEntity.SETTING_INSERT_OFF : PipeDataBlockEntity.SETTING_PULL_OFF;
            Runnable flip = () -> {
                PipeDataBlockEntity data = data();
                if (data != null) {
                    sendNumber(offSetting, numberValue(data, offSetting) == 0 ? 1 : 0);
                }
            };
            int shown = menu.resource();
            resourceToggle = addRenderableWidget(DaisyKey.icon(column(hasFilter ? 5 : 6), rowY, () -> DaisyGui.POWER,
                    () -> resourceOff(shown) ? DaisyGui.WARN : DaisyGui.GREEN, () -> false, () -> false, 0, flip, flip));
        }
        if (insert) {
            sideKey = addRenderableWidget(DaisyKey.icon(column(7), rowY, this::priorityIcon, () -> DaisyGui.TEXT,
                    () -> false, () -> !isPriorityLevel(currentPriority()), sideColor,
                    () -> stepPriority(1), () -> stepPriority(-1)));
        } else {
            int redstoneCount = RedstoneMode.values().length;
            sideKey = addRenderableWidget(DaisyKey.icon(column(7), rowY, this::redstoneIcon, () -> DaisyGui.WARN,
                    () -> false, () -> false, 0,
                    () -> cycle(PipeDataBlockEntity.SETTING_REDSTONE, redstoneCount, 1),
                    () -> cycle(PipeDataBlockEntity.SETTING_REDSTONE, redstoneCount, -1)));
        }
        advancedKey = addRenderableWidget(DaisyKey.icon(column(8), rowY, () -> DaisyGui.SLIDERS, () -> DaisyGui.DIM,
                () -> advanced, () -> !advanced && hiddenInUse, sideColor, this::toggleAdvanced, null));

        // Drawer (Advanced, spec 5.2): rows 13 tall, a dim label at x 7 (drawn in renderBg) and the controls
        // right-aligned to x 143.
        int dx = drawerX();
        int y = panelY;
        boolean amounts = menu.hasAmounts();
        if (!advanced || entryMode) {
            overview = false;
            cancelCopy();
        }
        boolean settingsDrawer = advanced && !entryMode && !overview;
        nameEditor = null;
        resumeKey = deleteKey = null;
        if (overview) {
            shownChannels = channelState();
            Component back = Component.translatable("screen.daisychain.channel.back");
            addRenderableWidget(DaisyKey.text(dx+106,y+5,37,13,() -> back,
                    () -> false,DaisyGui.ON,DaisyGui.TEXT,() -> showOverview(false)));
            int space = drawerHeight-24;
            for (int i=0; i<8; i++) {
                int top = y+20+i*space/8;
                addRenderableWidget(new ChannelRow(dx+7,top,y+20+(i+1)*space/8-top,i));
            }
        } else if (settingsDrawer) channelHeader(dx,y);
        y += CHANNEL_HEADER;
        boolean pullRows = settingsDrawer && !insert;
        boolean insertRows = settingsDrawer && insert;
        String[] sendToLabels = {"near", "far", "robin"};
        Distribution[] sendToValues = {Distribution.NEAREST, Distribution.FARTHEST, Distribution.ROUND_ROBIN};
        choiceRow(sendToKeys, y + SEND_ROW, i -> DaisyGui.styled(Component.translatable("screen.daisychain.choice." + sendToLabels[i])),
                PipeDataBlockEntity.SETTING_DISTRIBUTION, i -> sendToValues[i].ordinal(),
                i -> Component.translatable("screen.daisychain.distribution",
                        Component.translatable("screen.daisychain.distribution." + sendToValues[i].getSerializedName())),
                pullRows && !evenSplitOnly());
        choiceRow(sendBackKeys, y + BACK_ROW, i -> DaisyGui.styled(Component.translatable(i == 0 ? "screen.daisychain.off"
                        : "screen.daisychain.on")), PipeDataBlockEntity.SETTING_SELF_FEED, i -> i,
                i -> Component.translatable("screen.daisychain.self_feed",
                        Component.translatable(i == 0 ? "screen.daisychain.off" : "screen.daisychain.on")),
                pullRows);
        String[] redstoneLabels = {"always", "on", "off"};
        // Insert drawer (step 47b): the choice row first, a divider, then the numbers, like the pull drawer.
        choiceRow(insertRedstoneKeys, y + SEND_ROW, i -> DaisyGui.styled(Component.translatable(
                        "screen.daisychain.choice.redstone_" + redstoneLabels[i])),
                PipeDataBlockEntity.SETTING_INSERT_REDSTONE, i -> i,
                i -> Component.translatable("screen.daisychain.redstone",
                        Component.translatable("screen.daisychain.redstone." + RedstoneMode.byId(i).getSerializedName())),
                insertRows);
        int fieldX = dx + DRAWER_RIGHT - FIELD_WIDTH;
        batchButton = addRenderableWidget(new NumberButton(fieldX, y + BATCH_ROW, FIELD_WIDTH, ROW_HEIGHT,
                (direction, big, jump) -> adjustNumber(PipeDataBlockEntity.SETTING_BATCH, direction, big, jump),
                () -> requestEditing(PipeDataBlockEntity.SETTING_BATCH, batchButton))
                .flat(() -> batchText, () -> DaisyGui.TEXT, () -> false));
        keepButton = addRenderableWidget(new NumberButton(fieldX, y + KEEP_ROW, FIELD_WIDTH, ROW_HEIGHT,
                (direction, big, jump) -> adjustNumber(PipeDataBlockEntity.SETTING_KEEP, direction, big, jump),
                () -> requestEditing(PipeDataBlockEntity.SETTING_KEEP, keepButton))
                .flat(() -> keepText, () -> offColor(PipeDataBlockEntity.SETTING_KEEP), () -> keepWarn));
        fillButton = addRenderableWidget(new NumberButton(fieldX, y + FILL_ROW, FIELD_WIDTH, ROW_HEIGHT,
                (direction, big, jump) -> adjustNumber(PipeDataBlockEntity.SETTING_FILL, direction, big, jump),
                () -> requestEditing(PipeDataBlockEntity.SETTING_FILL, fillButton))
                .flat(() -> fillText, () -> offColor(PipeDataBlockEntity.SETTING_FILL), () -> fillWarn));
        intervalButton = addRenderableWidget(new NumberButton(fieldX, y + INTERVAL_ROW, FIELD_WIDTH, ROW_HEIGHT,
                (direction, big, jump) -> adjustNumber(PipeDataBlockEntity.SETTING_INTERVAL, direction, big, jump),
                () -> requestEditing(PipeDataBlockEntity.SETTING_INTERVAL, intervalButton))
                .flat(() -> intervalText, this::intervalColor, () -> intervalWarn));
        priorityButton = addRenderableWidget(new NumberButton(fieldX, y + BACK_ROW + 2, FIELD_WIDTH, ROW_HEIGHT,
                (direction, big, jump) -> adjustNumber(PipeDataBlockEntity.SETTING_PRIORITY, direction, big, jump),
                () -> requestEditing(PipeDataBlockEntity.SETTING_PRIORITY, priorityButton))
                .flat(() -> priorityText, () -> DaisyGui.TEXT, () -> false));
        maxStockButton = addRenderableWidget(new NumberButton(fieldX, y + BATCH_ROW, FIELD_WIDTH, ROW_HEIGHT,
                (direction, big, jump) -> adjustNumber(PipeDataBlockEntity.SETTING_MAX_STOCK, direction, big, jump),
                () -> requestEditing(PipeDataBlockEntity.SETTING_MAX_STOCK, maxStockButton))
                .flat(() -> stockText, () -> offColor(PipeDataBlockEntity.SETTING_MAX_STOCK), () -> stockWarn));
        // The two actions share the hotbar row. Confirmation keeps the same click target.
        int footer = panelY + drawerHeight - 20;
        Component clearLabel = DaisyGui.styled(Component.translatable("screen.daisychain.channel.clear"));
        Component confirmLabel = DaisyGui.styled(Component.translatable("screen.daisychain.channel.confirm"));
        clearFilterKey = addRenderableWidget(DaisyKey.text(dx + 95, footer, 48, ROW_HEIGHT,
                () -> clearConfirm.armed() ? confirmLabel : clearLabel, clearConfirm::armed, DaisyGui.WARN_TINT,
                DaisyGui.WARN_TEXT, this::clearFilter));
        clearFilterKey.setTooltip(Tooltip.create(Component.translatable("screen.daisychain.clear_filter")));
        Component addLabel = fitted(Component.translatable("screen.daisychain.add_from_block"), 80);
        addFromBlockKey = addRenderableWidget(DaisyKey.text(dx + DRAWER_PAD, footer, 85, ROW_HEIGHT,
                () -> addLabel, () -> false, DaisyGui.TEXT, DaisyGui.TEXT, this::addFromBlock));
        addFromBlockKey.setTooltip(Tooltip.create(Component.translatable("screen.daisychain.add_from_block.help")));
        stockPausedShown = null;
        batchButton.visible = pullRows && amounts;
        keepButton.visible = pullRows && amounts;
        fillButton.visible = pullRows && amounts;
        intervalButton.visible = pullRows;
        priorityButton.visible = insertRows;
        maxStockButton.visible = insertRows && amounts;
        clearFilterKey.visible = settingsDrawer && hasFilter;
        addFromBlockKey.visible = settingsDrawer && hasFilter
                && (menu.resource() == PipeKind.ITEMS || menu.resource() == PipeKind.FLUIDS);
        if (entryMode) {
            initEntry();
        } else {
            entryBackKey = null;
            tagSearch = null;
        }

        numberEditor = addRenderableWidget(new EditBox(font, fieldX, y, FIELD_WIDTH, 9, Component.empty()));
        numberEditor.setBordered(false);
        numberEditor.setMaxLength(64);
        // Only what a number or simple math needs: digits, + - * / ( ) and spaces.
        numberEditor.setFilter(text -> text.chars().allMatch(c -> "0123456789+-*/() ".indexOf(c) >= 0));
        numberEditor.visible = false;
        numberEditor.setResponder(text -> numberEditor.setTextColor(0xFFE0E0E0));
        editingSetting = -1;
        editingButton = null;
        pendingEditSetting = -1;
        pendingEditButton = null;
        keepPausedShown = null;
        fillPausedShown = null;
        refreshLabels();
        refreshEntry();
    }

    private int preview = -1;
    private int shownChannels;

    private int channelState() {
        var pipe = root();
        var face = pipe == null ? null : pipe.channels(side);
        return face == null ? 0 : face.present() | face.inserts()<<8 | face.enabled()<<16 | (face.paused() ? 1<<24 : 0);
    }

    /** The view, resource, entry or channel changed: a second click must not confirm for what's shown now. */
    private void disarmKeys() {
        clearConfirm.disarm();
        deleteConfirm.disarm();
    }

    private void cancelCopy() {
        copying = false;
        copyTarget = -1;
    }

    private void toggleCopy() {
        copying = !copying;
        copyTarget = -1;
        disarmKeys();
        rebuildWidgets();
    }

    private void showOverview(boolean show) {
        cancelCopy();
        overview = show;
        preview = -1;
        disarmKeys();
        rebuildWidgets();
    }

    private void chooseChannel(int index) {
        var pipe = root();
        var face = pipe == null ? null : pipe.channels(side);
        boolean present = face == null ? index == 0 : face.rule(index) != null;
        if (copying) {
            if (index == menu.channel() || (present && copyTarget != index)) {
                copyTarget = index;
                return;
            }
            if (shownChannel == menu.channel() && menu.getCarried().isEmpty()) {
                ClientPacketDistributor.sendToServer(new CopyChannelPayload(menu.containerId,(byte)shownChannel,(byte)index,present));
            }
            cancelCopy();
            rebuildWidgets();
            return;
        }
        overview = false;
        disarmKeys();
        preview = present || preview == index ? -1 : index;
        if (present && index != menu.channel()) sendChannelButton(PullSideMenu.SELECT+index);
        rebuildWidgets();
    }

    private final class ChannelRow extends AbstractButton {
        private final int index;

        ChannelRow(int x, int y, int h, int index) {
            super(x,y,DRAWER_RIGHT-DRAWER_PAD,h,Component.translatable("screen.daisychain.channel.number",index+1));
            this.index = index;
        }

        @Override public void onPress(InputWithModifiers input) { chooseChannel(index); }

        @Override protected void extractContents(GuiGraphicsExtractor g, int mouseX, int mouseY, float tick) {
            var pipe = root();
            var face = pipe == null ? null : pipe.channels(side);
            var rule = face == null ? (index == 0 ? pipe : null) : face.rule(index);
            int bit = 1 << index;
            boolean input = face == null ? insert : (face.inserts() & bit) != 0;
            int x = getX(), y = getY(), mid = y+(height-7)/2;
            int ink = rule == null ? DaisyGui.DIM : input ? DaisyGui.INSERT_INK : DaisyGui.PULL_INK;
            var font = PullSideScreen.this.font;
            if (isHoveredOrFocused() || index == menu.channel()) {
                DaisyGui.round(g,x,y,x+width,y+height-1,isHoveredOrFocused() ? DaisyGui.KEY_HOVER : DaisyGui.KEY,1);
            } else DaisyGui.hline(g,x,y+height-1,width,DaisyGui.LINE);
            if (rule != null) g.fill(x,y+2,x+2,y+height-2,input ? DaisyGui.INSERT : DaisyGui.PULL);
            DaisyGui.text(g,font,DaisyGui.styled(Integer.toString(index+1)),x+5,mid,ink);
            if (rule == null) {
                DaisyGui.text(g,font,Component.translatable("screen.daisychain.channel.empty"),x+17,mid,DaisyGui.DIM);
                return;
            }
            var status = menu.overviewStatus(pipe,index);
            int color = switch (status) {
                case OFF -> DaisyGui.DIM;
                case PAUSED -> DaisyGui.WARN_TEXT;
                case ON -> DaisyGui.GREEN;
            };
            String name = pipe.channelName(side,index);
            var state = Component.translatable(status.key);
            int right = x+width-3;
            int top = y+(height-16)/2;
            DaisyGui.text(g,font,fitted(name.isEmpty() ? Component.translatable("screen.daisychain.channel.no_name")
                    : Component.literal(name),width-21),
                    x+17,top,name.isEmpty() ? DaisyGui.DIM : DaisyGui.TEXT);
            DaisyGui.text(g,font,Component.translatable(input ? "screen.daisychain.channel.insert"
                    : "screen.daisychain.channel.extract"),x+17,top+9,ink);
            DaisyGui.text(g,font,state,right-DaisyGui.inkWidth(font,state),top+9,color);
        }

        @Override protected void updateWidgetNarration(NarrationElementOutput output) {
            defaultButtonNarrationText(output);
        }
    }

    private void channelHeader(int x, int y) {
        var pipe = root();
        var face = pipe == null ? null : pipe.channels(side);
        shownChannels = channelState();
        int selected = menu.channel();
        Component all = Component.translatable("screen.daisychain.channel.all");
        allKey = addRenderableWidget(DaisyKey.text(x+65,y+5,20,13,() -> all,
                () -> false,DaisyGui.ON,DaisyGui.TEXT,() -> showOverview(true)));
        for (int i=0; i<8; i++) {
            int n = i;
            boolean input = face == null ? insert : (face.inserts() & (1<<i)) != 0;
            Component label = DaisyGui.styled(Integer.toString(i+1));
            channelKeys[i] = addRenderableWidget(DaisyKey.text(x+7+i*17,y+20,16,15,() -> label,
                    () -> (preview >= 0 ? preview : selected) == n,
                    input ? DaisyGui.INSERT_TINT : DaisyGui.PULL_TINT,
                    input ? DaisyGui.INSERT_INK : DaisyGui.PULL_INK,() -> chooseChannel(n)));
        }
        if (preview < 0) {
            Component copy = Component.translatable("screen.daisychain.channel.copy");
            copyKey = addRenderableWidget(DaisyKey.text(x+87,y+5,29,13,() -> copy,
                    () -> copying,DaisyGui.ON,DaisyGui.TEXT,this::toggleCopy));
            copyKey.setTooltip(Tooltip.create(Component.translatable(copying ? "screen.daisychain.channel.copy_leave_help"
                    : "screen.daisychain.channel.copy_help")));
        }
        if (copying) {
            channelKey(x+118,y+5,25,"screen.daisychain.channel.copy_leave",false,false,-4).setTooltip(
                    Tooltip.create(Component.translatable("screen.daisychain.channel.copy_leave_help")));
            return;
        }
        if (preview < 0) {
            nameEditor = addRenderableWidget(new EditBox(font,x+11,y+8,128,9,
                    Component.translatable("screen.daisychain.channel.name")));
            nameEditor.setBordered(false);
            nameEditor.setMaxLength(PipeDataBlockEntity.CHANNEL_NAME_LIMIT);
            nameEditor.setFilter(PipeDataBlockEntity::validChannelName);
            nameEditor.setHint(Component.translatable("screen.daisychain.channel.name"));
            nameEditor.visible = false;
        }
        if (preview >= 0) {
            channelKey(x+7,y+40,64,"screen.daisychain.channel.add_extract",false,false,PullSideMenu.ADD_PULL+preview);
            channelKey(x+73,y+40,70,"screen.daisychain.channel.add_insert",true,false,PullSideMenu.ADD_INSERT+preview);
            channelKey(x+90,y+5,53,"screen.daisychain.channel.cancel",false,false,-1);
        } else {
            boolean enabled = face == null || (face.enabled() & (1<<selected)) != 0;
            channelKey(x+7,y+40,42,"screen.daisychain.channel.extract",false,!insert,insert ? PullSideMenu.MODE : -2);
            channelKey(x+51,y+40,47,"screen.daisychain.channel.insert",true,insert,insert ? -2 : PullSideMenu.MODE);
            channelKey(x+101,y+40,42,enabled ? "screen.daisychain.channel.on" : "screen.daisychain.channel.off",
                    insert,enabled,PullSideMenu.TOGGLE);
            if (face != null && face.paused()) resumeKey = channelKey(x+22,y+5,41,"screen.daisychain.channel.resume",
                    false,false,PullSideMenu.RESUME);
            Component delete = Component.translatable("screen.daisychain.channel.delete");
            Component confirm = Component.translatable("screen.daisychain.channel.delete_confirm");
            deleteKey = addRenderableWidget(DaisyKey.text(x+118,y+5,25,13,() -> deleteConfirm.armed() ? confirm : delete,
                    deleteConfirm::armed,DaisyGui.PULL_TINT,DaisyGui.PULL_INK,this::deleteChannel));
        }
    }

    /** The selected channel's Del key: asks once, then deletes. Its tooltip is set in refreshLabels. */
    private void deleteChannel() {
        if (channelWait > 0) return;
        if (deleteConfirm.click()) sendChannelButton(PullSideMenu.DELETE);
        refreshLabels();
    }

    private void sendChannelButton(int id) {
        channelWait = 20;
        sendMenuButton(id);
    }

    private DaisyKey channelKey(int x,int y,int width,String textKey,boolean input,boolean on,int action) {
        Component label = Component.translatable(textKey);
        DaisyKey key = addRenderableWidget(DaisyKey.text(x,y,width,13,() -> label,() -> on,
                input ? DaisyGui.INSERT_TINT : DaisyGui.PULL_TINT,
                input ? DaisyGui.INSERT_INK : DaisyGui.PULL_INK,() -> {
                    if (action >= 0) {
                        if (channelWait == 0) sendChannelButton(action);
                    } else if (action == -4) toggleCopy();
                    else if (action != -2) {
                        preview = -1;
                        disarmKeys();
                        rebuildWidgets();
                    }
                }));
        if (action >= PullSideMenu.ADD_PULL && action < PullSideMenu.TOGGLE) {
            key.setTooltip(Tooltip.create(Component.translatable("screen.daisychain.channel.add_help")));
        } else if (action == PullSideMenu.MODE) {
            key.setTooltip(Tooltip.create(Component.translatable("screen.daisychain.channel.direction_help")));
        } else if (action == PullSideMenu.TOGGLE) {
            key.setTooltip(Tooltip.create(Component.translatable("screen.daisychain.channel.toggle_help")));
        }
        return key;
    }

    private boolean naming() {
        return nameEditor != null && nameEditor.visible;
    }

    private boolean overChannelTitle(double x, double y) {
        return nameEditor != null && !naming() && x >= drawerX()+7 && x < drawerX()+(resumeKey == null ? 64 : 22)
                && y >= panelY+5 && y < panelY+18;
    }

    private void editName(boolean editing) {
        nameEditor.visible = editing;
        allKey.visible = !editing;
        copyKey.visible = !editing;
        if (deleteKey != null) deleteKey.visible = !editing;
        if (resumeKey != null) resumeKey.visible = !editing;
        setFocused(editing ? nameEditor : null);
        nameEditor.setFocused(editing);
    }

    private void startNaming() {
        var pipe = root();
        if (pipe == null || shownChannel != menu.channel()) return;
        editName(true);
        nameEditor.setValue(pipe.channelName(side,shownChannel));
        nameEditor.moveCursorToEnd(false);
        nameEditor.setHighlightPos(0);
    }

    private void finishNaming(boolean apply) {
        String name = nameEditor.getValue().strip();
        var pipe = root();
        if (apply && shownChannel == menu.channel() && pipe != null && !name.equals(pipe.channelName(side,shownChannel))) {
            ClientPacketDistributor.sendToServer(new RenameChannelPayload(menu.containerId,(byte)shownChannel,name));
        }
        editName(false);
    }

    /** Screen x of the drawer panel's left edge. */
    private int drawerX() {
        return panelX + panelWidth + gap;
    }

    /**
     * Step P73: where this screen draws, for JEI. 26.1's imageWidth is final, so JEI only knows the menu's own width and
     * drew its item list over the open drawer. These cover the tabs, the main panel and, when open, the drawer.
     */
    public java.util.List<net.minecraft.client.renderer.Rect2i> jeiAreas() {
        java.util.List<net.minecraft.client.renderer.Rect2i> areas = new java.util.ArrayList<>(2);
        areas.add(new net.minecraft.client.renderer.Rect2i(panelX - (tabsAbove ? 0 : 22),
                panelY - (tabsAbove ? 24 : 0), (tabsAbove ? boxWidth : 22 + panelWidth),
                mainHeight + (tabsAbove ? 24 : 0)));
        if (boxWidth > MAIN_WIDTH) {
            areas.add(new net.minecraft.client.renderer.Rect2i(drawerX(), panelY, drawerWidth,
                    Math.max(mainHeight, drawerHeight)));
        }
        return areas;
    }

    /**
     * One row of choice keys (spec 4, text buttons): each as wide as its text + 8, 1 px apart and right-aligned to the
     * drawer's x 143. The chosen one is filled with the side color. Clicking a key sets that value.
     */
    private void choiceRow(DaisyKey[] keys, int y, java.util.function.IntFunction<Component> label, int setting,
                           java.util.function.IntUnaryOperator value, java.util.function.IntFunction<Component> tooltip,
                           boolean visible) {
        int right = drawerX() + DRAWER_RIGHT;
        int x = right - (keys.length - 1); // 1 px gaps between the keys (spec 4, text button)
        for (int i = 0; i < keys.length; i++) {
            x -= DaisyGui.inkWidth(font, label.apply(i)) + 8;
        }
        for (int i = 0; i < keys.length; i++) {
            int index = i;
            Component text = label.apply(i);
            int width = DaisyGui.inkWidth(font, text) + 8;
            int v = value.applyAsInt(i);
            keys[i] = addRenderableWidget(DaisyKey.text(x, y, width, ROW_HEIGHT, () -> text,
                    () -> currentSetting(setting) == v, sideTint(), sideInk(), () -> selectSetting(setting, v)));
            keys[i].setTooltip(Tooltip.create(tooltip.apply(index)));
            keys[i].visible = visible;
            x += width + 1;
        }
    }

    private int currentSetting(int setting) {
        PipeDataBlockEntity data = data();
        return data == null ? -1 : numberValue(data, setting);
    }

    private void selectSetting(int setting, int value) {
        PipeDataBlockEntity data = data();
        if (data != null && numberValue(data, setting) != value) {
            sendNumber(setting, value);
        }
    }

    /** "Off" (0) is drawn dim, a set amount in the normal text color. */
    private int offColor(int setting) {
        return currentSetting(setting) == 0 ? DaisyGui.DIM : DaisyGui.TEXT;
    }

    /**
     * A drawer field's value: thousands separators and the unit (mB, FE); longer than 9 characters switches to the
     * short form ("2.1G FE", spec 4). Returns the text in the GUI font.
     */
    private Component fieldAmount(int value) {
        String number = String.format(java.util.Locale.ROOT, "%,d", value);
        if (number.length() > 9) {
            number = shortNumber(value);
        }
        return DaisyGui.styled(withUnit(number));
    }

    /** A written number with the shown resource's unit: "5,000 mB", "2.1G FE", plain for items. */
    private Component withUnit(String number) {
        return switch (menu.resourceKind()) {
            case FLUID, GAS -> Component.translatable("screen.daisychain.amount_mb", number);
            case ENERGY -> Component.translatable("screen.daisychain.amount_fe", number);
            default -> Component.literal(number);
        };
    }

    /** The full value for a tooltip, when the field shows the short form. */
    private boolean isShortened(int value) {
        return String.format(java.util.Locale.ROOT, "%,d", value).length() > 9;
    }

    /**
     * Gives a column of fields one shared width (at least 60, more if a value needs it), right-aligned to screen x
     * right (the drawer's x 143, or 129 for a filter entry's amounts). Step 47b: a field never grows past the end of
     * the longest label in its column + 6 px (labelKeys), so values can't cover their labels.
     */
    private void layoutFields(int right, String[] labelKeys, Component[] texts, NumberButton... fields) {
        int width = FIELD_WIDTH;
        for (Component text : texts) {
            width = Math.max(width, DaisyGui.inkWidth(font, text) + 10);
        }
        int labelEnd = 0;
        for (String key : labelKeys) {
            labelEnd = Math.max(labelEnd, DaisyGui.inkWidth(font, Component.translatable(key)));
        }
        width = Math.min(width, right - (drawerX() + DRAWER_PAD + labelEnd + 6));
        int x = right - width;
        for (NumberButton field : fields) {
            if (field != null && field != editingButton) {
                field.setWidth(width);
                field.setX(x);
            }
        }
    }

    /** Field tooltip: the paused warning if any, else (with hints on) what the setting does and the click controls. */
    @Nullable
    private Tooltip fieldTooltip(@Nullable Component paused, String helpKeyBase, boolean priority, @Nullable Component full) {
        MutableComponent text = Component.empty();
        if (full != null) {
            text.append(full);
        }
        if (paused != null) {
            if (full != null) {
                text.append("\n");
            }
            text.append(paused.copy().withStyle(ChatFormatting.RED));
            return Tooltip.create(text);
        }
        if (DaisychainClientConfig.showHints()) {
            if (full != null) {
                text.append("\n");
            }
            String modifier = InputQuirks.ON_OSX ? "Cmd" : "Ctrl";
            // Step 174: Send every and Priority have one text for every pipe (no "_fluid" / "_energy" / "_gas" version).
            text.append(Component.translatable(helpKeyBase.equals("screen.daisychain.interval_help") || priority
                            ? helpKeyBase : helpKey(helpKeyBase)))
                    .append("\n\n")
                    .append(Component.translatable(priority ? "screen.daisychain.priority_number_help"
                            : helpKeyBase.equals("screen.daisychain.interval_help")
                            ? "screen.daisychain.interval_number_help" : helpKey("screen.daisychain.number_help"),
                            modifier).withStyle(ChatFormatting.DARK_GRAY));
            return Tooltip.create(text);
        }
        return full == null ? null : Tooltip.create(text);
    }

    /** Screen x of slot column c in the main panel. */
    private int column(int c) {
        return panelX + 7 + c * PITCH;
    }

    /** Screen y of the control row: below the filter rows (or right below the header when there is no filter). */
    private int controlRowY() {
        return panelY + 25 + filterRows * PITCH;
    }

    private void sendMenuButton(int id) {
        if (minecraft != null && minecraft.gameMode != null) {
            minecraft.gameMode.handleInventoryButtonClick(menu.containerId, id);
        }
    }

    /** The Advanced key: switches the view, stores it on the pipe for everyone, and lays the screen out again. */
    /**
     * The Advanced key (and, step 47g, the entry drawer's Advanced key in Simple view): switches the view, stores it on
     * the pipe for everyone, and lays the screen out again. An open filter entry stays open, so going to Advanced shows
     * its amounts right away (on the filter page that holds it).
     */
    private void toggleAdvanced() {
        finishEditingFirst();
        disarmKeys();
        boolean simple = !menu.isSimpleView();
        menu.setView(simple);
        sendMenuButton(simple ? PullSideMenu.BUTTON_STORE_SIMPLE : PullSideMenu.BUTTON_STORE_ADVANCED);
        if (!simple && openEntry >= 0) {
            showPage(openEntry / PullSideMenu.PAGE_SIZE);
        } else if (simple && openEntry >= PullSideMenu.SIMPLE_SIZE) {
            openEntry = -1; // Simple view only shows entries 1-9
        }
        rebuildWidgets();
    }

    private void showPage(int page) {
        if (menu.page() != page) {
            menu.setPage(page);
            sendMenuButton(PullSideMenu.BUTTON_PAGE + page);
        }
    }

    private int filterSetting() {
        return insert ? PipeDataBlockEntity.SETTING_INSERT_DENY : PipeDataBlockEntity.SETTING_FILTER_DENY;
    }

    /** Whitelist (false) or Blacklist, following a just-clicked value. An entry's own amounts only apply in Whitelist. */
    private boolean filterDenies() {
        PipeDataBlockEntity data = data();
        return data != null && numberValue(data, filterSetting()) == 1;
    }

    private RedstoneMode redstoneMode(PipeDataBlockEntity data) {
        return RedstoneMode.byId(numberValue(data, PipeDataBlockEntity.SETTING_REDSTONE));
    }

    private String[] redstoneIcon() {
        PipeDataBlockEntity data = data();
        return switch (data == null ? RedstoneMode.ALWAYS : redstoneMode(data)) {
            case ON_WITH_SIGNAL -> DaisyGui.RS_ON;
            case OFF_WITH_SIGNAL -> DaisyGui.RS_OFF;
            case PULSE -> DaisyGui.RS_PULSE;
            default -> DaisyGui.RS_ALWAYS;
        };
    }

    private int currentPriority() {
        PipeDataBlockEntity data = data();
        return data == null ? 0 : numberValue(data, PipeDataBlockEntity.SETTING_PRIORITY);
    }

    private static boolean isPriorityLevel(int value) {
        return value == -10 || value == 0 || value == 10;
    }

    /** High / Normal / Low; any other number shows Normal with a dot (spec). */
    private String[] priorityIcon() {
        int value = currentPriority();
        return value == 10 ? DaisyGui.PR_HIGH : value == -10 ? DaisyGui.PR_LOW : DaisyGui.PR_NORM;
    }

    /** Low -> Normal -> High -> Low (right-click goes back). A number set in Advanced counts as Normal here. */
    private void stepPriority(int step) {
        int value = currentPriority();
        int index = value == -10 ? 0 : value == 10 ? 2 : 1;
        sendNumber(PipeDataBlockEntity.SETTING_PRIORITY, PRIORITY_LEVELS[Math.floorMod(index + step, 3)]);
    }

    /** Closes this menu on the server and opens the All sides layout, which can come back to this side by its tab. */
    private void openAllSides() {
        if (minecraft == null || minecraft.player == null) {
            return;
        }
        // Close the menu by hand instead of player.closeContainer(): that goes through "no screen" for a moment, which
        // grabs the mouse and snaps the cursor to the middle of the window. Here the new screen replaces this one
        // directly, so the cursor stays where it is. (Same steps as LocalPlayer.clientSideCloseContainer otherwise.)
        minecraft.player.connection.send(new ServerboundContainerClosePacket(menu.containerId));
        minecraft.player.containerMenu = minecraft.player.inventoryMenu;
        minecraft.setScreen(new PipeSidesScreen(pos, side));
    }

    @Nullable
    private PipeDataBlockEntity data() {
        var data = root();
        if (data == null || menu.channel() == 0) return data;
        return data.channels(side) == null ? null : data.channels(side).rule(menu.channel());
    }

    @Nullable
    private PipeDataBlockEntity root() {
        if (minecraft == null || minecraft.level == null || minecraft.player == null) {
            return null;
        }
        BlockState state = minecraft.level.getBlockState(pos);
        boolean rightKind = insert ? BasePipeBlock.isInsertSide(minecraft.level, pos, state, side)
                : BasePipeBlock.isPullSide(minecraft.level, pos, state, side);
        var pipe = BasePipeBlock.getData(minecraft.level,pos,state);
        if (pipe != null && pipe.channels(side) != null) rightKind = true;
        if (!rightKind || minecraft.player.distanceToSqr(Vec3.atCenterOf(pos)) > 8.0 * 8.0) {
            return null;
        }
        return BasePipeBlock.getData(minecraft.level, pos, state);
    }

    private void cycle(int setting, int valueCount, int step) {
        PipeDataBlockEntity data = data();
        if (data != null) {
            sendNumber(setting, Math.floorMod(numberValue(data, setting) + step, valueCount));
        }
    }

    /** The value to show and build on: a just-clicked local value for a second, else the server's. */
    private int numberValue(PipeDataBlockEntity data, int setting) {
        return localTicks[setting] > 0 ? localValue[setting] : data.getSetting(side, setting, menu.resource());
    }

    /** For the filter entry page: the side's value of a number setting (SETTING_BATCH/KEEP/FILL), or 0 if gone. */
    int sideNumber(int setting) {
        PipeDataBlockEntity data = data();
        return data == null ? 0 : data.getSetting(side, setting, menu.resource());
    }

    /** For the filter entry page: the most a batch can be on this side right now (items, or mB on fluid pipes). */
    int sideTierAmount() {
        PipeDataBlockEntity data = data();
        return data == null ? menu.resourceKind().maxBatch() : tierAmount(data);
    }

    /** The upgrade's amount per transfer for this side (items, or mB on fluid pipes): the most a batch can be. */
    private int tierAmount(PipeDataBlockEntity data) {
        PipeKind kind = menu.resourceKind();
        return UpgradeSpeeds.available() ? UpgradeSpeeds.amount(kind, speedLevel(data)) : kind.maxBatch();
    }

    /** Step 84: an energy pipe's speed comes from its tier; its own tier is the most any route from it carries. */
    private int speedLevel(PipeDataBlockEntity data) {
        return data.getBlockState().getBlock() instanceof EnergyPipeBlock energy ? energy.tier() : data.upgradeLevel(side);
    }

    /** Step 123: ticks between sends at the upgrade's speed (the fastest Send every can be). */
    private int upgradeInterval(PipeDataBlockEntity data) {
        return UpgradeSpeeds.available() ? UpgradeSpeeds.interval(menu.resourceKind(), speedLevel(data)) : 1;
    }

    /** Step 123: the slowest Send every the server allows (send_interval.max_ticks). */
    private static int maxSendInterval() {
        return UpgradeSpeeds.available() ? DaisychainConfig.MAX_SEND_INTERVAL.getAsInt()
                : PipeDataBlockEntity.MAX_SEND_INTERVAL;
    }

    /** Step 123: Send every is grey while it follows the upgrade or while Pulse mode decides when the side sends. */
    private int intervalColor() {
        PipeDataBlockEntity data = data();
        boolean pulse = data != null && redstoneMode(data) == RedstoneMode.PULSE;
        return pulse || currentSetting(PipeDataBlockEntity.SETTING_INTERVAL) == 0 ? DaisyGui.DIM : DaisyGui.TEXT;
    }

    /** "40 t"; past 9,999 ticks the thousands separator keeps it readable. */
    private static Component ticksText(int ticks) {
        return DaisyGui.styled(Component.translatable("screen.daisychain.field.ticks",
                String.format(java.util.Locale.ROOT, "%,d", ticks)));
    }

    /** "2 s", "2.5 s", "2 min", "1.5 min" for a tooltip. */
    private static Component durationText(int ticks) {
        double seconds = ticks / 20.0;
        if (seconds >= 60) {
            return Component.translatable("screen.daisychain.duration_min", trimmed(seconds / 60));
        }
        return Component.translatable("screen.daisychain.duration_s", trimmed(seconds));
    }

    private static String trimmed(double value) {
        return value == Math.rint(value) ? Long.toString((long) value)
                : String.format(java.util.Locale.ROOT, "%.2f", value).replaceAll("0+$", "");
    }

    /** A number as shown on this pipe: "250 mB" on fluid pipes, plain on item pipes. */
    Component amount(int value) {
        return withUnit(menu.resourceKind() == PipeKind.ENERGY ? String.format(java.util.Locale.ROOT, "%,d", value)
                : Integer.toString(value));
    }

    /** 2,500,000 → "2.5M", 16,000,000 → "16M", 2,147,483,647 → "2.1G" (k / M / G, one decimal when it matters). */
    static String shortNumber(int value) {
        if (value < 10_000) {
            return String.format(java.util.Locale.ROOT, "%,d", value);
        }
        String[] units = {"k", "M", "G"};
        double scaled = value;
        int unit = -1;
        while (scaled >= 1000 && unit < units.length - 1) {
            scaled /= 1000;
            unit++;
        }
        String number = scaled >= 100 || scaled == Math.floor(scaled)
                ? Long.toString((long) Math.floor(scaled))
                : String.format(java.util.Locale.ROOT, "%.1f", Math.floor(scaled * 10) / 10);
        if (number.endsWith(".0")) {
            number = number.substring(0, number.length() - 2);
        }
        return number + units[unit];
    }

    /** Off for 0, else the amount (with mB on fluid and gas pipes). */
    Component offOrAmount(int value) {
        return value == 0 ? Component.translatable("screen.daisychain.off") : amount(value);
    }

    /** A help text key, with "_fluid" / "_gas" added on fluid / gas pipes (those texts talk about mB). */
    String helpKey(String key) {
        return key + menu.resourceKind().langSuffix();
    }

    /**
     * Batch: 0 means "Max" (follows the upgrade). Going above the upgrade's amount becomes Max; going below 1 stops at 1.
     * Alt+left = Max, Alt+right = 1. Keep in source and Fill destination to: 0 = Off; Alt+left = highest, Alt+right = Off.
     */
    private void adjustNumber(int setting, int direction, boolean big, boolean jump) {
        PipeDataBlockEntity data = data();
        if (data == null) {
            return;
        }
        int current = numberValue(data, setting);
        PipeKind kind = menu.resourceKind();
        int step = big ? kind.bigStep() : kind.smallStep();
        int next;
        if (setting == PipeDataBlockEntity.SETTING_PRIORITY) {
            // Priority: Shift = 10 at a time; Alt jumps to the highest / lowest.
            if (jump) {
                next = direction > 0 ? PipeDataBlockEntity.MAX_PRIORITY : PipeDataBlockEntity.MIN_PRIORITY;
            } else {
                next = Math.max(PipeDataBlockEntity.MIN_PRIORITY,
                        Math.min(PipeDataBlockEntity.MAX_PRIORITY, current + direction * (big ? 10 : 1)));
            }
        } else if (setting == PipeDataBlockEntity.SETTING_INTERVAL) {
            // Step 123: 0 = as fast as the upgrade allows. Click +1 tick (slower), Shift 20 ticks (1 s); Alt+left =
            // the slowest the server allows, Alt+right = fastest. The mouse wheel with Shift also moves 20.
            int fastest = upgradeInterval(data);
            int slowest = Math.max(fastest, maxSendInterval());
            int effective = current == 0 ? fastest : Math.max(fastest, Math.min(current, slowest));
            long wanted;
            if (jump) {
                wanted = direction > 0 ? slowest : 0;
            } else {
                int ticks = big || Math.abs(direction) > 1 ? 20 : 1;
                wanted = (long) effective + (long) Integer.signum(direction) * ticks;
            }
            next = wanted <= fastest ? 0 : (int) Math.min(slowest, wanted);
        } else if (setting == PipeDataBlockEntity.SETTING_BATCH) {
            int max = tierAmount(data);
            int effective = current == 0 ? max : Math.min(current, max);
            if (jump) {
                next = direction > 0 ? 0 : 1;
            } else {
                long wanted = (long) effective + (long) direction * step;
                next = wanted >= max ? 0 : (int) Math.max(Math.min(kind.smallStep(), max), wanted);
            }
        } else {
            if (jump) {
                next = direction > 0 ? kind.maxStock() : 0;
            } else {
                next = (int) Math.max(0L, Math.min(kind.maxStock(), (long) current + (long) direction * step));
            }
        }
        if (next == current) {
            return;
        }
        sendNumber(setting, next);
    }

    private void sendNumber(int setting, int value) {
        localValue[setting] = value;
        localTicks[setting] = 20;
        ClientPacketDistributor.sendToServer(new UpdatePullSettingPayload(pos,
                (byte) side.get3DDataValue(), (byte) setting, value, menu.settingTarget(),menu.containerId));
        refreshLabels();
    }

    // ---------------------------------------------------------------- typing a number

    private void requestEditing(int setting, NumberButton button) {
        pendingEditSetting = setting;
        pendingEditButton = button;
    }

    /** Shows the type-a-number box over the button, filled with the current number and all selected. */
    private void startEditing(int setting, NumberButton button) {
        if (button == null) {
            return;
        }
        int value;
        if (setting >= ENTRY_EDIT) {
            value = entryEditValue(setting - ENTRY_EDIT);
        } else {
            PipeDataBlockEntity data = data();
            if (data == null) {
                return;
            }
            value = numberValue(data, setting);
            if (setting == PipeDataBlockEntity.SETTING_BATCH) {
                int max = tierAmount(data);
                value = value == 0 ? max : Math.min(value, max);
            } else if (setting == PipeDataBlockEntity.SETTING_INTERVAL && value == 0) {
                value = upgradeInterval(data);
            }
        }
        if (editingSetting >= 0) {
            finishEditing(false);
        }
        editingSetting = setting;
        editingButton = button;
        button.active = false; // the box sits on the field; the field only draws its frame meanwhile
        button.setEditing(true);
        numberEditor.setX(button.getX() + 4);
        numberEditor.setY(button.getY() + 3);
        numberEditor.setWidth(button.getWidth() - 8);
        numberEditor.setValue(Integer.toString(value));
        numberEditor.setTextColor(0xFFE0E0E0);
        numberEditor.moveCursorToEnd(false);
        numberEditor.setHighlightPos(0);
        numberEditor.visible = true;
        setFocused(numberEditor);
        numberEditor.setFocused(true);
    }

    /**
     * Enter (or clicking elsewhere) applies the typed number; Esc cancels. A typed value that isn't a number keeps
     * the box open with red text. Batch: 0 or anything at/above the upgrade's amount means Max.
     */
    private void finishEditing(boolean apply) {
        if (editingSetting < 0) {
            return;
        }
        if (apply) {
            java.util.OptionalLong typed = NumberExpression.evaluate(numberEditor.getValue());
            PipeDataBlockEntity data = data();
            if (typed.isEmpty()) {
                numberEditor.setTextColor(0xFFFF5555);
                return;
            }
            if (editingSetting >= ENTRY_EDIT) {
                applyTypedEntry(editingSetting - ENTRY_EDIT, typed.getAsLong());
            } else if (data != null) {
                long value = typed.getAsLong();
                int next;
                if (editingSetting == PipeDataBlockEntity.SETTING_PRIORITY) {
                    next = (int) Math.max(PipeDataBlockEntity.MIN_PRIORITY,
                            Math.min(PipeDataBlockEntity.MAX_PRIORITY, value));
                } else if (editingSetting == PipeDataBlockEntity.SETTING_BATCH) {
                    int max = tierAmount(data);
                    next = value <= 0 || value >= max ? 0 : (int) value;
                } else if (editingSetting == PipeDataBlockEntity.SETTING_INTERVAL) {
                    int fastest = upgradeInterval(data);
                    next = value <= fastest ? 0 : (int) Math.min(Math.max(fastest, maxSendInterval()), value);
                } else {
                    next = (int) Math.max(0, Math.min(menu.resourceKind().maxStock(), value));
                }
                if (next != numberValue(data, editingSetting)) {
                    sendNumber(editingSetting, next);
                }
            }
        }
        numberEditor.visible = false;
        numberEditor.setFocused(false);
        if (editingButton != null) {
            editingButton.active = true;
            editingButton.setEditing(false);
        }
        editingSetting = -1;
        editingButton = null;
        setFocused(null);
    }

    /** While typing, keys go to the box (so E, Q and number keys don't close the screen or move items). */
    @Override
    public boolean keyPressed(KeyEvent event) {
        int keyCode = event.key();
        int scanCode = event.scancode();
        int modifiers = event.modifiers();
        if (naming()) {
            if (keyCode == GLFW.GLFW_KEY_ENTER || keyCode == GLFW.GLFW_KEY_KP_ENTER) finishNaming(true);
            else if (keyCode == GLFW.GLFW_KEY_ESCAPE) finishNaming(false);
            else nameEditor.keyPressed(event);
            return true;
        }
        if (editingSetting >= 0) {
            if (keyCode == GLFW.GLFW_KEY_ENTER || keyCode == GLFW.GLFW_KEY_KP_ENTER) {
                finishEditing(true);
            } else if (keyCode == GLFW.GLFW_KEY_ESCAPE) {
                finishEditing(false);
            } else {
                numberEditor.keyPressed(event);
            }
            return true;
        }
        if (searchFocused()) {
            // Typing a tag: Enter uses what's typed, Esc leaves the box, everything else is text (E doesn't close).
            if (keyCode == GLFW.GLFW_KEY_ENTER || keyCode == GLFW.GLFW_KEY_KP_ENTER) {
                applyTag(tagSearch.getValue().trim());
            } else if (keyCode == GLFW.GLFW_KEY_ESCAPE) {
                unfocusSearch();
            } else {
                tagSearch.keyPressed(event);
            }
            return true;
        }
        if (copying && keyCode == GLFW.GLFW_KEY_ESCAPE) {
            toggleCopy();
            return true;
        }
        if (overview && keyCode == GLFW.GLFW_KEY_ESCAPE) {
            showOverview(false);
            return true;
        }
        if (openEntry >= 0 && minecraft != null && (keyCode == GLFW.GLFW_KEY_ESCAPE
                || minecraft.options.keyInventory.matches(event))) {
            closeEntry(); // Esc and E go back to the settings first, like the old detail page
            return true;
        }
        return super.keyPressed(event);
    }

    /** Typed characters go straight to the number box or the tag search while one is open. */
    @Override
    public boolean charTyped(CharacterEvent event) {
        char codePoint = (char) event.codepoint();
        if (naming()) {
            nameEditor.charTyped(event);
            return true;
        }
        if (editingSetting >= 0) {
            numberEditor.charTyped(event);
            return true;
        }
        if (searchFocused()) {
            tagSearch.charTyped(event);
            return true;
        }
        return super.charTyped(event);
    }

    private boolean searchFocused() {
        return tagSearch != null && tagSearch.visible && tagSearch.isFocused();
    }

    private void unfocusSearch() {
        if (tagSearch != null && tagSearch.isFocused()) {
            tagSearch.setFocused(false);
            setFocused(null);
        }
    }

    /**
     * First click arms the button for 3 seconds ("Confirm"); the second click clears.
     * Uses vanilla's menu-button packet; the server checks the menu is still valid before clearing.
     */
    private void clearFilter() {
        if (clearConfirm.click()) {
            sendMenuButton(PullSideMenu.BUTTON_CLEAR_FILTER);
        }
        refreshLabels();
    }

    /** Universal pipes: asks the server to show another resource; the screen rebuilds when the answer arrives. */
    private void showResource(int resource) {
        if (finishEditingFirst() && minecraft != null && minecraft.gameMode != null) {
            minecraft.gameMode.handleInventoryButtonClick(menu.containerId, PullSideMenu.BUTTON_SHOW_RESOURCE + resource);
        }
        // Until the answer is here the screen still shows the old resource, but the server already works on the new one:
        // a Clear armed for the old filter, or a number scrolled on its open entry, would land in the new one.
        disarmKeys();
        if (openEntry >= 0 && resource != menu.resource()) {
            openEntry = -1;
            rebuildWidgets();
        }
    }

    /** Closes the number box (applying a valid number) before switching tabs. Always true. */
    private boolean finishEditingFirst() {
        if (editingSetting >= 0) {
            finishEditing(true);
            if (editingSetting >= 0) {
                finishEditing(false);
            }
        }
        return true;
    }

    /** True if this resource is switched off on this side (following a just-clicked value for the shown one). */
    private boolean resourceOff(int resource) {
        PipeDataBlockEntity data = data();
        if (data == null) {
            return false;
        }
        if (resource == menu.resource()) {
            int offSetting = insert ? PipeDataBlockEntity.SETTING_INSERT_OFF : PipeDataBlockEntity.SETTING_PULL_OFF;
            return numberValue(data, offSetting) != 0;
        }
        return insert ? !data.acceptsResource(side, resource) : !data.pullsResource(side, resource);
    }

    private static Component resourceName(int resource) {
        return Component.translatable(switch (resource) {
            case PipeKind.FLUIDS -> "screen.daisychain.resource.fluids";
            case PipeKind.ENERGY_RES -> "screen.daisychain.resource.energy";
            case PipeKind.CHEMICALS -> "screen.daisychain.resource.chemicals";
            default -> "screen.daisychain.resource.items";
        });
    }

    @Override
    protected void containerTick() {
        super.containerTick();
        if (menu.channel() != shownChannel || menu.isInsert() != insert) {
            cancelCopy();
            shownChannel = menu.channel();
            insert = menu.isInsert();
            java.util.Arrays.fill(localTicks,0);
            openEntry = -1;
            channelWait = 0;
            preview = -1;
            disarmKeys();
            rebuildWidgets();
            return;
        }
        // Not while a name or number is being typed: the rebuild would drop the text and send the next keys to the screen
        // (E closes it). The states still differ after Enter or Esc, so it happens then.
        if (advanced && openEntry < 0 && !naming() && editingSetting < 0 && shownChannels != channelState()) {
            cancelCopy();
            channelWait = 0;
            preview = -1;
            disarmKeys();
            rebuildWidgets();
            return;
        }
        if (menu.resource() != shownResource) {
            // The server switched the shown resource (a tab click): rebuild buttons, units and help texts for it. The
            // open entry belonged to the other resource's filter, so it closes.
            java.util.Arrays.fill(localTicks, 0);
            openEntry = -1;
            disarmKeys();
            rebuildWidgets();
            return;
        }
        clearConfirm.tick();
        deleteConfirm.tick();
        if (channelWait > 0) {
            channelWait--;
        }
        for (int i = 0; i < localTicks.length; i++) {
            if (localTicks[i] > 0) {
                localTicks[i]--;
            }
        }
        // Close if the pipe was broken, the side stopped pulling, or the player walked away (after a short grace
        // period, so a block update that is still on its way doesn't close the screen).
        if (data() == null) {
            if (++missingTicks > 40) {
                onClose();
            }
            return;
        }
        missingTicks = 0;
        refreshLabels();
        tickEntry();
    }

    /** Step 199: true if the filter shown has no entries (the ghost slots are empty). */
    private boolean filterIsEmpty() {
        for (int i = 0; i < menu.slots.size(); i++) {
            if (PullSideMenu.isFilterSlot(i) && menu.slots.get(i).hasItem()) {
                return false;
            }
        }
        return true;
    }

    /** Two-line tooltip: name and state, then a dim how-to line (spec). */
    private static Tooltip keyTooltip(Component state, @Nullable Component hint) {
        MutableComponent text = state.copy();
        if (hint != null) {
            text.append("\n").append(hint.copy().withStyle(ChatFormatting.DARK_GRAY));
        }
        return Tooltip.create(text);
    }

    private void refreshLabels() {
        PipeDataBlockEntity data = data();
        if (data == null) {
            return;
        }
        int r = menu.resource();
        if (resourceToggle != null) {
            boolean off = resourceOff(r);
            Component state = Component.translatable(off ? "screen.daisychain.off_short" : "screen.daisychain.on_short");
            resourceToggle.setTooltip(keyTooltip(Component.translatable(insert ? "screen.daisychain.resource_accept"
                    : "screen.daisychain.resource_pull", resourceName(r), state), DaisychainClientConfig.showHints()
                    ? Component.translatable(insert ? "screen.daisychain.resource_accept_help"
                    : "screen.daisychain.resource_pull_help") : Component.translatable("screen.daisychain.key_hint_toggle")));
            for (int i = 0; i < PipeKind.RESOURCE_COUNT; i++) {
                if (resourceTabs[i] == null) {
                    continue;
                }
                resourceTabs[i].setTooltip(Tooltip.create(Component.translatable(resourceOff(i)
                        ? "screen.daisychain.resource_tab_off" : "screen.daisychain.resource_tab", resourceName(i))));
            }
        }
        // What the pipe touches on this side (header).
        if (minecraft != null && minecraft.level != null) {
            BlockState neighbor = minecraft.level.getBlockState(pos.relative(side));
            neighborIcon = neighbor.isAir() ? ItemStack.EMPTY : new ItemStack(neighbor.getBlock().asItem());
            neighborName = neighbor.isAir() ? Component.translatable("screen.daisychain.nothing_attached")
                    : neighbor.getBlock().getName();
        }
        // Control row tooltips.
        boolean denies = filterDenies();
        MutableComponent filterState = Component.translatable("screen.daisychain.filter_mode",
                Component.translatable(denies ? "screen.daisychain.filter_mode.deny" : "screen.daisychain.filter_mode.allow"));
        if (filterIsEmpty()) {
            // Step 199: in both modes an empty list lets everything through (Pipez's most asked-about confusion).
            filterState.append("\n").append(Component.translatable("screen.daisychain.filter_empty")
                    .withStyle(ChatFormatting.GRAY));
        }
        filterModeKey.setTooltip(keyTooltip(filterState, Component.translatable("screen.daisychain.key_hint_toggle")));
        if (insert) {
            sideKey.setTooltip(keyTooltip(Component.translatable("screen.daisychain.priority",
                            numberValue(data, PipeDataBlockEntity.SETTING_PRIORITY)),
                    Component.translatable("screen.daisychain.priority_key_hint")));
        } else {
            sideKey.setTooltip(keyTooltip(Component.translatable("screen.daisychain.redstone",
                            Component.translatable("screen.daisychain.redstone." + redstoneMode(data).getSerializedName())),
                    Component.translatable("screen.daisychain.key_hint_cycle")));
        }
        // Simple view: a dot on the Advanced key when something only Advanced shows is in use (spec).
        hiddenInUse = !advanced && advancedSettingsInUse(data, r);
        advancedKey.setTooltip(keyTooltip(Component.translatable(advanced ? "screen.daisychain.view_advanced"
                        : "screen.daisychain.view_simple"),
                Component.translatable(hiddenInUse ? "screen.daisychain.advanced_in_use" : "screen.daisychain.view_hint")));
        for (int p = 0; p < 2; p++) {
            if (pageKeys[p] != null) {
                pageKeys[p].setTooltip(Tooltip.create(Component.translatable("screen.daisychain.filter_page", p + 1)));
            }
        }

        // Drawer (step 46): field values, warnings, widths and tooltips. The choice keys read their state live.
        String countLimit = UpgradeSpeeds.available() ? Integer.toString(DaisychainConfig.MAX_SLOTS_COUNTED.getAsInt()) : "?";
        int max = tierAmount(data);
        int batch = numberValue(data, PipeDataBlockEntity.SETTING_BATCH);
        batchText = batch == 0 || batch >= max
                ? DaisyGui.styled(Component.translatable("screen.daisychain.field.max", maxFieldAmount(max)))
                : fieldAmount(batch);
        int keep = numberValue(data, PipeDataBlockEntity.SETTING_KEEP);
        keepWarn = keep > 0 && menu.isKeepPaused();
        keepText = keep == 0 ? DaisyGui.styled(Component.translatable("screen.daisychain.off")) : fieldAmount(keep);
        int fill = numberValue(data, PipeDataBlockEntity.SETTING_FILL);
        fillWarn = fill > 0 && menu.isFillPaused();
        fillText = fill == 0 ? DaisyGui.styled(Component.translatable("screen.daisychain.off")) : fieldAmount(fill);
        // Step 123: Send every. 0 = follows the upgrade (grey); slower than allowed by a downgrade = red.
        int interval = numberValue(data, PipeDataBlockEntity.SETTING_INTERVAL);
        int fastest = upgradeInterval(data);
        int sendEvery = UpgradeSpeeds.available() ? UpgradeSpeeds.sendInterval(menu.resource(), speedLevel(data),
                interval) : Math.max(fastest, interval);
        boolean pulse = redstoneMode(data) == RedstoneMode.PULSE;
        intervalWarn = !pulse && interval != 0 && interval < fastest;
        intervalText = interval == 0
                ? DaisyGui.styled(Component.translatable("screen.daisychain.field.fastest", ticksText(fastest)))
                : ticksText(interval);
        int perSend = batch == 0 ? max : Math.min(batch, max);
        MutableComponent intervalInfo = Component.translatable("screen.daisychain.interval_now", amount(perSend),
                Component.literal(String.format(java.util.Locale.ROOT, "%,d", sendEvery)), durationText(sendEvery))
                .copy();
        if (pulse) {
            intervalInfo.append("\n").append(Component.translatable("screen.daisychain.interval_pulse")
                    .withStyle(ChatFormatting.GRAY));
        } else if (interval != 0 && sendEvery != interval) {
            intervalInfo.append("\n").append(Component.translatable(interval < fastest
                    ? "screen.daisychain.interval_upgrade_limit" : "screen.daisychain.interval_server_limit",
                    String.format(java.util.Locale.ROOT, "%,d", sendEvery)).withStyle(ChatFormatting.GRAY));
        }
        int priority = numberValue(data, PipeDataBlockEntity.SETTING_PRIORITY);
        priorityText = DaisyGui.styled(Integer.toString(priority));
        int stock = numberValue(data, PipeDataBlockEntity.SETTING_MAX_STOCK);
        stockWarn = insert && stock > 0 && menu.isStockPaused();
        stockText = stock == 0 ? DaisyGui.styled(Component.translatable("screen.daisychain.off")) : fieldAmount(stock);
        int fieldRight = drawerX() + DRAWER_RIGHT;
        if (insert) {
            layoutFields(fieldRight, new String[] {"screen.daisychain.drawer.priority", "screen.daisychain.drawer.max_stock"},
                    new Component[] {priorityText, stockText}, priorityButton, maxStockButton);
        } else {
            layoutFields(fieldRight, new String[] {"screen.daisychain.drawer.batch", "screen.daisychain.drawer.keep",
                    "screen.daisychain.drawer.fill", "screen.daisychain.drawer.interval"},
                    new Component[] {batchText, keepText, fillText, intervalText},
                    batchButton, keepButton, fillButton, intervalButton);
        }
        batchButton.setTooltip(fieldTooltip(null, "screen.daisychain.batch_help", false,
                batch != 0 && isShortened(batch) ? amount(batch) : null));
        keepButton.setTooltip(fieldTooltip(keepWarn ? Component.translatable(helpKey("screen.daisychain.keep_paused"),
                countLimit) : null, "screen.daisychain.keep_help", false, isShortened(keep) ? amount(keep) : null));
        fillButton.setTooltip(fieldTooltip(fillWarn ? Component.translatable(helpKey("screen.daisychain.fill_paused"),
                countLimit) : null, "screen.daisychain.fill_help", false, isShortened(fill) ? amount(fill) : null));
        intervalButton.setTooltip(fieldTooltip(null, "screen.daisychain.interval_help", false, intervalInfo));
        priorityButton.setTooltip(fieldTooltip(null, "screen.daisychain.priority_help", true, null));
        maxStockButton.setTooltip(fieldTooltip(stockWarn ? Component.translatable(
                helpKey("screen.daisychain.max_stock_paused"), countLimit) : null, "screen.daisychain.max_stock_help", false,
                isShortened(stock) ? amount(stock) : null));
        clearFilterKey.active = hasFilterEntries();
        if (!clearFilterKey.active) {
            clearConfirm.disarm();
        }
        // Step 201: hidden while Clear waits for its second click, so that click is the only one on offer.
        addFromBlockKey.visible = clearFilterKey.visible && !clearConfirm.armed()
                && (menu.resource() == PipeKind.ITEMS || menu.resource() == PipeKind.FLUIDS);
        if (deleteKey != null) {
            var pipe = root();
            var face = pipe == null ? null : pipe.channels(side);
            boolean last = face == null || Integer.bitCount(face.present()) == 1;
            deleteKey.setTooltip(Tooltip.create(Component.translatable(deleteConfirm.armed()
                    ? last ? "screen.daisychain.channel.delete_last_again" : "screen.daisychain.channel.delete_again"
                    : last ? "screen.daisychain.channel.delete_last_help" : "screen.daisychain.channel.delete_help")));
        }
    }

    /** Step 201: asks the server to list what's in the block on this side (it checks claims and reports back). */
    private void addFromBlock() {
        if (finishEditingFirst() && minecraft != null && minecraft.gameMode != null) {
            minecraft.gameMode.handleInventoryButtonClick(menu.containerId, PullSideMenu.BUTTON_ADD_FROM_BLOCK);
        }
    }

    /** The upgrade's amount inside "Max (…)": the short form with its unit ("64", "4,096", "64k mB", "2.1G FE"). */
    private Component maxFieldAmount(int value) {
        return withUnit(shortNumber(value));
    }

    /**
     * Anything set that only the Advanced view shows: numbered channels, filter entries 10-54, an entry with its own
     * amounts, or a drawer value off its default.
     */
    private boolean advancedSettingsInUse(PipeDataBlockEntity data, int resource) {
        PipeDataBlockEntity pipe = root();
        if (pipe != null && pipe.channels(side) != null) {
            return true; // the other channels keep working, and Simple view doesn't mention them
        }
        if (menu.hasFilter()) {
            for (int entry = 0; entry < ItemFilter.SIZE; entry++) {
                ItemStack stack = menu.slots.get(1 + entry).getItem();
                if (!stack.isEmpty() && (entry >= PullSideMenu.SIMPLE_SIZE
                        || stack.has(ModDataComponents.FILTER_NUMBERS.get()))) {
                    return true; // entries 10-54, or an entry with its own amounts (step 47b)
                }
            }
        }
        if (insert) {
            return data.maxStock(side, resource) != 0
                    || data.insertRedstoneMode(side) != RedstoneMode.ALWAYS
                    || !isPriorityLevel(data.priority(side));
        }
        boolean sendToSet = resource != PipeKind.ENERGY_RES && data.distribution(side) != Distribution.NEAREST;
        return sendToSet || data.allowsSelfFeed(side)
                || data.batch(side, resource) != 0 || data.keepInSource(side, resource) != 0
                || data.fillDestinationTo(side, resource) != 0 || data.sendInterval(side, resource) != 0;
    }

    /** Reads the synced filter slots (the client never has the filter itself). */
    private boolean hasFilterEntries() {
        for (int i = 0; i < menu.slots.size(); i++) {
            if (PullSideMenu.isFilterSlot(i) && menu.slots.get(i).hasItem()) {
                return true;
            }
        }
        return false;
    }

    private int headerStatus() {
        return menu.headerStatus(root(), resourceOff(menu.resource()));
    }

    /** Left edge of the 5x5 dot at the right end of the header. */
    private int statusDotX() {
        return panelX + panelWidth - 8 - 5;
    }

    /** Step 108: the mouse is on the status dot (a little bigger than the dot, so it's easy to hit). */
    private boolean overStatusDot(int mouseX, int mouseY) {
        int dotX = statusDotX();
        return mouseX >= dotX - 2 && mouseX < dotX + 7 && mouseY >= panelY + 6 && mouseY < panelY + 17;
    }

    /** Step 108: "Status: Waiting" in the status color, then what it means. */
    private List<Component> statusTooltip(int status) {
        String key = "screen.daisychain.status." + SideStatus.name(status);
        int color = SideStatus.color(status);
        return List.of(Component.translatable("screen.daisychain.status",
                        Component.translatable(key).withStyle(style -> style.withColor(color))),
                Component.translatable(key + ".help").withStyle(ChatFormatting.GRAY));
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        super.extractRenderState(graphics, mouseX, mouseY, partialTick);
        if (advanced && !overview && !copying && openEntry < 0 && !naming() && menu.getCarried().isEmpty()) {
            if (overChannelTitle(mouseX,mouseY)) {
                graphics.setTooltipForNextFrame(font,font.split(Component.translatable("screen.daisychain.channel.rename"),150),mouseX,mouseY);
                return;
            }
            for (int i=0; i<channelKeys.length; i++) {
                if (!channelKeys[i].isMouseOver(mouseX,mouseY)) continue;
                // Fetch the current name on hover, including edits from other players.
                var pipe = root();
                var face = pipe == null ? null : pipe.channels(side);
                boolean present = face == null ? i == 0 : face.rule(i) != null;
                boolean input = face == null ? insert : (face.inserts() & (1<<i)) != 0;
                boolean enabled = face == null || (face.enabled() & (1<<i)) != 0;
                String label = pipe == null || !present ? "" : pipe.channelName(side,i);
                MutableComponent tip = !present ? Component.translatable("screen.daisychain.channel.hover_unused",i+1)
                        : Component.translatable(enabled ? "screen.daisychain.channel.hover"
                                : "screen.daisychain.channel.hover_off",i+1,Component.translatable(input
                                ? "screen.daisychain.channel.insert" : "screen.daisychain.channel.extract"));
                if (!label.isEmpty()) tip.append("\n").append(Component.literal(label).withStyle(ChatFormatting.GRAY));
                // Leave all eight numbers visible, even on the smallest window.
                graphics.setTooltipForNextFrame(font,font.split(tip,Math.min(160,mouseX-16)),mouseX,panelY+54);
                return;
            }
        }
        if (overStatusDot(mouseX, mouseY) && menu.getCarried().isEmpty()) {
            int status = headerStatus();
            if (status >= 0) {
                graphics.setComponentTooltipForNextFrame(font, statusTooltip(status), mouseX, mouseY);
                return;
            }
        }
        // The empty upgrade slot explains itself (a filled one shows the upgrade's own tooltip plus its rate).
        if (!menu.upgradeParked() && hoveredSlot != null && hoveredSlot.index == 0 && !hoveredSlot.hasItem()
                && menu.getCarried().isEmpty()) {
            graphics.setComponentTooltipForNextFrame(font, List.of(Component.translatable("screen.daisychain.upgrade_label"),
                    upgradeRate(0).copy().withStyle(ChatFormatting.DARK_GRAY)), mouseX, mouseY);
        } else {
            extractTooltip(graphics, mouseX, mouseY);
        }
    }

    /** "32 items / 5 t" for an upgrade level on this side's resource. */
    private Component upgradeRate(int tier) {
        if (!UpgradeSpeeds.available()) {
            return Component.empty();
        }
        PipeKind kind = menu.resourceKind();
        int rate = UpgradeSpeeds.amount(kind, tier);
        return Component.translatable("screen.daisychain.upgrade_rate" + kind.langSuffix(),
                kind == PipeKind.ENERGY ? shortNumber(rate) : Integer.toString(rate), UpgradeSpeeds.interval(kind, tier));
    }

    /**
     * Left-click a filter entry with an empty hand (or Ctrl/Cmd+click it) to open it in the drawer, in both views.
     * Shift+click is the only way to remove an entry (step 20b rule; step 46 made Simple view follow it too).
     */
    @Override
    public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
        double mouseX = event.x();
        double mouseY = event.y();
        int button = event.button();
        if (editingSetting >= 0 && !numberEditor.isMouseOver(mouseX, mouseY)) {
            finishEditing(true);
            if (editingSetting >= 0) {
                finishEditing(false); // not a valid number: give up rather than trap the player in the box
            }
        }
        if (naming()) {
            if (nameEditor.isMouseOver(mouseX,mouseY)) return super.mouseClicked(event, doubleClick);
            finishNaming(true);
        } else if (button == 0 && overChannelTitle(mouseX,mouseY) && menu.getCarried().isEmpty()) {
            startNaming();
            return true;
        }
        if (searchFocused() && !tagSearch.isMouseOver(mouseX, mouseY)) {
            unfocusSearch();
        }
        if (button == 0 && !event.hasShiftDown() && hoveredSlot != null
                && PullSideMenu.isFilterSlot(hoveredSlot.index) && hoveredSlot.hasItem()
                && menu.getCarried().isEmpty()
                && !com.daisychain.filter.MissingGhost.isGhost(hoveredSlot.getItem())) { // step P44: nothing to set
            openEntry(PullSideMenu.filterSlotOf(hoveredSlot.index));
            return true;
        }
        boolean handled = super.mouseClicked(event, doubleClick);
        if (pendingEditSetting >= 0) {
            int setting = pendingEditSetting;
            NumberButton target = pendingEditButton;
            pendingEditSetting = -1;
            pendingEditButton = null;
            startEditing(setting, target);
            return true;
        }
        return handled;
    }

    /** Clicks on the panels, the drawer and the tabs aren't "outside" (outside drops the carried item). */
    @Override
    protected boolean hasClickedOutside(double mouseX, double mouseY, int guiLeft, int guiTop) {
        boolean inMain = mouseX >= panelX - 64 && mouseX < panelX + panelWidth && mouseY >= panelY - (tabsAbove ? 24 : 0)
                && mouseY < panelY + mainHeight;
        boolean inDrawer = (advanced || openEntry >= 0) && mouseX >= panelX + panelWidth
                && mouseX < drawerX() + drawerWidth && mouseY >= panelY && mouseY < panelY + drawerHeight;
        return !inMain && !inDrawer;
    }

    /** Filter entries also say how they match and how to edit them. */
    @Override
    protected List<Component> getTooltipFromContainerItem(ItemStack stack) {
        List<Component> lines = new ArrayList<>(super.getTooltipFromContainerItem(stack));
        if (!menu.upgradeParked() && hoveredSlot != null && hoveredSlot.index == 0) {
            PipeDataBlockEntity data = data();
            if (data != null) {
                lines.add(upgradeRate(data.upgradeLevel(side)).copy().withStyle(ChatFormatting.GRAY));
            }
            return lines;
        }
        if (menu.upgradeParked() && hoveredSlot != null && hoveredSlot.index == 0) {
            // Step 84: on an energy pipe an upgrade never does anything (speed comes from the pipe's tier).
            lines.add(Component.translatable(insert ? "screen.daisychain.upgrade_parked"
                    : "screen.daisychain.upgrade_unused_energy").withStyle(ChatFormatting.GRAY));
            return lines;
        }
        if (hoveredSlot != null && PullSideMenu.isFilterSlot(hoveredSlot.index)
                && com.daisychain.filter.MissingGhost.isGhost(stack)) {
            return lines; // step P44: a missing entry has no match or numbers; its own lines say how to remove it
        }
        if (hoveredSlot != null && PullSideMenu.isFilterSlot(hoveredSlot.index)) {
            FilterMatch match = stack.get(ModDataComponents.FILTER_MATCH.get());
            MatchMode mode = match == null ? MatchMode.ITEM : match.matchMode();
            Component how = switch (mode) {
                case ITEM -> Component.translatable(menu.isFluid() ? "screen.daisychain.match.fluid"
                        : menu.isChemical() ? "screen.daisychain.match.chemical" : "screen.daisychain.match.item");
                case DATA -> Component.translatable(menu.isFluid() ? "screen.daisychain.match.fluid_data"
                        : "screen.daisychain.match.data");
                case TAG -> Component.literal("#" + match.value());
                case MOD -> Component.translatable("tooltip.daisychain.filter.mod", match.value());
            };
            lines.add(Component.translatable("tooltip.daisychain.filter.match", how).withStyle(ChatFormatting.AQUA));
            FilterNumbers numbers = stack.get(ModDataComponents.FILTER_NUMBERS.get());
            if (numbers != null) {
                if (numbers.batch() != ItemFilter.UNSET) {
                    lines.add(Component.translatable("screen.daisychain.batch", numbers.batch() == 0
                            ? Component.translatable("screen.daisychain.max") : amount(numbers.batch()))
                            .withStyle(ChatFormatting.AQUA));
                }
                if (numbers.keep() != ItemFilter.UNSET) {
                    lines.add(Component.translatable("screen.daisychain.keep", offOrAmount(numbers.keep()))
                            .withStyle(ChatFormatting.AQUA));
                }
                if (numbers.fill() != ItemFilter.UNSET) {
                    // On insert filters the FILL number is the entry's Max stock.
                    lines.add(Component.translatable(insert ? "screen.daisychain.max_stock" : "screen.daisychain.fill",
                            offOrAmount(numbers.fill())).withStyle(ChatFormatting.AQUA));
                }
            }
            lines.add(Component.translatable("tooltip.daisychain.filter.edit").withStyle(ChatFormatting.DARK_GRAY));
            lines.add(Component.translatable("tooltip.daisychain.filter.remove").withStyle(ChatFormatting.DARK_GRAY));
        }
        return lines;
    }

    /** Fluid and chemical filter entries are drawn as the fluid or chemical itself instead of the placeholder item. */
    @Override
    protected void renderSlotContents(GuiGraphicsExtractor graphics, ItemStack stack, Slot slot, @Nullable String countString) {
        // Step 68: a parked upgrade (insert side) does nothing here, so it's drawn with a faded copy of its icon
        // (textures/gui/parked/: half the colour, darker; step 69) and a pause badge.
        if (menu.upgradeParked() && slot.index == 0 && stack.getItem() instanceof UpgradeItem upgrade) {
            int x = slot.x;
            int y = slot.y;
            graphics.blit(Identifier.fromNamespaceAndPath(Daisychain.MOD_ID,
                    "textures/gui/parked/" + upgrade.tier().id() + "_upgrade.png"), x, y, 0, 0, 16, 16, 16, 16);
            // Step 69 (zerobit): a pause badge bottom right, so a parked upgrade can't be mistaken for an iron one.
            graphics.fill(x + 10, y + 9, x + 15, y + 16, PARKED_BADGE);
            graphics.fill(x + 9, y + 10, x + 16, y + 15, PARKED_BADGE);
            graphics.fill(x + 11, y + 11, x + 12, y + 14, PARKED_BADGE_BARS);
            graphics.fill(x + 13, y + 11, x + 14, y + 14, PARKED_BADGE_BARS);
            return;
        }
        if (FluidGhost.isGhost(stack)) {
            FluidRender.drawFluid(graphics, FluidGhost.contentOf(stack), slot.x, slot.y);
            return;
        }
        if (ChemicalGhost.isGhost(stack)) {
            ChemicalRender.drawChemical(graphics, ChemicalGhost.idOf(stack), slot.x, slot.y);
            return;
        }
        super.renderSlotContents(graphics, stack, slot, countString);
    }

    @Override
    public void extractBackground(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        super.extractBackground(graphics, mouseX, mouseY, partialTick);
        DaisyGui.panel(graphics, panelX, panelY, panelWidth, mainHeight);
        if (openEntry >= 0) {
            DaisyGui.panel(graphics, drawerX(), panelY, drawerWidth, drawerHeight);
            drawEntry(graphics);
        } else if (advanced) {
            DaisyGui.panel(graphics, drawerX(), panelY, drawerWidth, drawerHeight);
            if (overview) DaisyGui.text(graphics,font,Component.translatable("screen.daisychain.channel.overview"),drawerX()+7,panelY+8,DaisyGui.TEXT);
            else drawDrawerLabels(graphics);
        }
        // Header (caps on y 8): mode tag, the block on this side, its name.
        Component tag = DaisyGui.styled(Component.translatable(insert ? "screen.daisychain.mode_tag.insert"
                : "screen.daisychain.mode_tag.pull"));
        int tagWidth = DaisyGui.inkWidth(font, tag) + 8;
        DaisyGui.round(graphics, panelX + 7, panelY + 6, panelX + 7 + tagWidth, panelY + 17, sideTint(), 1);
        DaisyGui.centered(graphics, font, tag, panelX + 7, tagWidth, panelY + 8, sideInk());
        int iconX = panelX + 7 + tagWidth + 5;
        if (!neighborIcon.isEmpty()) {
            graphics.pose().pushMatrix();
            graphics.pose().translate(iconX, panelY + 6);
            graphics.pose().scale(11 / 16.0F, 11 / 16.0F);
            graphics.fakeItem(neighborIcon, 0, 0);
            graphics.pose().popMatrix();
        }
        // Reserve space only for a visible dot. The status text lives in its tooltip.
        int status = headerStatus();
        int nameRight = status >= 0 ? statusDotX() - 4 : panelX + panelWidth - 8;
        DaisyGui.text(graphics, font, fitted(neighborName, nameRight - (iconX + 15)), iconX + 15,
                panelY + 8, DaisyGui.DIM);
        if (status >= 0) {
            int dotX = statusDotX();
            DaisyGui.round(graphics, dotX, panelY + 9, dotX + 5, panelY + 14,
                    0xFF000000 | SideStatus.color(status), 1);
        }

        // Filter slots, tinted by the side's kind.
        int filterEdge = insert ? DaisyGui.FILTER_EDGE_INSERT : DaisyGui.FILTER_EDGE_PULL;
        if (filterRows > 0) {
            DaisyGui.slotGrid(graphics, column(0), panelY + 21, 9, filterRows, filterEdge);
        }
        // Control row: the upgrade slot (pull sides), a faint ring while it's empty.
        int rowY = controlRowY();
        if (!menu.upgradeParked()) {
            DaisyGui.slot(graphics, column(0), rowY, DaisyGui.SLOT_EDGE);
            if (!menu.slots.get(0).hasItem()) {
                DaisyGui.icon(graphics, column(0) + 5, rowY + 5, DaisyGui.RING, DaisyGui.FAINT);
            }
        } else if (menu.slots.get(0).hasItem()) {
            // Step 67: a parked upgrade (kept from when this side pulled). Dimmed in render(), above the item.
            DaisyGui.slot(graphics, column(0), rowY, DaisyGui.SLOT_EDGE);
        }
        // Divider, then the inventory and the hotbar.
        // No divider since step 47e: the inventory grid's 2 px edge already separates it from the control row.
        int inventoryY = rowY + 24;
        DaisyGui.slotGrid(graphics, column(0), inventoryY, 9, 3, DaisyGui.SLOT_EDGE);
        DaisyGui.slotGrid(graphics, column(0), inventoryY + 58, 9, 1, DaisyGui.SLOT_EDGE);
        drawEntrySelection(graphics);
        if (!menu.hasFilter() && advanced) {
            // Nothing else to show there: the drawer has the settings.
            return;
        }
    }

    /** Use the same row positions as the matching widgets. */
    private void drawDrawerLabels(GuiGraphicsExtractor graphics) {
        int x = drawerX() + DRAWER_PAD;
        int y = panelY + CHANNEL_HEADER;
        var data = root();
        var face = data == null ? null : data.channels(side);
        Component name = preview >= 0 ? Component.translatable("screen.daisychain.channel.add",preview+1)
                : Component.translatable(face != null && face.paused() ? "screen.daisychain.channel.number_short"
                        : "screen.daisychain.channel.number",menu.channel()+1);
        if (copying) {
            name = Component.translatable("screen.daisychain.channel.copy_from",menu.channel()+1);
            boolean same = copyTarget == menu.channel();
            Component message = copyTarget < 0 ? Component.translatable("screen.daisychain.channel.copy_pick")
                    : same ? Component.translatable("screen.daisychain.channel.copy_same")
                    : Component.translatable("screen.daisychain.channel.copy_replace",copyTarget+1);
            DaisyGui.text(graphics,font,message,x,panelY+43,copyTarget < 0 ? DaisyGui.TEXT : DaisyGui.WARN_TEXT);
            if (copyTarget >= 0 && !same) DaisyGui.hline(graphics,x+copyTarget*17,panelY+37,16,DaisyGui.WARN);
        }
        if (naming()) {
            int right = drawerX()+DRAWER_RIGHT;
            DaisyGui.round(graphics,x,panelY+5,right,panelY+18,DaisyGui.FIELD_HOVER,1);
            graphics.fill(x+1,panelY+6,right-1,panelY+17,DaisyGui.SLOT);
        } else {
            DaisyGui.text(graphics,font,name,x,panelY+9,DaisyGui.TEXT);
        }
        for (int i=0; i<8; i++) {
            if (face == null ? i != 0 : (face.enabled() & (1<<i)) == 0) continue;
            boolean input = face == null ? insert : (face.inserts() & (1<<i)) != 0;
            DaisyGui.hline(graphics,x+i*17+2,panelY+35,12,input ? DaisyGui.INSERT : DaisyGui.PULL);
        }
        DaisyGui.hline(graphics,x,y,DRAWER_RIGHT-DRAWER_PAD,DaisyGui.LINE);
        boolean amounts = menu.hasAmounts();
        if (insert) {
            drawerLabel(graphics, "screen.daisychain.drawer.redstone", x, y + SEND_ROW);
            DaisyGui.hline(graphics, x, y + BACK_ROW - 1, DRAWER_RIGHT - DRAWER_PAD, DaisyGui.LINE);
            drawerLabel(graphics, "screen.daisychain.drawer.priority", x, y + BACK_ROW + 2);
            if (amounts) {
                drawerLabel(graphics, "screen.daisychain.drawer.max_stock", x, y + BATCH_ROW);
            }
            return;
        }
        drawerLabel(graphics, "screen.daisychain.drawer.send_to", x, y + SEND_ROW);
        if (evenSplitOnly()) {
            // Step 122: energy always splits evenly, so the row shows that instead of the Near / Far / Robin keys.
            Component even = DaisyGui.styled(Component.translatable("screen.daisychain.even_split"));
            DaisyGui.text(graphics, font, even, drawerX() + DRAWER_RIGHT - DaisyGui.inkWidth(font, even), y + SEND_ROW + 3,
                    DaisyGui.TEXT);
        }
        drawerLabel(graphics, "screen.daisychain.drawer.send_back", x, y + BACK_ROW);
        if (amounts) {
            DaisyGui.hline(graphics, x, y + BATCH_ROW - 3, DRAWER_RIGHT - DRAWER_PAD, DaisyGui.LINE);
            drawerLabel(graphics, "screen.daisychain.drawer.batch", x, y + BATCH_ROW);
            drawerLabel(graphics, "screen.daisychain.drawer.keep", x, y + KEEP_ROW);
            drawerLabel(graphics, "screen.daisychain.drawer.fill", x, y + FILL_ROW);
        }
        drawerLabel(graphics, "screen.daisychain.drawer.interval", x, y + INTERVAL_ROW);
    }

    /** Step 122: energy (energy pipes and the universal pipe's energy tab) has no Send to choice. */
    private boolean evenSplitOnly() {
        return menu.resource() == PipeKind.ENERGY_RES;
    }

    private void drawerLabel(GuiGraphicsExtractor graphics, String key, int x, int rowY) {
        DaisyGui.text(graphics, font, DaisyGui.styled(Component.translatable(key)), x, rowY + 3, DaisyGui.DIM);
    }

    /** No vanilla title or "Inventory" label (spec); just the markers on filter entries. */
    @Override
    protected void extractLabels(GuiGraphicsExtractor graphics, int mouseX, int mouseY) {
        // 26.1 draws labels before the slots, so the badges moved to extractContents (above the item icons).
    }

    @Override
    public void extractContents(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
        super.extractContents(graphics, mouseX, mouseY, partialTick);
        graphics.nextStratum(); // above the item icons and their counts; the carried item still goes on top
        graphics.pose().pushMatrix();
        graphics.pose().translate(leftPos, topPos);
        drawMatchMarkers(graphics);
        graphics.pose().popMatrix();
    }

    /**
     * 26.1: AbstractContainerScreen no longer hands the mouse wheel to its widgets (it only offers it to the
     * hovered slot, for bundles), so the number buttons are asked here.
     */
    @Override
    public boolean mouseScrolled(double mouseX, double mouseY, double scrollX, double scrollY) {
        if (super.mouseScrolled(mouseX, mouseY, scrollX, scrollY)) {
            return true;
        }
        return getChildAt(mouseX, mouseY).filter(child -> child.mouseScrolled(mouseX, mouseY, scrollX, scrollY))
                .isPresent();
    }

    /**
     * The open entry's slot: its own 2 px grid lines are drawn in the side color (step 47e; the earlier ring sat
     * outside the lines and cut into the neighboring slots). Drawn with the background, under the items.
     */
    private void drawEntrySelection(GuiGraphicsExtractor graphics) {
        if (openEntry < 0) {
            return;
        }
        for (int i = 0; i < menu.slots.size(); i++) {
            Slot slot = menu.slots.get(i);
            if (!PullSideMenu.isFilterSlot(i) || PullSideMenu.filterSlotOf(i) != openEntry || !slot.isActive()) {
                continue;
            }
            int x0 = leftPos + slot.x - 2;
            int y0 = topPos + slot.y - 2;
            int x1 = leftPos + slot.x + 18;
            int y1 = topPos + slot.y + 18;
            int color = sideColor();
            graphics.fill(x0, y0, x1, y0 + 2, color);
            graphics.fill(x0, y1 - 2, x1, y1, color);
            graphics.fill(x0, y0 + 2, x0 + 2, y1 - 2, color);
            graphics.fill(x1 - 2, y0 + 2, x1, y1 - 2, color);
            return;
        }
    }

    /**
     * Badges on filter entries (step 47f, replacing the D / # / @ letters and the blue "+"): a 7x7 chip in the side
     * tint with a 5x5 glyph. Top left = how it matches (D = item + data, # = tag, M = mod; plain item matches have
     * none); bottom right = the entry has its own amounts. Only on the slots the current view shows; drawn above the
     * item icons.
     */
    private void drawMatchMarkers(GuiGraphicsExtractor graphics) {
        graphics.pose().pushMatrix();
        for (int i = 0; i < menu.slots.size(); i++) {
            if (!PullSideMenu.isFilterSlot(i)) {
                continue;
            }
            Slot slot = menu.slots.get(i);
            if (!slot.isActive() || !slot.hasItem()) {
                continue;
            }
            ItemStack stack = slot.getItem();
            FilterMatch match = stack.get(ModDataComponents.FILTER_MATCH.get());
            if (match != null) {
                String[] glyph = switch (match.matchMode()) {
                    case DATA -> DaisyGui.BADGE_DATA;
                    case TAG -> DaisyGui.BADGE_TAG;
                    case MOD -> DaisyGui.BADGE_MOD;
                    default -> null;
                };
                if (glyph != null) {
                    drawBadge(graphics, slot.x, slot.y, glyph);
                }
            }
            if (stack.has(ModDataComponents.FILTER_NUMBERS.get())) {
                drawBadge(graphics, slot.x + 9, slot.y + 9, DaisyGui.BADGE_AMOUNTS);
            }
        }
        graphics.pose().popMatrix();
    }

    /** A 7x7 badge (corners rounded 1 px) in the side tint with a 5x5 glyph in the side's light ink. */
    private void drawBadge(GuiGraphicsExtractor graphics, int x, int y, String[] glyph) {
        DaisyGui.round(graphics, x, y, x + 7, y + 7, sideTint(), 1);
        DaisyGui.icon(graphics, x + 1, y + 1, glyph, sideInk());
    }

    /** Opens an entry in the drawer (another one replaces it). */
    private void openEntry(int entry) {
        if (entry < 0 || entry == openEntry) {
            return;
        }
        finishEditingFirst();
        if (minecraft != null) {
            // The slot click is handled here, before any button, so play the button click ourselves (step 47d).
            minecraft.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.UI_BUTTON_CLICK, 1.0F));
        }
        disarmKeys();
        openEntry = entry;
        tagSearchText = "";
        tagPage = 0;
        entryStatusTicks = 0;
        java.util.Arrays.fill(entryLocalTicks, 0);
        pickingTag = entryMatchMode() == MatchMode.TAG;
        rebuildWidgets();
    }

    /** Back, Done, Esc and E: the drawer shows the side's settings again (or goes away in Simple view). */
    private void closeEntry() {
        if (openEntry < 0) {
            return;
        }
        finishEditingFirst();
        openEntry = -1;
        rebuildWidgets();
    }

    /** Menu slot showing entry e (the Advanced page slot, which always holds it), or -1. */
    private int menuIndexOfEntry(int entry) {
        for (int i = 0; i < menu.slots.size(); i++) {
            if (PullSideMenu.isFilterSlot(i) && PullSideMenu.filterSlotOf(i) == entry) {
                return i;
            }
        }
        return -1;
    }

    /** The open entry as the server last synced it (with our display markers), or empty. */
    private ItemStack entryStack() {
        int index = openEntry < 0 ? -1 : menuIndexOfEntry(openEntry);
        return index < 0 ? ItemStack.EMPTY : menu.slots.get(index).getItem();
    }

    /** The entry without our display markers, i.e. the item exactly as it was listed. */
    private static ItemStack plain(ItemStack stack) {
        ItemStack copy = stack.copy();
        copy.remove(ModDataComponents.FILTER_MATCH.get());
        copy.remove(ModDataComponents.FILTER_NUMBERS.get());
        return copy;
    }

    private MatchMode entryMatchMode() {
        FilterMatch match = entryStack().get(ModDataComponents.FILTER_MATCH.get());
        return match == null ? MatchMode.ITEM : match.matchMode();
    }

    private String entryMatchValue() {
        FilterMatch match = entryStack().get(ModDataComponents.FILTER_MATCH.get());
        return match == null ? "" : match.value();
    }

    /** The match key shown as chosen: Tag while a tag is being picked, else the entry's mode. */
    private MatchMode shownMatch() {
        return pickingTag ? MatchMode.TAG : entryMatchMode();
    }

    /** The match keys this filter's entries have, left to right. */
    private MatchMode[] modeOrder() {
        return menu.isChemical() ? CHEMICAL_MODE_ORDER : MODE_ORDER;
    }

    /** Lang key part for a match key: fluid pipes say Fluid instead of Item, chemical filters Chemical. */
    private String modeKey(MatchMode mode) {
        if (menu.isChemical() && mode == MatchMode.ITEM) {
            return "chemical";
        }
        if (menu.isFluid() && mode == MatchMode.ITEM) {
            return "fluid";
        }
        if (menu.isFluid() && mode == MatchMode.DATA) {
            return "fluid_data";
        }
        return mode.key();
    }

    /** Builds the entry's widgets (called from init while an entry is open). */
    private void initEntry() {
        int dx = drawerX();
        int y = panelY;
        ItemStack entry = plain(entryStack());
        // Tags: the entry's own (shown first) and every tag of its kind (searched by typing).
        List<String> own = new ArrayList<>();
        List<String> all = new ArrayList<>();
        SimpleFluidContent fluid = FluidGhost.contentOf(entry);
        Identifier chemical = ChemicalGhost.idOf(entry);
        if (chemical != null) {
            own.addAll(Chemicals.tagsOf(chemical));
            all.addAll(Chemicals.allTagNames());
        } else if (fluid != null) {
            fluid.getFluidHolder().tags().forEach(tag -> own.add(tag.location().toString()));
            BuiltInRegistries.FLUID.listTagIds().forEach(tag -> all.add(tag.location().toString()));
        } else {
            entry.tags().forEach(tag -> own.add(tag.location().toString()));
            BuiltInRegistries.ITEM.listTagIds().forEach(tag -> all.add(tag.location().toString()));
        }
        Collections.sort(own);
        Collections.sort(all);
        entryOwnTags = own;
        allTags = all;

        // Header: back key at (7,5); the item and its name are drawn in drawEntry.
        entryBackKey = addRenderableWidget(DaisyKey.small(dx + DRAWER_PAD, y + 5, 13, 13, () -> DaisyGui.BACK,
                () -> DaisyGui.TEXT, this::closeEntry));
        entryBackKey.setTooltip(Tooltip.create(Component.translatable("screen.daisychain.entry.back")));
        // Match by: four keys filling x 7-143 at y 25, 1 px apart. Each is its text + 8, and the room left over is
        // shared out evenly (the design scripts' rule), so the row ends exactly at x 143.
        MatchMode[] order = modeOrder();
        java.util.Arrays.fill(matchKeys, null);
        Component[] matchLabels = new Component[order.length];
        int[] matchWidths = new int[order.length];
        int used = order.length - 1;
        for (int i = 0; i < order.length; i++) {
            matchLabels[i] = DaisyGui.styled(Component.translatable("screen.daisychain.entry.match." + modeKey(order[i])));
            matchWidths[i] = DaisyGui.inkWidth(font, matchLabels[i]) + 8;
            used += matchWidths[i];
        }
        int extra = Math.max(0, DRAWER_RIGHT - DRAWER_PAD - used);
        int keyX = dx + DRAWER_PAD;
        for (int i = 0; i < order.length; i++) {
            MatchMode mode = order[i];
            Component label = matchLabels[i];
            int keyWidth = matchWidths[i] + extra / order.length + (i < extra % order.length ? 1 : 0);
            matchKeys[i] = addRenderableWidget(DaisyKey.text(keyX, y + 25, keyWidth, ROW_HEIGHT,
                    () -> label, () -> shownMatch() == mode, sideTint(), sideInk(), () -> chooseMode(mode)));
            keyX += keyWidth + 1;
        }
        // Tag list: three rows, then the search box, the page text and the arrows.
        for (int i = 0; i < TAG_ROWS; i++) {
            tagRows[i] = addRenderableWidget(new TagRow(dx + DRAWER_PAD, y + 42 + i * 14, i));
        }
        tagSearch = addRenderableWidget(new EditBox(font, dx + DRAWER_PAD + 4, y + 87, SEARCH_WIDTH - 8, 9,
                Component.translatable("screen.daisychain.entry.search")));
        tagSearch.setBordered(false);
        tagSearch.setMaxLength(256);
        tagSearch.setHint(DaisyGui.styled(Component.translatable("screen.daisychain.entry.search"))
                .withStyle(style -> style.withColor(DaisyGui.FAINT & 0xFFFFFF)));
        tagSearch.setValue(tagSearchText);
        tagSearch.setResponder(text -> {
            tagSearchText = text;
            tagPage = 0;
            filterTags();
            refreshEntry();
        });
        tagPrevKey = addRenderableWidget(DaisyKey.small(dx + 116, y + 84, 13, 13, () -> DaisyGui.ARROW_LEFT,
                () -> DaisyGui.TEXT, () -> turnTagPage(-1)));
        tagPrevKey.setTooltip(Tooltip.create(Component.translatable("screen.daisychain.entry.previous_page")));
        tagNextKey = addRenderableWidget(DaisyKey.small(dx + 130, y + 84, 13, 13, () -> DaisyGui.ARROW_RIGHT,
                () -> DaisyGui.TEXT, () -> turnTagPage(1)));
        tagNextKey.setTooltip(Tooltip.create(Component.translatable("screen.daisychain.entry.next_page")));
        filterTags();

        // The entry's own amounts at y 110 / 127 / 144 (insert entries: Max stock only, stored as FILL).
        java.util.Arrays.fill(entryFields, null);
        java.util.Arrays.fill(entryResetKeys, null);
        if (entryAmounts()) {
            int[] rows = insert ? new int[] {ItemFilter.FILL} : new int[] {ItemFilter.BATCH, ItemFilter.KEEP, ItemFilter.FILL};
            for (int r = 0; r < rows.length; r++) {
                int which = rows[r];
                int rowY = y + 110 + r * 17;
                entryFields[which] = addRenderableWidget(new NumberButton(dx + ENTRY_FIELD_RIGHT - FIELD_WIDTH, rowY,
                        FIELD_WIDTH, ROW_HEIGHT,
                        (direction, big, jump) -> adjustEntryNumber(which, direction, big, jump),
                        () -> requestEditing(ENTRY_EDIT + which, entryFields[which]))
                        .flat(() -> entryText[which], () -> entryColor(which), () -> false));
                entryResetKeys[which] = addRenderableWidget(DaisyKey.small(dx + ENTRY_FIELD_RIGHT + 1, rowY, 13, 13,
                        () -> DaisyGui.CROSS, () -> DaisyGui.WARN_TEXT, () -> sendEntryNumber(which, ItemFilter.UNSET)));
                entryResetKeys[which].setTooltip(Tooltip.create(Component.translatable("screen.daisychain.entry_reset")));
            }
        }
        if (!advanced && menu.hasAmounts()) {
            // Simple view (step 47g): amounts live in Advanced; this key goes there with the entry still open. Its dot
            // says the entry already has amounts of its own.
            Component label = DaisyGui.styled(Component.translatable("screen.daisychain.entry.open_advanced"));
            int keyWidth = DaisyGui.inkWidth(font, label) + 12; // 4 px more so the dot has its own room (step 47h)
            DaisyKey openAdvanced = addRenderableWidget(DaisyKey.text(dx + DRAWER_RIGHT - keyWidth, y + 110, keyWidth,
                    ROW_HEIGHT, () -> label, () -> false, sideTint(), sideInk(), this::toggleAdvanced)
                    .withDot(this::entryHasOwnAmounts, sideColor()));
            openAdvanced.setTooltip(Tooltip.create(Component.translatable("screen.daisychain.entry.open_advanced_help")));
        }
        Component done = DaisyGui.styled(CommonComponents.GUI_DONE);
        addRenderableWidget(DaisyKey.text(dx + 99, y + drawerHeight - 20, 44, ROW_HEIGHT, () -> done, () -> true,
                DaisyGui.ON, DaisyGui.ON_INK, this::closeEntry));
    }

    /** Every tick while an entry is open: close it if it was removed, count down, refresh what's shown. */
    private void tickEntry() {
        if (openEntry < 0) {
            return;
        }
        if (entryStack().isEmpty()) {
            closeEntry(); // removed (Shift+click, Clear filter, another player)
            return;
        }
        for (int i = 0; i < 3; i++) {
            if (entryLocalTicks[i] > 0) {
                entryLocalTicks[i]--;
            }
        }
        if (entryStatusTicks > 0) {
            entryStatusTicks--;
        }
        refreshEntry();
    }

    /** Updates the entry widgets' state, visibility and tooltips. Does nothing while no entry is open. */
    private void refreshEntry() {
        if (openEntry < 0 || entryBackKey == null) {
            return;
        }
        ItemStack entry = plain(entryStack());
        boolean hasData = ItemFilter.hasData(entry);
        MatchMode[] order = modeOrder();
        for (int i = 0; i < order.length; i++) {
            matchKeys[i].active = order[i] != MatchMode.DATA || hasData;
            matchKeys[i].setTooltip(Tooltip.create(matchHelp(order[i], entry, hasData)));
        }
        int pages = tagPages();
        tagPage = Math.min(tagPage, pages - 1);
        for (int i = 0; i < TAG_ROWS; i++) {
            String tag = tagRows[i].tag();
            tagRows[i].visible = pickingTag && tag != null;
            boolean cut = tag != null && font.width(DaisyGui.styled("#" + tag)) > tagRows[i].getWidth() - 10;
            tagRows[i].setTooltip(cut ? Tooltip.create(Component.literal("#" + tag)) : null);
        }
        if (!pickingTag) {
            unfocusSearch();
        }
        tagSearch.visible = pickingTag;
        tagPrevKey.visible = pickingTag;
        tagNextKey.visible = pickingTag;
        tagPrevKey.active = tagPage > 0;
        tagNextKey.active = tagPage < pages - 1;
        refreshEntryNumbers();
    }

    /** What a match key does, for its tooltip. */
    private Component matchHelp(MatchMode mode, ItemStack entry, boolean hasData) {
        String kind = menu.isFluid() ? "fluid" : menu.isChemical() ? "chemical" : "item";
        return switch (mode) {
            case ITEM -> Component.translatable("screen.daisychain.matches." + kind);
            case DATA -> hasData ? Component.translatable("screen.daisychain.matches." + (menu.isFluid() ? "fluid_data" : "data"))
                    : Component.translatable("screen.daisychain.no_data");
            case TAG -> entryMatchMode() == MatchMode.TAG
                    ? Component.translatable("screen.daisychain.matches.tag", entryMatchValue())
                    : Component.translatable("screen.daisychain.entry.pick_tag");
            case MOD -> Component.translatable("screen.daisychain.matches.mod", ItemFilter.modOf(entry));
        };
    }

    /** One line (wrapped) saying what the entry matches right now, shown where the tag list goes. */
    private Component describeEntry() {
        MatchMode mode = entryMatchMode();
        return switch (mode) {
            case TAG -> Component.translatable("screen.daisychain.matches.tag", entryMatchValue());
            case MOD -> Component.translatable("screen.daisychain.matches.mod", entryMatchValue());
            default -> matchHelp(mode, ItemStack.EMPTY, true);
        };
    }

    private void chooseMode(MatchMode mode) {
        if (mode == MatchMode.TAG) {
            if (!pickingTag) {
                pickingTag = true;
                tagPage = 0;
                filterTags();
            }
            refreshEntry();
            return;
        }
        sendMatch(mode, "");
    }

    private void applyTag(String tag) {
        String id = tag.startsWith("#") ? tag.substring(1) : tag;
        if (Collections.binarySearch(allTags, id) < 0) {
            setEntryStatus("screen.daisychain.entry.unknown_tag");
            return;
        }
        unfocusSearch();
        sendMatch(MatchMode.TAG, id);
    }

    private void sendMatch(MatchMode mode, String value) {
        if (mode == entryMatchMode() && (mode != MatchMode.TAG || value.equals(entryMatchValue()))) {
            if (mode != MatchMode.TAG) {
                pickingTag = false; // e.g. Tag was clicked, then the current mode again: leave tag picking
            }
            refreshEntry();
            return; // already set
        }
        if (isDuplicate(mode, value)) {
            setEntryStatus("screen.daisychain.entry.duplicate");
            return;
        }
        entryStatusTicks = 0;
        if (mode != MatchMode.TAG) {
            pickingTag = false;
        }
        ClientPacketDistributor.sendToServer(new SetFilterMatchPayload(menu.containerId,
                (byte) openEntry, (byte) mode.id(), value));
        refreshEntry();
    }

    /** Same rule as the server: another entry already matches exactly the same things. */
    private boolean isDuplicate(MatchMode mode, String value) {
        ItemStack mine = plain(entryStack());
        for (int i = 0; i < menu.slots.size(); i++) {
            if (!PullSideMenu.isFilterSlot(i) || PullSideMenu.filterSlotOf(i) == openEntry) {
                continue;
            }
            ItemStack other = menu.slots.get(i).getItem();
            if (other.isEmpty()) {
                continue;
            }
            FilterMatch match = other.get(ModDataComponents.FILTER_MATCH.get());
            MatchMode otherMode = match == null ? MatchMode.ITEM : match.matchMode();
            if (otherMode != mode) {
                continue;
            }
            boolean same = switch (mode) {
                case ITEM -> other.is(mine.getItem()) && sameFluidOrItem(other, mine);
                case DATA -> ItemStack.isSameItemSameComponents(plain(other), mine);
                case TAG -> match != null && match.value().equals(value);
                case MOD -> ItemFilter.unitsOf(other) == ItemFilter.unitsOf(mine)
                        && ItemFilter.modOf(other).equals(ItemFilter.modOf(mine));
            };
            if (same) {
                return true;
            }
        }
        return false;
    }

    /** Item entries: always true (same item). Fluid entries: the same fluid. Chemical entries: the same chemical. */
    private static boolean sameFluidOrItem(ItemStack other, ItemStack mine) {
        if (ChemicalGhost.isGhost(mine)) {
            return ChemicalGhost.sameChemical(other, mine);
        }
        SimpleFluidContent a = FluidGhost.contentOf(other);
        SimpleFluidContent b = FluidGhost.contentOf(mine);
        return a == null || b == null || a.getFluid() == b.getFluid();
    }

    private void setEntryStatus(String key) {
        entryStatus = DaisyGui.styled(Component.translatable(key));
        entryStatusTicks = 60;
    }

    /** The tags to list: the entry's own while the search is empty, else every tag containing what's typed. */
    private void filterTags() {
        String text = tagSearchText.trim().toLowerCase(Locale.ROOT);
        if (text.startsWith("#")) {
            text = text.substring(1);
        }
        if (text.isEmpty()) {
            shownTags = entryOwnTags;
        } else {
            List<String> matching = new ArrayList<>();
            for (String tag : allTags) {
                if (tag.contains(text)) {
                    matching.add(tag);
                }
            }
            shownTags = matching;
        }
        tagPage = Math.min(tagPage, tagPages() - 1);
    }

    private int tagPages() {
        return Math.max(1, (shownTags.size() + TAG_ROWS - 1) / TAG_ROWS);
    }

    private void turnTagPage(int step) {
        tagPage = Math.max(0, Math.min(tagPages() - 1, tagPage + step));
        refreshEntry();
    }

    // ---- the entry's own numbers

    /** True when the open entry has any amount of its own (the server marks it with the filter_numbers component). */
    private boolean entryHasOwnAmounts() {
        return entryStack().has(ModDataComponents.FILTER_NUMBERS.get());
    }

    /** The entry's own number as last confirmed by the server, or ItemFilter.UNSET. */
    private int syncedEntryNumber(int which) {
        FilterNumbers numbers = entryStack().get(ModDataComponents.FILTER_NUMBERS.get());
        return numbers == null ? ItemFilter.UNSET : numbers.get(which);
    }

    /** What to show and build on: a just-clicked value for a second, else the server's. */
    private int entryNumber(int which) {
        return entryLocalTicks[which] > 0 ? entryLocalValue[which] : syncedEntryNumber(which);
    }

    /** The side's value, used while the entry has none of its own. Batch: 0 = Max. */
    private int entrySideValue(int which) {
        return sideNumber(insert ? PipeDataBlockEntity.SETTING_MAX_STOCK : ENTRY_SETTINGS[which]);
    }

    /** Faint = follows the side (or the side is in Blacklist mode, where entry amounts don't apply). */
    private int entryColor(int which) {
        return filterDenies() || entryNumber(which) == ItemFilter.UNSET ? DaisyGui.FAINT : DaisyGui.TEXT;
    }

    /** Same controls as the side's fields. Starting from the side's value when the entry has none of its own. */
    private void adjustEntryNumber(int which, int direction, boolean big, boolean jump) {
        int current = entryNumber(which);
        int base = current == ItemFilter.UNSET ? entrySideValue(which) : current;
        PipeKind kind = menu.resourceKind();
        int step = big ? kind.bigStep() : kind.smallStep();
        int next;
        if (which == ItemFilter.BATCH && !insert) {
            int max = sideTierAmount();
            int effective = base == 0 ? max : Math.min(base, max);
            if (jump) {
                next = direction > 0 ? 0 : 1;
            } else {
                long wanted = (long) effective + (long) direction * step;
                next = wanted >= max ? 0 : (int) Math.max(Math.min(kind.smallStep(), max), wanted);
            }
        } else if (jump) {
            next = direction > 0 ? kind.maxStock() : 0;
        } else {
            next = (int) Math.max(0L, Math.min(kind.maxStock(), (long) base + (long) direction * step));
        }
        if (next != current) {
            sendEntryNumber(which, next);
        }
    }

    private void sendEntryNumber(int which, int value) {
        if (openEntry < 0 || value == entryNumber(which)) {
            return;
        }
        entryLocalValue[which] = value;
        entryLocalTicks[which] = 20;
        ClientPacketDistributor.sendToServer(new SetFilterNumberPayload(menu.containerId,
                (byte) openEntry, (byte) which, value));
        refreshEntryNumbers();
    }

    /** The number the typing box starts with. */
    private int entryEditValue(int which) {
        int value = entryNumber(which);
        if (value == ItemFilter.UNSET) {
            value = entrySideValue(which);
        }
        if (which == ItemFilter.BATCH && !insert) {
            int max = sideTierAmount();
            value = value == 0 ? max : Math.min(value, max);
        }
        return value;
    }

    /** A typed number for the entry. Batch: 0 or at/above the upgrade's amount = Max. */
    private void applyTypedEntry(int which, long value) {
        int next;
        if (which == ItemFilter.BATCH && !insert) {
            int max = sideTierAmount();
            next = value <= 0 || value >= max ? 0 : (int) value;
        } else {
            next = (int) Math.max(0, Math.min(menu.resourceKind().maxStock(), value));
        }
        sendEntryNumber(which, next);
    }

    /**
     * The entry's own amounts show in Advanced view only: Simple view hides every amount, and its shorter panel holds
     * just the matching part (step 47b). Amounts set in Advanced still apply, and the Advanced key shows its dot.
     */
    private boolean entryAmounts() {
        return advanced && menu.hasAmounts();
    }

    private void refreshEntryNumbers() {
        if (openEntry < 0 || !entryAmounts()) {
            return;
        }
        boolean deny = filterDenies();
        int max = sideTierAmount();
        for (int which = 0; which < 3; which++) {
            NumberButton field = entryFields[which];
            if (field == null) {
                continue;
            }
            int own = entryNumber(which);
            int value = own == ItemFilter.UNSET ? entrySideValue(which) : own;
            boolean batch = which == ItemFilter.BATCH && !insert;
            entryText[which] = batch
                    ? (value == 0 || value >= max
                            ? DaisyGui.styled(Component.translatable("screen.daisychain.field.max", maxFieldAmount(max)))
                            : fieldAmount(value))
                    : value == 0 ? DaisyGui.styled(Component.translatable("screen.daisychain.off")) : fieldAmount(value);
            if (field != editingButton) {
                field.active = !deny;
            }
            entryResetKeys[which].active = !deny && own != ItemFilter.UNSET;
            boolean shortened = (!batch || value != 0) && isShortened(value);
            field.setTooltip(fieldTooltip(deny ? Component.translatable("screen.daisychain.entry_allow_only") : null,
                    insert ? "screen.daisychain.entry_stock_help" : "screen.daisychain.entry_numbers_help", false,
                    shortened ? amount(value) : null));
        }
        layoutFields(drawerX() + ENTRY_FIELD_RIGHT, insert ? new String[] {"screen.daisychain.drawer.max_stock"}
                : ENTRY_LABELS, entryText, entryFields);
    }

    /** Text cut to fit maxWidth (with "..."), in the GUI font. */
    private Component fitted(Component text, int maxWidth) {
        Component styled = DaisyGui.styled(text);
        if (font.width(styled) <= maxWidth) {
            return styled;
        }
        String plainText = text.getString();
        while (!plainText.isEmpty() && font.width(DaisyGui.styled(plainText + "...")) > maxWidth) {
            plainText = plainText.substring(0, plainText.length() - 1);
        }
        return DaisyGui.styled(plainText + "...");
    }

    /** The parts of the entry drawer that aren't widgets (drawn under them). */
    private void drawEntry(GuiGraphicsExtractor graphics) {
        int dx = drawerX();
        int y = panelY;
        ItemStack entry = plain(entryStack());
        // Header: the entry 13x13 at (24,5), its name at x 42 (caps on y 8).
        graphics.pose().pushMatrix();
        graphics.pose().translate(dx + 24, y + 5);
        graphics.pose().scale(13 / 16.0F, 13 / 16.0F);
        if (FluidGhost.isGhost(entry)) {
            FluidRender.drawFluid(graphics, FluidGhost.contentOf(entry), 0, 0);
        } else if (ChemicalGhost.isGhost(entry)) {
            ChemicalRender.drawChemical(graphics, ChemicalGhost.idOf(entry), 0, 0);
        } else {
            graphics.fakeItem(entry, 0, 0);
        }
        graphics.pose().popMatrix();
        DaisyGui.text(graphics, font, fitted(entry.getHoverName(), DRAWER_RIGHT - 42), dx + 42, y + 8, DaisyGui.TEXT);

        if (pickingTag) {
            // Search box frame (the text box sits inside it), "no tags", and the page text left of the arrows.
            int border = searchFocused() ? DaisyGui.FIELD_HOVER : DaisyGui.FIELD_BORDER;
            int sx = dx + DRAWER_PAD;
            DaisyGui.round(graphics, sx, y + 84, sx + SEARCH_WIDTH, y + 97, border, 1);
            graphics.fill(sx + 1, y + 85, sx + SEARCH_WIDTH - 1, y + 96, DaisyGui.SLOT);
            if (shownTags.isEmpty()) {
                DaisyGui.text(graphics, font, DaisyGui.styled(Component.translatable("screen.daisychain.no_tags")),
                        sx + 4, y + 45, DaisyGui.FAINT);
            }
            Component pageText = DaisyGui.styled((tagPage + 1) + "/" + tagPages());
            DaisyGui.text(graphics, font, pageText, dx + 113 - DaisyGui.inkWidth(font, pageText), y + 87, DaisyGui.FAINT);
        } else {
            int lineY = y + 45;
            for (FormattedCharSequence line : font.split(DaisyGui.styled(describeEntry()), DRAWER_RIGHT - DRAWER_PAD)) {
                graphics.text(font, line, dx + DRAWER_PAD, lineY + DaisyGui.TEXT_SHIFT, DaisyGui.DIM, false);
                lineY += 12;
            }
        }

        if (!advanced && menu.hasAmounts()) {
            // Simple view: a row saying where the amounts are (the key on its right opens Advanced).
            DaisyGui.hline(graphics, dx + DRAWER_PAD, y + 103, DRAWER_RIGHT - DRAWER_PAD, DaisyGui.LINE);
            boolean own = entryHasOwnAmounts();
            DaisyGui.text(graphics, font, DaisyGui.styled(Component.translatable(own ? "screen.daisychain.entry.amounts_set"
                    : "screen.daisychain.entry.amounts")), dx + DRAWER_PAD, y + 113, own ? DaisyGui.TEXT : DaisyGui.DIM);
        }
        if (entryAmounts()) {
            DaisyGui.hline(graphics, dx + DRAWER_PAD, y + 103, DRAWER_RIGHT - DRAWER_PAD, DaisyGui.LINE);
            if (insert) {
                drawerLabel(graphics, "screen.daisychain.drawer.max_stock", dx + DRAWER_PAD, y + 110);
            } else {
                for (int r = 0; r < 3; r++) {
                    drawerLabel(graphics, ENTRY_LABELS[r], dx + DRAWER_PAD, y + 110 + r * 17);
                }
            }
        }
        // Bottom left, beside Done: a short message after a refused change, or why the amounts are faint.
        if (entryStatusTicks > 0) {
            DaisyGui.text(graphics, font, entryStatus, dx + DRAWER_PAD, y + drawerHeight - 17, DaisyGui.WARN_TEXT);
        } else if (entryAmounts() && filterDenies()) {
            DaisyGui.text(graphics, font, DaisyGui.styled(Component.translatable("screen.daisychain.entry.whitelist_only")),
                    dx + DRAWER_PAD, y + drawerHeight - 17, DaisyGui.DIM);
        }
    }

    /**
     * One row of the tag list: the chosen tag gets the key fill, a 1 px bar in the side color on its left and bright
     * text; the others are dim (spec 5.3 / design script).
     */
    private final class TagRow extends AbstractButton {
        private final int row;

        TagRow(int x, int y, int row) {
            super(x, y, DRAWER_RIGHT - DRAWER_PAD, ROW_HEIGHT, Component.empty());
            this.row = row;
        }

        /** The tag this row shows on the current page, or null. */
        @Nullable
        String tag() {
            int index = tagPage * TAG_ROWS + row;
            return index < shownTags.size() ? shownTags.get(index) : null;
        }

        @Override
        public void onPress(InputWithModifiers input) {
            String tag = tag();
            if (tag != null) {
                applyTag(tag);
            }
        }

        @Override
        protected void extractContents(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float partialTick) {
            String tag = tag();
            if (tag == null) {
                return;
            }
            int x = getX();
            int y = getY();
            boolean chosen = entryMatchMode() == MatchMode.TAG && tag.equals(entryMatchValue());
            if (chosen || isHovered()) {
                DaisyGui.round(graphics, x, y, x + width, y + height, chosen ? DaisyGui.KEY : DaisyGui.KEY_HOVER, 1);
            }
            if (chosen) {
                graphics.fill(x, y + 1, x + 1, y + height - 1, sideColor());
            }
            DaisyGui.text(graphics, PullSideScreen.this.font, fitted(Component.literal("#" + tag), width - 10),
                    x + 5, y + 3, chosen || isHovered() ? DaisyGui.TEXT : DaisyGui.DIM);
        }

        @Override
        protected void updateWidgetNarration(NarrationElementOutput output) {
            defaultButtonNarrationText(output);
        }
    }

    /** The older light gray bevel panel (still used by the Pipe sides screen until step 48). */
    static void drawPanel(GuiGraphicsExtractor graphics, int x, int y, int width, int height) {
        graphics.fill(x, y, x + width, y + height, 0xFF000000);
        graphics.fill(x + 1, y + 1, x + width - 1, y + height - 1, 0xFFC6C6C6);
        graphics.fill(x + 1, y + 1, x + width - 2, y + 3, 0xFFFFFFFF);
        graphics.fill(x + 1, y + 1, x + 3, y + height - 2, 0xFFFFFFFF);
        graphics.fill(x + 3, y + height - 3, x + width - 1, y + height - 1, 0xFF555555);
        graphics.fill(x + width - 3, y + 3, x + width - 1, y + height - 1, 0xFF555555);
    }
}
