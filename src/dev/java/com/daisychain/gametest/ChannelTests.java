package com.daisychain.gametest;

import com.daisychain.Daisychain;
import com.daisychain.block.BasePipeBlock;
import com.daisychain.block.Distribution;
import com.daisychain.block.PipeDataBlockEntity;
import com.daisychain.block.PipeKind;
import com.daisychain.config.DaisychainConfig;
import com.daisychain.menu.PullSideMenu;
import com.daisychain.network.NetworkManager;
import com.daisychain.network.SideStatus;
import com.daisychain.registry.ModBlocks;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

import java.util.List;

@GameTestHolder(Daisychain.MOD_ID)
@PrefixGameTestTemplate(false)
public final class ChannelTests {
    private static final Direction WEST = Direction.WEST, EAST = Direction.EAST;

    private static com.daisychain.block.PipeDataBlockEntity line(GameTestHelper h) {
        h.setBlock(new BlockPos(1,1,2), Blocks.BARREL.defaultBlockState());
        h.setBlock(new BlockPos(3,1,2), Blocks.BARREL.defaultBlockState());
        BlockPos p = new BlockPos(2,1,2);
        h.setBlock(p, ModBlocks.ITEM_PIPE.get().defaultBlockState());
        BlockPos abs = h.absolutePos(p);
        BasePipeBlock.refreshArms(h.getLevel(), abs);
        BasePipeBlock.setPullSidesForTest(h.getLevel(), abs, 1 << WEST.get3DDataValue());
        return (com.daisychain.block.PipeDataBlockEntity) h.getLevel().getBlockEntity(abs);
    }

    private static net.minecraft.world.Container barrel(GameTestHelper h, int x) {
        return (net.minecraft.world.Container) h.getLevel().getBlockEntity(h.absolutePos(new BlockPos(x,1,2)));
    }

    private static net.minecraft.server.level.ServerPlayer editor(GameTestHelper h, BlockPos pos) {
        var player = net.neoforged.neoforge.common.util.FakePlayerFactory.get(h.getLevel(),
                new com.mojang.authlib.GameProfile(java.util.UUID.randomUUID(),"channel_test"));
        player.getAbilities().mayBuild = true;
        player.setPos(pos.getX(),pos.getY(),pos.getZ());
        return player;
    }

    private static PullSideMenu firstMenu(net.minecraft.world.entity.player.Player player,
            PipeDataBlockEntity pipe, Direction side, boolean insert) throws ReflectiveOperationException {
        var ctor = PullSideMenu.class.getDeclaredConstructor(int.class,net.minecraft.world.entity.player.Inventory.class,
                BlockPos.class,Direction.class,boolean.class,PipeKind.class,int.class,PipeDataBlockEntity.class,int.class);
        ctor.setAccessible(true);
        var menu = ctor.newInstance(1,player.getInventory(),pipe.getBlockPos(),side,insert,pipe.kind(),PipeKind.ITEMS,pipe,0);
        menu.setView(false);
        return menu;
    }

    @GameTest(template="empty",timeoutTicks=90)
    public static void channelIndependentRoundRobin(GameTestHelper h) {
        var pipe = line(h);
        var north = new BlockPos(2,1,1);
        h.setBlock(north,Blocks.BARREL.defaultBlockState());
        BasePipeBlock.refreshArms(h.getLevel(),pipe.getBlockPos());
        pipe.setUpgradeLevel(WEST,5);
        pipe.configureChannel(WEST,1,false,true,false);
        pipe.configureChannel(EAST,1,true,true,false);
        pipe.configureChannel(Direction.NORTH,1,true,true,false);
        // Aggregate counts can look balanced even when each channel always feeds the same barrel.
        var items = List.of(Items.STONE,Items.COAL);
        for (int i=0; i<2; i++) {
            var rule = pipe.channels(WEST).rule(i);
            rule.applySetting(WEST,PipeDataBlockEntity.SETTING_DISTRIBUTION,Distribution.ROUND_ROBIN.ordinal(),0);
            rule.applySetting(WEST,PipeDataBlockEntity.SETTING_BATCH,1,0);
            rule.setFilterEntry(WEST,0,new ItemStack(items.get(i)),false,0);
            barrel(h,1).setItem(i,new ItemStack(items.get(i),16));
        }
        h.runAfterDelay(50,()->{
            var other = (net.minecraft.world.Container) h.getLevel().getBlockEntity(h.absolutePos(north));
            for (var item : items) {
                int a = barrel(h,3).countItem(item), b = other.countItem(item);
                h.assertTrue(a==8 && b==8,"Round robin for "+item+" split "+a+" / "+b);
            }
            h.succeed();
        });
    }

    @GameTest(template="empty",timeoutTicks=140)
    public static void channelEmptyWait(GameTestHelper h) {
        checkRetry(h,false);
    }

    @GameTest(template="empty",timeoutTicks=140)
    public static void channelBlockedWait(GameTestHelper h) {
        checkRetry(h,true);
    }

    private static void checkRetry(GameTestHelper h, boolean blocked) {
        var pipe = line(h);
        var source = pipe.getBlockPos().west();
        var attempts = new java.util.ArrayList<Long>();
        var inventory = new net.neoforged.neoforge.items.ItemStackHandler(1) {
            @Override public ItemStack extractItem(int slot, int amount, boolean simulate) {
                if (simulate) attempts.add(h.getLevel().getGameTime());
                return super.extractItem(slot,amount,simulate);
            }
        };
        SwitchableInventory.setHandler(source,inventory);
        h.setBlock(new BlockPos(1,1,2),Blocks.ENCHANTING_TABLE.defaultBlockState());
        if (blocked) {
            inventory.setStackInSlot(0,new ItemStack(Items.STONE,64));
            var target = barrel(h,3);
            for (int i=0; i<target.getContainerSize(); i++) target.setItem(i,new ItemStack(Items.COAL,64));
        }
        pipe.setUpgradeLevel(WEST,5);
        pipe.configureChannel(WEST,1,false,true,false);
        pipe.configureChannel(WEST,0,false,false,false);
        pipe.configureChannel(EAST,1,true,true,false);
        h.runAfterDelay(100,()->{
            SwitchableInventory.set(source,false);
            int wait = blocked ? Math.max(DaisychainConfig.BLOCKED_WAIT_TICKS.getAsInt(),
                    DaisychainConfig.MAX_IDLE_BACKOFF.getAsInt()) : DaisychainConfig.MAX_EMPTY_WAIT_TICKS.getAsInt();
            int n = attempts.size();
            h.assertTrue(n>=3 && attempts.get(n-1)-attempts.get(n-2)==wait
                    && attempts.get(n-2)-attempts.get(n-3)==wait,"Expected "+wait+" ticks between retries, got "+attempts);
            h.succeed();
        });
    }

    private static boolean stuck(GameTestHelper h, PipeDataBlockEntity pipe, int status) {
        return NetworkManager.get(h.getLevel()).stuckSides(0).stream().anyMatch(s -> s.pos().equals(pipe.getBlockPos())
                && s.side()==WEST && (status<0 || s.status()==status));
    }

    @GameTest(template="empty",timeoutTicks=80)
    public static void channelPulseBypassesFailedRetry(GameTestHelper h) {
        var pipe = line(h);
        pipe.configureChannel(WEST,1,false,true,false);
        pipe.configureChannel(WEST,0,false,false,false);
        pipe.configureChannel(EAST,1,true,true,false);
        var rule = pipe.channels(WEST).rule(1);
        rule.applySetting(WEST,PipeDataBlockEntity.SETTING_REDSTONE,
                com.daisychain.block.RedstoneMode.PULSE.ordinal(),PipeKind.ITEMS);
        rule.applySetting(WEST,PipeDataBlockEntity.SETTING_BATCH,1,PipeKind.ITEMS);
        var signal = new BlockPos(2,2,2);
        h.runAfterDelay(10,()->h.setBlock(signal,Blocks.REDSTONE_BLOCK.defaultBlockState()));
        h.runAfterDelay(14,()->{
            h.setBlock(signal,Blocks.AIR.defaultBlockState());
            barrel(h,1).setItem(0,new ItemStack(Items.STONE,8));
        });
        h.runAfterDelay(18,()->h.setBlock(signal,Blocks.REDSTONE_BLOCK.defaultBlockState()));
        h.runAfterDelay(25,()->{
            h.assertTrue(barrel(h,3).countItem(Items.STONE)==1,"A failed attempt delayed the next pulse");
            h.succeed();
        });
    }

    @GameTest(template="empty",timeoutTicks=120)
    public static void channelStuckAndResolved(GameTestHelper h) {
        var pipe = line(h);
        pipe.setUpgradeLevel(WEST,5);
        pipe.configureChannel(WEST,1,false,true,false);
        pipe.configureChannel(WEST,0,false,false,false);
        barrel(h,1).setItem(0,new ItemStack(Items.STONE,64));
        h.runAfterDelay(20,()->{
            h.assertTrue(stuck(h,pipe,SideStatus.NO_DESTINATION),"Unmatched channel missing from stuck list");
            pipe.configureChannel(EAST,1,true,true,false);
            var target = barrel(h,3);
            for (int i=0; i<target.getContainerSize(); i++) target.setItem(i,new ItemStack(Items.COAL,64));
        });
        // Editing another face wakes this one but must not restart its waiting time.
        h.runAfterDelay(45,()->pipe.configureChannel(EAST,2,true,false,false));
        h.runAfterDelay(55,()->{
            h.assertTrue(stuck(h,pipe,SideStatus.WAITING),"Full destination missing from stuck list");
            h.assertTrue(NetworkManager.get(h.getLevel()).stuckSides(20).stream()
                    .anyMatch(s -> s.pos().equals(pipe.getBlockPos()) && s.side()==WEST),
                    "Unrelated edit reset the blocked channel's waiting time");
            pipe.channels(WEST).togglePause();
            h.assertFalse(stuck(h,pipe,-1),"Paused channel still stuck");
            pipe.channels(WEST).togglePause();
        });
        h.runAfterDelay(75,()->{
            h.assertTrue(stuck(h,pipe,SideStatus.WAITING),"Resumed blocked channel missing");
            barrel(h,3).clearContent();
        });
        h.runAfterDelay(105,()->{
            h.assertTrue(barrel(h,3).countItem(Items.STONE)==64 && !stuck(h,pipe,-1),"Delivered channel still stuck");
            h.succeed();
        });
    }

    @GameTest(template="empty",timeoutTicks=80)
    public static void channelClearsOldStuckSide(GameTestHelper h) {
        var pipe = line(h);
        barrel(h,1).setItem(0,new ItemStack(Items.STONE,64));
        var target = barrel(h,3);
        for (int i=0; i<target.getContainerSize(); i++) target.setItem(i,new ItemStack(Items.COAL,64));
        h.runAfterDelay(30,()->{
            h.assertTrue(stuck(h,pipe,SideStatus.WAITING),"Expected ordinary blocked side");
            pipe.configureChannel(WEST,0,false,false,false);
        });
        h.runAfterDelay(50,()->{
            h.assertFalse(stuck(h,pipe,-1),"Disabled channel inherited an ordinary stuck side");
            h.succeed();
        });
    }

    @GameTest(template="empty")
    public static void channelHeaderStatus(GameTestHelper h) throws ReflectiveOperationException {
        var pipe = line(h);
        var player = editor(h,pipe.getBlockPos());
        for (boolean insert : new boolean[]{false,true}) {
            var side = insert ? EAST : WEST;
            var menu = firstMenu(player,pipe,side,insert);
            int normal = insert ? -1 : menu.sideStatus();
            h.assertTrue(menu.headerStatus(pipe,false) == normal,"Unexpected ordinary status");
            h.assertTrue(menu.headerStatus(pipe,true) == SideStatus.SWITCHED_OFF,"Missing resource power status");
            pipe.configureChannel(side,1,!insert,true,false);
            h.assertTrue(menu.headerStatus(pipe,false) == normal,"Active channel changed the dot");
            h.assertTrue(menu.clickMenuButton(player,PullSideMenu.TOGGLE),"Could not turn channel off");
            h.assertTrue(menu.headerStatus(pipe,false) == SideStatus.CHANNEL_OFF,"Missing channel off dot");
            h.assertTrue(menu.overviewStatus(pipe,0) == PullSideMenu.OverviewStatus.OFF,"Overview lost Off");
            h.assertTrue(menu.clickMenuButton(player,PullSideMenu.TOGGLE),"Could not turn channel on");
            pipe.channels(side).togglePause();
            h.assertTrue(menu.headerStatus(pipe,false) == SideStatus.FACE_PAUSED,"Missing pause dot");
            h.assertTrue(menu.overviewStatus(pipe,0) == PullSideMenu.OverviewStatus.PAUSED,"Overview lost Paused");
            pipe.channels(side).togglePause();
            h.assertTrue(menu.headerStatus(pipe,false) == normal,"Stale dot after resuming");
        }
        h.succeed();
    }

    @GameTest(template="empty",timeoutTicks=100)
    public static void channelOneToggle(GameTestHelper h) throws ReflectiveOperationException {
        var pipe = line(h);
        var player = editor(h,pipe.getBlockPos());
        var menu = firstMenu(player,pipe,WEST,false);
        var registry = h.getLevel().registryAccess();
        pipe.renameChannel(WEST,0,"Ore");
        pipe.setFilterEntry(WEST,0,new ItemStack(Items.STONE),false,0);
        pipe.applySetting(WEST,4,2,0);
        h.assertTrue(menu.clickMenuButton(player,PullSideMenu.TOGGLE),"Ordinary Extract rejected Off");
        pipe.loadWithComponents(pipe.saveWithoutMetadata(registry),registry);
        h.assertTrue(pipe.channels(WEST).enabled()==0 && !pipe.isDisconnected(WEST),"Off lost after reload");
        barrel(h,1).setItem(0,new ItemStack(Items.STONE,32));
        h.runAfterDelay(35,()->{
            h.assertTrue(barrel(h,3).isEmpty(),"Off channel 1 moved items");
            h.assertTrue(menu.clickMenuButton(player,PullSideMenu.TOGGLE),"Could not turn Extract on");
            h.assertTrue(pipe.channels(WEST)==null && menu.stillValid(player),"Ordinary Extract did not resume");
        });
        h.runAfterDelay(80,()->{
            h.assertTrue(barrel(h,3).countItem(Items.STONE)>0 && pipe.batch(WEST,0)==2
                    && pipe.channelName(WEST,0).equals("Ore") && pipe.filterEntry(WEST,0,false,0).is(Items.STONE),
                    "Resumed channel lost its settings or route");
            h.succeed();
        });
    }

    @GameTest(template="empty")
    public static void channelOneDirection(GameTestHelper h) throws ReflectiveOperationException {
        var pipe = line(h);
        var player = editor(h,pipe.getBlockPos());
        var menu = firstMenu(player,pipe,EAST,true);
        var level = h.getLevel();
        var registry = level.registryAccess();
        pipe.renameChannel(EAST,0,"Fuel");
        pipe.setFilterEntry(EAST,0,new ItemStack(Items.COAL),true,0);
        pipe.setFilterEntry(EAST,0,new ItemStack(Items.STONE),false,0);
        pipe.applySetting(EAST,9,16,0);
        h.assertTrue(menu.clickMenuButton(player,PullSideMenu.MODE),"Ordinary Insert rejected Extract");
        h.assertTrue(!menu.isInsert() && menu.stillValid(player) && pipe.channels(EAST).enabled()==0
                && BasePipeBlock.isPullSide(level,pipe.getBlockPos(),pipe.getBlockState(),EAST),"Wrong Extract state");
        h.assertTrue(menu.clickMenuButton(player,PullSideMenu.TOGGLE) && pipe.channels(EAST)==null,"Did not resume");
        h.assertTrue(menu.clickMenuButton(player,PullSideMenu.MODE),"Ordinary Extract rejected Insert");
        pipe.loadWithComponents(pipe.saveWithoutMetadata(registry),registry);
        h.assertTrue(menu.isInsert() && menu.stillValid(player) && pipe.channels(EAST).enabled()==0
                && BasePipeBlock.isInsertSide(level,pipe.getBlockPos(),pipe.getBlockState(),EAST),"Wrong Insert state");
        h.assertTrue(menu.clickMenuButton(player,PullSideMenu.TOGGLE) && pipe.channels(EAST)==null,"Insert stuck off");
        h.assertTrue(pipe.channelName(EAST,0).equals("Fuel") && pipe.maxStock(EAST,0)==16
                && pipe.filterEntry(EAST,0,true,0).is(Items.COAL) && pipe.filterEntry(EAST,0,false,0).is(Items.STONE),
                "Mode switch lost parked settings");
        h.succeed();
    }

    @GameTest(template="empty")
    public static void channelOneBareInsert(GameTestHelper h) throws ReflectiveOperationException {
        var pipe = line(h);
        var pos = pipe.getBlockPos();
        var player = editor(h,pos);
        var menu = firstMenu(player,pipe,WEST,false);
        h.assertTrue(menu.clickMenuButton(player,PullSideMenu.MODE),"Could not switch to a blank Insert");
        h.assertTrue(menu.clickMenuButton(player,PullSideMenu.TOGGLE) && menu.stillValid(player)
                && pipe.channels(WEST)==null && menu.isInsert(),"Blank Insert closed the editor");
        h.assertTrue(menu.clickMenuButton(player,PullSideMenu.TOGGLE) && pipe.channels(WEST).enabled()==0,
                "Ordinary Insert rejected Off");
        h.assertTrue(menu.clickMenuButton(player,PullSideMenu.TOGGLE) && menu.stillValid(player),"Lost blank Insert");
        menu.removed(player);
        h.assertTrue(h.getLevel().getBlockEntity(pos)==null,"Unused settings persisted after closing");
        h.succeed();
    }

    @GameTest(template="empty")
    public static void channelOneDelete(GameTestHelper h) throws ReflectiveOperationException {
        var pipe = line(h);
        var player = editor(h,pipe.getBlockPos());
        var menu = firstMenu(player,pipe,EAST,true);
        pipe.renameChannel(EAST,0,"Delete me");
        pipe.setFilterEntry(EAST,0,new ItemStack(Items.COAL),true,0);
        h.assertFalse(menu.clickMenuButton(player,PullSideMenu.RESUME),"Resumed a running face");
        h.assertTrue(menu.clickMenuButton(player,PullSideMenu.DELETE),"Ordinary channel rejected delete");
        h.assertTrue(pipe.isDisconnected(EAST) && pipe.channelName(EAST,0).isEmpty()
                && !pipe.hasFilterEntries(EAST,true,0) && !menu.stillValid(player),"Delete did not disconnect and reset");
        h.succeed();
    }

    @GameTest(template="empty")
    public static void channelSteppedOutline(GameTestHelper h) {
        var pipe = line(h);
        var level = h.getLevel();
        var pos = pipe.getBlockPos();
        java.util.function.BooleanSupplier stepped = () -> BasePipeBlock
                .outlineFor(level,pos,level.getBlockState(pos),false).toAabbs().stream()
                .anyMatch(box -> box.contains(2.25/16,11.5/16,0.5));
        h.assertFalse(stepped.getAsBoolean(),"Ordinary extract has a second collar");
        pipe.configureChannel(WEST,1,true,true,false);
        h.assertTrue(stepped.getAsBoolean(),"Mixed face missing stepped collar");
        pipe.channels(WEST).togglePause();
        var registry = level.registryAccess();
        pipe.loadWithComponents(pipe.saveWithoutMetadata(registry),registry);
        h.assertTrue(stepped.getAsBoolean(),"Paused Mixed lost collar on reload");
        pipe.configureChannel(WEST,1,true,false,false);
        h.assertFalse(stepped.getAsBoolean(),"Disabled insert left a Mixed collar");
        h.succeed();
    }

    @GameTest(template="empty")
    public static void channelCopyStartsOff(GameTestHelper h) {
        var pipe = line(h);
        var registry = h.getLevel().registryAccess();
        pipe.setUpgradeLevel(WEST,2);
        pipe.setFilterEntry(WEST,0,new ItemStack(Items.IRON_INGOT),false,0);
        pipe.applySetting(WEST,4,3,0);
        pipe.applySetting(WEST,13,65,0);
        pipe.renameChannel(WEST,0,"Iron");
        h.assertFalse(pipe.copyChannel(WEST,0,0,true) || pipe.copyChannel(WEST,3,1,false)
                || pipe.copyChannel(WEST,0,8,false),"Invalid target or missing source accepted");
        h.assertTrue(pipe.copyChannel(WEST,0,7,false),"Copy from ordinary 1 failed");
        var face = pipe.channels(WEST);
        h.assertTrue(face.enabled()==1 && face.present()==129 && face.inserts()==0,"New copy should be off");
        pipe.clearFilter(WEST,false,0);
        pipe.loadWithComponents(pipe.saveWithoutMetadata(registry),registry);
        var target = pipe.channels(WEST).rule(7);
        h.assertTrue(target.filterEntry(WEST,0,false,0).is(Items.IRON_INGOT)
                && target.batch(WEST,0)==3 && target.sendInterval(WEST,0)==65
                && pipe.channelName(WEST,7).equals("Iron") && pipe.upgradeLevel(WEST)==2,
                "Copy lost settings or shared filter state");
        h.succeed();
    }

    @GameTest(template="empty")
    public static void channelReplaceChecksTarget(GameTestHelper h) {
        var pipe = line(h);
        pipe.configureChannel(WEST,3,true,true,false);
        var face = pipe.channels(WEST);
        face.rule(3).setFilterEntry(WEST,0,new ItemStack(Items.COAL),true,0);
        face.rule(3).applySetting(WEST,7,7,0);
        face.rule(3).applySetting(WEST,12,1,0);
        pipe.renameChannel(WEST,3,"Fuel");
        pipe.setFilterEntry(WEST,0,new ItemStack(Items.DIAMOND),false,0);
        face.togglePause();
        h.assertFalse(pipe.copyChannel(WEST,3,0,false) || pipe.copyChannel(WEST,3,5,true),
                "Target state mismatch accepted");
        h.assertTrue(pipe.filterEntry(WEST,0,false,0).is(Items.DIAMOND),"First click overwrote the target");
        h.assertTrue(pipe.copyChannel(WEST,3,0,true),"Confirmed overwrite failed");
        h.assertTrue(face.enabled()==8 && face.inserts()==9 && face.paused() && pipe.channelName(WEST,0).equals("Fuel")
                && pipe.filterEntry(WEST,0,true,0).is(Items.COAL) && !pipe.hasFilterEntries(WEST,false,0)
                && pipe.getSetting(WEST,7,0)==7 && pipe.getSetting(WEST,12,0)==1,"Failed replacement into 1");
        h.succeed();
    }

    @GameTest(template="empty")
    public static void channelOverviewUnfiltered(GameTestHelper h) {
        var pipe = line(h);
        pipe.configureChannel(EAST,1,false,true,false);
        var face = pipe.channels(EAST);
        h.assertTrue(face.allows(0,0,true) && face.allows(1,0,false),"Empty filters blocked a Mixed rule");
        h.assertFalse(face.allows(0,0,false) || face.allows(1,0,true),"Wrong direction allowed");
        h.succeed();
    }

    @GameTest(template="empty")
    public static void channelClearKeepsEnabled(GameTestHelper h) throws ReflectiveOperationException {
        var pipe = line(h);
        pipe.configureChannel(EAST,1,false,true,false);
        pipe.setFilterEntry(EAST,0,new ItemStack(Items.STONE),true,PipeKind.ITEMS);
        var player = h.makeMockPlayer(net.minecraft.world.level.GameType.SURVIVAL);
        player.getAbilities().mayBuild = true;
        var at = pipe.getBlockPos();
        player.setPos(at.getX(),at.getY(),at.getZ());
        var menu = firstMenu(player,pipe,EAST,true);
        h.assertTrue(menu.clickMenuButton(player,PullSideMenu.BUTTON_CLEAR_FILTER)
                && !pipe.hasFilterEntries(EAST,true,PipeKind.ITEMS),"Could not clear an Insert filter");
        h.assertTrue(pipe.channels(EAST).mixed(),"Clear filter unexpectedly switched off Insert");
        h.assertTrue(menu.overviewStatus(pipe,0)==PullSideMenu.OverviewStatus.ON
                && menu.overviewStatus(pipe,1)==PullSideMenu.OverviewStatus.ON,
                "Unfiltered Mixed rows must show On");
        pipe.channels(EAST).togglePause();
        h.assertTrue(menu.overviewStatus(pipe,0)==PullSideMenu.OverviewStatus.PAUSED,"Paused row must show Paused");
        pipe.configureChannel(EAST,1,false,false,false);
        h.assertTrue(menu.overviewStatus(pipe,1)==PullSideMenu.OverviewStatus.OFF,"Disabled row must stay Off");
        h.succeed();
    }

    /**
     * The channel keys carry no channel number: the server applies them to the channel it has selected. Two Dels
     * without the screen catching up take two channels, and two clicks on Insert end on Extract again. That is why the
     * side screen lets no second channel key through before the answer to the first (PullSideScreen.channelWait).
     */
    @GameTest(template="empty")
    public static void channelKeysWorkOnTheSelection(GameTestHelper h) throws ReflectiveOperationException {
        var pipe = line(h);
        pipe.configureChannel(WEST,1,false,true,false);
        pipe.configureChannel(WEST,2,false,true,false);
        var player = editor(h,pipe.getBlockPos());
        var menu = firstMenu(player,pipe,WEST,false);
        h.assertTrue(menu.clickMenuButton(player,PullSideMenu.SELECT+2) && menu.channel() == 2,
                "Could not select channel 3");
        h.assertTrue(menu.clickMenuButton(player,PullSideMenu.MODE) && menu.clickMenuButton(player,PullSideMenu.MODE)
                && !menu.isInsert() && (pipe.channels(WEST).enabled() & 4) == 0,
                "Mode is a toggle that turns the channel off");
        h.assertTrue(menu.clickMenuButton(player,PullSideMenu.DELETE) && pipe.channels(WEST).present() == 3,
                "Del must take channel 3 only");
        h.assertTrue(menu.clickMenuButton(player,PullSideMenu.DELETE) && pipe.channels(WEST).present() == 2,
                "The next Del works on the channel selected after the first");
        h.succeed();
    }

    @GameTest(template="empty")
    public static void channelNamesFollowRules(GameTestHelper h) {
        var pipe = line(h);
        var registry = h.getLevel().registryAccess();
        pipe.configureChannel(WEST,7,true,false,false);
        pipe.channels(WEST).togglePause();
        var save = pipe.saveWithoutMetadata(registry);
        var names = new net.minecraft.nbt.CompoundTag();
        var west = new net.minecraft.nbt.CompoundTag();
        west.putString("0","Iron output");
        west.putString("7","Coal supply");
        names.put("west",west);
        save.put("ChannelNames",names);
        pipe.loadWithComponents(save,registry);
        var synced = pipe.getUpdateTag(registry).getCompound("ChannelNames").getCompound("west");
        h.assertTrue("Coal supply".equals(synced.getString("7")), "Channel 8 name lost on reload or sync");
        pipe.pasteSide(EAST,false,pipe.copySide(WEST,false,registry),registry);
        var copied = pipe.saveWithoutMetadata(registry).getCompound("ChannelNames").getCompound("east");
        h.assertTrue(copied.equals(west),"Whole face paste lost names");
        pipe.channels(WEST).togglePause();
        pipe.configureChannel(WEST,7,false,false,true);
        h.assertTrue(pipe.channels(WEST)==null,"Names changed ordinary routing");
        pipe.configureChannel(WEST,7,true,false,false);
        var again = pipe.saveWithoutMetadata(registry).getCompound("ChannelNames").getCompound("west");
        h.assertTrue(!again.contains("7") && "Iron output".equals(again.getString("0")),"Deleted name leaked or 1 lost");
        h.succeed();
    }

    @GameTest(template="empty")
    public static void channelNamesRejectBadInput(GameTestHelper h) {
        var pipe = line(h);
        var registry = h.getLevel().registryAccess();
        var copy = pipe.copySide(EAST,true,registry);
        var names = new net.minecraft.nbt.CompoundTag();
        names.putString("0","  Furnace  ");
        names.putString("2","Missing channel");
        copy.put("ChannelNames",names);
        pipe.pasteSide(EAST,true,copy,registry);
        var synced = pipe.getUpdateTag(registry).getCompound("ChannelNames").getCompound("east");
        h.assertTrue("Furnace".equals(synced.getString("0")) && !synced.contains("2"),"Expected only a trimmed name on ordinary 1");
        h.assertFalse(pipe.hasChannels(),"Naming ordinary 1 changed routing");
        for (String invalid : List.of(" ", "a".repeat(25), "x\ny", "§cRed", "x\u202Ey")) {
            names.putString("0",invalid);
            pipe.pasteSide(EAST,true,copy,registry);
            h.assertFalse(pipe.getUpdateTag(registry).contains("ChannelNames"),"Unsafe or empty name kept");
        }
        h.succeed();
    }

    @GameTest(template="empty")
    public static void channelRenameIsLocal(GameTestHelper h) {
        var pipe = line(h);
        var registry = h.getLevel().registryAccess();
        pipe.renameChannel(EAST,0,"  Iron  ");
        pipe.renameChannel(EAST,7,"Missing");
        pipe.renameChannel(WEST,0,"Coal");
        pipe.renameChannel(WEST,0,"§cBad");
        pipe.renameChannel(WEST,0,"z".repeat(25));
        h.assertTrue("Iron".equals(pipe.channelName(EAST,0)) && pipe.channelName(EAST,7).isEmpty()
                && "Coal".equals(pipe.channelName(WEST,0)) && !pipe.hasChannels(),"Rename changed another target");
        pipe.configureChannel(WEST,1,true,true,false);
        pipe.renameChannel(WEST,1,"Fuel");
        pipe.configureChannel(WEST,1,false,false,false);
        pipe.loadWithComponents(pipe.saveWithoutMetadata(registry),registry);
        h.assertTrue("Fuel".equals(pipe.channelName(WEST,1)) && pipe.channels(WEST).enabled()==1,
                "Name or state changed after disabling and changing direction");
        pipe.renameChannel(WEST,1,"");
        h.assertTrue(pipe.channelName(WEST,1).isEmpty(),"Blank edit did not remove the name");
        h.succeed();
    }

    @GameTest(template="empty")
    public static void channelsSurviveLoad(GameTestHelper h) {
        var data = line(h);
        var registry = h.getLevel().registryAccess();
        var tag = data.saveWithoutMetadata(registry);
        var faces = new net.minecraft.nbt.CompoundTag();
        faces.put("west", new net.minecraft.nbt.CompoundTag());
        tag.put("Channels",faces);
        data.loadWithComponents(tag,registry);
        h.assertTrue(data.saveWithoutMetadata(registry).getCompound("Channels").getCompound("west")
                .getBoolean("Paused"), "Damaged channel data must stay paused");
        h.succeed();
    }

    @GameTest(template="empty",timeoutTicks=100)
    public static void channelsRouteBothWays(GameTestHelper h) {
        var pipe = line(h);
        var west = barrel(h,1);
        var east = barrel(h,3);
        west.setItem(0,new ItemStack(Items.STONE,8));
        east.setItem(0,new ItemStack(Items.COAL,8));
        pipe.configureChannel(WEST,1,true,true,false);
        pipe.configureChannel(EAST,1,false,true,false);
        for (Direction side : List.of(WEST,EAST)) {
            pipe.setFilterEntry(side,0,new ItemStack(Items.STONE),side==EAST,0);
            pipe.channels(side).rule(1).setFilterEntry(side,0,new ItemStack(Items.COAL),side==WEST,0);
        }
        var registry = h.getLevel().registryAccess();
        pipe.configureChannel(WEST,7,false,false,false);
        pipe.channels(WEST).togglePause();
        pipe.loadWithComponents(pipe.saveWithoutMetadata(registry),registry);
        h.assertTrue(pipe.channels(WEST).paused() && pipe.channels(WEST).enabled()==3,"Pause and flags");
        pipe.channels(WEST).togglePause();
        h.assertTrue(!pipe.channels(WEST).runs(7,false),"Disabled rule resumed");
        h.runAfterDelay(70,()->{
            h.assertTrue(west.countItem(Items.COAL)>0 && east.countItem(Items.STONE)>0,"Missing mixed transfer");
            for (var item : List.of(Items.STONE,Items.COAL))
                h.assertTrue(west.countItem(item)+east.countItem(item)==8,"Loss or duplication");
            h.succeed();
        });
    }

    @GameTest(template="empty",timeoutTicks=100)
    public static void channelTwoCannotSendToOrdinary(GameTestHelper h) {
        var pipe = line(h);
        pipe.configureChannel(WEST,1,false,true,false);
        pipe.configureChannel(WEST,0,false,false,false);
        barrel(h,1).setItem(0,new ItemStack(Items.STONE,64));
        h.runAfterDelay(40,()->{
            h.assertTrue(barrel(h,3).isEmpty(),"Channel two leaked into channel one");
            pipe.configureChannel(EAST,1,true,true,false);
        });
        h.runAfterDelay(80,()->{
            h.assertTrue(barrel(h,3).countItem(Items.STONE)>0,"No matching delivery");
            h.succeed();
        });
    }

    @GameTest(template="empty")
    public static void channelCopyRemapsFace(GameTestHelper h) {
        var pipe = line(h);
        var registry = h.getLevel().registryAccess();
        pipe.configureChannel(WEST,5,true,false,false);
        var extra = pipe.channels(WEST).rule(5);
        extra.setFilterEntry(WEST,0,new ItemStack(Items.COAL),true,0);
        extra.applySetting(WEST,9,16,0);
        pipe.channels(WEST).togglePause();
        var copy = pipe.copySide(WEST,false,registry);
        pipe.pasteSide(EAST,false,copy,registry);
        var pasted = pipe.channels(EAST);
        h.assertTrue(pasted!=null && pasted.paused() && pasted.enabled()==1,"Missing channel copy");
        h.assertTrue(pasted.rule(5).maxStock(EAST,0)==16 &&
                pasted.rule(5).filterEntry(EAST,0,true,0).is(Items.COAL),"Wrong face or stock");
        h.succeed();
    }

    @GameTest(template="empty",timeoutTicks=90)
    public static void channelSharedLimitAndActivity(GameTestHelper h) {
        var pipe = line(h);
        pipe.setUpgradeLevel(WEST,2);
        for (int i=1; i<8; i++) {
            pipe.configureChannel(WEST,i,false,true,false);
            pipe.configureChannel(EAST,i,true,true,false);
        }
        for (int i=0; i<27; i++) barrel(h,1).setItem(i,new ItemStack(Items.STONE,64));
        h.runAfterDelay(50,()->{
            int n = barrel(h,3).countItem(Items.STONE);
            h.assertTrue(pipe.channels(EAST).active(h.getLevel().getGameTime()),"Incoming activity missing");
            h.assertTrue(n>0 && n<=352 && barrel(h,1).countItem(Items.STONE)+n==1728,"Shared limit or loss");
            pipe.channels(EAST).togglePause();
            h.assertFalse(pipe.channels(EAST).active(h.getLevel().getGameTime()),"Paused shows active");
            h.runAfterDelay(25,()->{
                h.assertTrue(barrel(h,3).countItem(Items.STONE)==n,"Delivered while paused");
                h.succeed();
            });
        });
    }

    private static com.daisychain.block.PipeDataBlockEntity settings(GameTestHelper h, BlockPos local) {
        BlockPos p = h.absolutePos(local);
        BasePipeBlock.ensureData(h.getLevel(),p);
        return (com.daisychain.block.PipeDataBlockEntity) h.getLevel().getBlockEntity(p);
    }

    @GameTest(template="empty",timeoutTicks=90)
    public static void channelEnergyTier(GameTestHelper h) {
        BlockPos source = new BlockPos(1,1,2);
        h.setBlock(source,Blocks.DAYLIGHT_DETECTOR.defaultBlockState());
        h.setBlock(source.east(4),Blocks.LECTERN.defaultBlockState());
        for (int i=1;i<=3;i++) h.setBlock(source.east(i),ModBlocks.energyPipes()[i==2 ? 0 : 2].defaultBlockState());
        for (int i=1;i<=3;i++) BasePipeBlock.refreshArms(h.getLevel(),h.absolutePos(source.east(i)));
        BasePipeBlock.setPullSidesForTest(h.getLevel(),h.absolutePos(source.east()),16);
        var from = settings(h,source.east());
        var to = settings(h,source.east(3));
        for (int i=1;i<8;i++) {
            from.configureChannel(WEST,i,false,true,false);
            to.configureChannel(EAST,i,true,true,false);
        }
        var sink = h.getLevel().getBlockEntity(h.absolutePos(source.east(4)));
        h.runAfterDelay(50,()->{
            long got = com.daisychain.command.StressTestEnergy.received(sink);
            long max = (1L+50/com.daisychain.config.UpgradeSpeeds.energyInterval(0))
                    *com.daisychain.config.UpgradeSpeeds.energyFe(0);
            h.assertTrue(got>0 && got<=max,"Tier bypass: "+got);
            h.succeed();
        });
    }

    @GameTest(template="empty",timeoutTicks=60)
    public static void channelPushFallback(GameTestHelper h) {
        BlockPos p = new BlockPos(2,1,2);
        h.setBlock(p.west(),Blocks.STONE.defaultBlockState());
        h.setBlock(p.east(),Blocks.LECTERN.defaultBlockState());
        h.setBlock(p,ModBlocks.UNIVERSAL_PIPE.get().defaultBlockState());
        BasePipeBlock.refreshArms(h.getLevel(),h.absolutePos(p));
        BasePipeBlock.setPullSidesForTest(h.getLevel(),h.absolutePos(p),16);
        var pipe = settings(h,p);
        pipe.configureChannel(WEST,7,false,true,false);
        pipe.configureChannel(EAST,7,true,true,false);
        pipe.configureChannel(EAST,0,true,false,false);
        h.runAfterDelay(10,()->{
            var manager = NetworkManager.get(h.getLevel());
            var sink = h.getLevel().getBlockEntity(h.absolutePos(p.east()));
            int offer = manager.receivePushedEnergy(h.absolutePos(p),WEST,500,true);
            h.assertTrue(offer>0 && com.daisychain.command.StressTestEnergy.received(sink)==0,
                    "Push must skip unmatched channel 1 without committing");
            int sent = manager.receivePushedEnergy(h.absolutePos(p),WEST,500,false);
            h.assertTrue(sent==offer && com.daisychain.command.StressTestEnergy.received(sink)==sent,"Push mismatch");
            h.succeed();
        });
    }

    @GameTest(template="empty",timeoutTicks=120)
    public static void channelMixedItems(GameTestHelper h) {
        mixedRelay(h,false);
    }

    @GameTest(template="empty",timeoutTicks=120)
    public static void channelOverlapAllowsInsert(GameTestHelper h) {
        mixedRelay(h,true);
    }

    // A sends on 1, B accepts on 1 and sends the same item on 2, C accepts only on 2.
    private static void mixedRelay(GameTestHelper h, boolean filtered) {
        var pipe = line(h);
        pipe.configureChannel(EAST,1,false,true,false);
        if (filtered) {
            pipe.setFilterEntry(EAST,0,new ItemStack(Items.STONE),true,0);
            pipe.channels(EAST).rule(1).setFilterEntry(EAST,0,new ItemStack(Items.STONE),false,0);
        }
        barrel(h,1).setItem(0,new ItemStack(Items.STONE,32));
        if (filtered) barrel(h,1).setItem(1,new ItemStack(Items.COAL,8));
        BlockPos dest = new BlockPos(2,1,3);
        h.runAfterDelay(40,()->{
            h.assertTrue(barrel(h,3).countItem(Items.STONE)>0,"Mixed channel 1 rejected stone");
            h.setBlock(dest,Blocks.BARREL.defaultBlockState());
            BasePipeBlock.refreshArms(h.getLevel(),pipe.getBlockPos());
            pipe.configureChannel(Direction.SOUTH,1,true,true,false);
            pipe.configureChannel(Direction.SOUTH,0,true,false,false);
        });
        h.runAfterDelay(95,()->{
            var sink = (net.minecraft.world.Container)h.getLevel().getBlockEntity(h.absolutePos(dest));
            int moved = sink.countItem(Items.STONE);
            h.assertTrue(moved>0,"Mixed channel 2 failed to extract stone");
            h.assertTrue(barrel(h,1).countItem(Items.STONE)+barrel(h,3).countItem(Items.STONE)+moved==32,
                    "Lost or duplicated stone");
            if (filtered) h.assertTrue(barrel(h,1).countItem(Items.COAL)==8,"Insert ignored its own filter");
            h.succeed();
        });
    }

    @GameTest(template="empty",timeoutTicks=80)
    public static void channelMixedEnergy(GameTestHelper h) {
        var p = new BlockPos(2,1,2);
        h.setBlock(p.west(),Blocks.DAYLIGHT_DETECTOR.defaultBlockState());
        h.setBlock(p.east(),Blocks.LECTERN.defaultBlockState());
        h.setBlock(p,ModBlocks.ENERGY_PIPE.get().defaultBlockState());
        BasePipeBlock.refreshArms(h.getLevel(),h.absolutePos(p));
        BasePipeBlock.setPullSidesForTest(h.getLevel(),h.absolutePos(p),16);
        var pipe = settings(h,p);
        pipe.configureChannel(EAST,1,false,true,false);
        var sink = h.getLevel().getBlockEntity(h.absolutePos(p.east()));
        h.runAfterDelay(50,()->{
            h.assertTrue(com.daisychain.command.StressTestEnergy.received(sink)>0,
                    "Extract on channel 2 blocked energy insertion on 1");
            h.succeed();
        });
    }

    @GameTest(template="empty",timeoutTicks=100)
    public static void channelMixedFluid(GameTestHelper h) {
        fluidLine(h,true);
    }

    @GameTest(template="empty",timeoutTicks=100)
    public static void channelFluid(GameTestHelper h) {
        fluidLine(h,false);
    }

    private static void fluidLine(GameTestHelper h, boolean mixed) {
        BlockPos p = new BlockPos(2,1,2);
        var water = new net.neoforged.neoforge.fluids.FluidStack(net.minecraft.world.level.material.Fluids.WATER,8000);
        var from = new FluidTestHandlers.GiveOnly(water);
        var to = new net.neoforged.neoforge.fluids.capability.templates.FluidTank(8000);
        FluidTestHandlers.put(h.absolutePos(p.west()),from);
        FluidTestHandlers.put(h.absolutePos(p.east()),to);
        h.setBlock(p.west(),Blocks.OAK_SIGN.defaultBlockState());
        h.setBlock(p.east(),Blocks.OAK_SIGN.defaultBlockState());
        h.setBlock(p,ModBlocks.FLUID_PIPE.get().defaultBlockState());
        BasePipeBlock.refreshArms(h.getLevel(),h.absolutePos(p));
        BasePipeBlock.setPullSidesForTest(h.getLevel(),h.absolutePos(p),16);
        var pipe = settings(h,p);
        if (mixed) {
            // No channel 2 destination or channel 3 source, so the transfer can only use 1.
            pipe.configureChannel(WEST,2,true,true,false);
            pipe.configureChannel(EAST,1,false,true,false);
        } else {
            pipe.configureChannel(WEST,2,false,true,false);
            pipe.configureChannel(EAST,2,true,true,false);
            pipe.configureChannel(EAST,0,true,false,false);
        }
        // Observe the first full transfer inside Jade's 20-tick activity window.
        h.runAfterDelay(18,()->{
            FluidTestHandlers.remove(h.absolutePos(p.west()));
            FluidTestHandlers.remove(h.absolutePos(p.east()));
            h.assertTrue(to.getFluidAmount()>0 && to.getFluidAmount()+from.getFluidAmount()==8000,"Fluid loss");
            h.assertTrue(pipe.channels(EAST).active(h.getLevel().getGameTime()),"Complete fill missed Insert activity");
            h.succeed();
        });
    }

    @GameTest(template="empty",timeoutTicks=120)
    public static void channelMixedChemical(GameTestHelper h) {
        chemicalLine(h,true);
    }

    @GameTest(template="empty",timeoutTicks=120)
    public static void channelChemical(GameTestHelper h) {
        chemicalLine(h,false);
    }

    private static void chemicalLine(GameTestHelper h, boolean mixed) {
        if (!com.daisychain.compat.Chemicals.mekanismLoaded()) { h.succeed(); return; }
        GasPipeTests.gasLine(h,8000,null);
        var from = settings(h,GasPipeTests.TANK_A.east());
        var to = settings(h,GasPipeTests.TANK_B.west());
        if (mixed) {
            from.configureChannel(WEST,2,true,true,false);
            to.configureChannel(EAST,1,false,true,false);
        } else {
            from.configureChannel(WEST,6,false,true,false);
            to.configureChannel(EAST,6,true,true,false);
            to.configureChannel(EAST,0,true,false,false);
        }
        h.runAfterDelay(80,()->{
            long moved = GasPipeTests.gas(h,GasPipeTests.TANK_B);
            h.assertTrue(moved>0 && moved+GasPipeTests.gas(h,GasPipeTests.TANK_A)==8000,"Chemical loss");
            h.succeed();
        });
    }

    @GameTest(template="empty")
    public static void channelOldSaveAndDelete(GameTestHelper h) {
        var pipe = line(h);
        var registry = h.getLevel().registryAccess();
        pipe.setFilterEntry(WEST,0,new ItemStack(Items.COAL),false,0);
        pipe.setUpgradeLevel(WEST,2);
        var old = pipe.saveWithoutMetadata(registry);
        h.assertFalse(old.contains("Channels"),"Ordinary pipe grew channels");
        pipe.configureChannel(WEST,3,false,true,false);
        pipe.loadWithComponents(old,registry);
        h.assertTrue(!pipe.hasChannels() && pipe.upgradeLevel(WEST)==2,"Legacy settings changed");
        pipe.configureChannel(WEST,3,false,true,false);
        pipe.configureChannel(WEST,3,false,false,true);
        h.assertTrue(!pipe.hasChannels() && pipe.filterEntry(WEST,0,false,0).is(Items.COAL),"Lost channel one");
        h.succeed();
    }

    @GameTest(template="empty")
    public static void channelDeleteFirstKeepsNumbers(GameTestHelper h) {
        var pipe = line(h);
        var registry = h.getLevel().registryAccess();
        pipe.setFilterEntry(WEST,0,new ItemStack(Items.COAL),false,0);
        pipe.configureChannel(WEST,5,false,true,false);
        pipe.configureChannel(WEST,0,false,false,true);
        pipe.loadWithComponents(pipe.saveWithoutMetadata(registry),registry);
        var face = pipe.channels(WEST);
        h.assertTrue(face != null && face.present()==32 && face.enabled()==32,"Deleted 1 reappeared");
        h.assertFalse(pipe.hasFilterEntries(WEST,false,0),"Deleted filter remained");
        pipe.pasteSide(EAST,false,pipe.copySide(WEST,false,registry),registry);
        h.assertTrue(pipe.channels(EAST).present()==32,"Paste renumbered 6");
        pipe.configureChannel(WEST,5,false,false,true);
        h.assertTrue(pipe.channels(WEST)==null && pipe.isDisconnected(WEST),"Last deletion must switch off");
        h.succeed();
    }

    @GameTest(template="empty")
    public static void channelMissingFaceData(GameTestHelper h) {
        var pipe = line(h);
        pipe.configureChannel(WEST,2,false,false,false);
        pipe.configureChannel(WEST,0,false,false,false);
        var registry = h.getLevel().registryAccess();
        var saved = pipe.saveWithoutMetadata(registry);
        saved.remove("Channels");
        pipe.loadWithComponents(saved,registry);
        var face = pipe.channels(WEST);
        h.assertTrue(face != null && face.paused() && face.enabled()==0,"Missing face became ordinary");
        h.succeed();
    }

    @GameTest(template="empty",timeoutTicks=100)
    public static void channelPauseClearsMovement(GameTestHelper h) {
        var pipe = line(h);
        pipe.configureChannel(WEST,1,false,false,false);
        barrel(h,1).setItem(0,new ItemStack(Items.COAL,64));
        var manager = NetworkManager.get(h.getLevel());
        h.runAfterDelay(32,()->{
            h.assertTrue(barrel(h,3).countItem(Items.COAL)>0,"Expected ordinary channel to run");
            pipe.channels(WEST).togglePause();
            h.assertFalse(manager.sideStatus(pipe.getBlockPos(),WEST,0)==com.daisychain.network.SideStatus.MOVING,
                    "Paused face still reports Moving");
            h.succeed();
        });
    }

    @GameTest(template="empty",timeoutTicks=110)
    public static void channelFasterIntervalTakesEffect(GameTestHelper h) {
        var pipe = line(h);
        pipe.configureChannel(WEST,1,false,true,false);
        pipe.configureChannel(WEST,0,false,false,false);
        pipe.configureChannel(EAST,1,true,true,false);
        var rule = pipe.channels(WEST).rule(1);
        rule.applySetting(WEST,com.daisychain.block.PipeDataBlockEntity.SETTING_INTERVAL,200,0);
        barrel(h,1).setItem(0,new ItemStack(Items.STONE,64));
        h.runAfterDelay(35,()->{
            int before = barrel(h,3).countItem(Items.STONE);
            h.assertTrue(before>0 && before<64,"First transfer missing");
            rule.applySetting(WEST,com.daisychain.block.PipeDataBlockEntity.SETTING_INTERVAL,0,0);
            h.runAfterDelay(35,()->{
                h.assertTrue(barrel(h,3).countItem(Items.STONE)>before,"Still waiting on the old 200 tick interval");
                h.succeed();
            });
        });
    }
}
