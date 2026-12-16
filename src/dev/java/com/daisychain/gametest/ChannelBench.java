package com.daisychain.gametest;

import com.daisychain.Daisychain;
import com.daisychain.block.BasePipeBlock;
import com.daisychain.block.PipeDataBlockEntity;
import com.daisychain.network.NetworkManager;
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
import net.neoforged.neoforge.items.ItemStackHandler;

@GameTestHolder(Daisychain.MOD_ID)
@PrefixGameTestTemplate(false)
public final class ChannelBench {
    private static final Direction WEST = Direction.WEST, EAST = Direction.EAST;

    // In its own batch. Dimension counters include any other pipe activity in loaded test structures.
    @GameTest(template="empty", batch="channels_measure", timeoutTicks=650)
    public static void channelBenchmark(GameTestHelper h) {
        int n = Integer.parseInt(System.getenv().getOrDefault("DAISY_BENCH","0"));
        if (n == 0) { h.succeed(); return; }
        String[] cases = {"items","empty","full","large","twoWay","universal"};
        for (int i=0;i<cases.length;i++) {
            int phase = i;
            h.runAfterDelay(1+i*100,()->phase(h,n,cases[phase],phase==cases.length-1));
        }
    }

    private static void phase(GameTestHelper h,int n,String name,boolean last) {
        var p = new BlockPos(2,1,2);
        boolean mixed = name.equals("twoWay");
        boolean universal = name.equals("universal");
        boolean large = name.equals("large");
        var a = new ItemStackHandler(54);
        var b = new ItemStackHandler(large ? 8192 : 54);
        if (!name.equals("empty")) {
            for (int i=0;i<24;i++) a.setStackInSlot(i,new ItemStack(Items.STONE,64));
        }
        if (name.equals("full") || large || mixed) {
            int count = mixed ? 24 : b.getSlots()-(large ? 24 : 0);
            for (int i=0;i<count;i++) b.setStackInSlot(i,new ItemStack(Items.COAL,64));
        }
        SwitchableInventory.setHandler(h.absolutePos(p.west()),a);
        SwitchableInventory.setHandler(h.absolutePos(p.east()),b);
        h.setBlock(p.west(),Blocks.ENCHANTING_TABLE.defaultBlockState());
        h.setBlock(p.east(),Blocks.ENCHANTING_TABLE.defaultBlockState());
        if (universal) {
            h.setBlock(p.north(),Blocks.DAYLIGHT_DETECTOR.defaultBlockState());
            h.setBlock(p.south(),Blocks.LECTERN.defaultBlockState());
        }
        h.setBlock(p,(universal ? ModBlocks.UNIVERSAL_PIPE.get() : ModBlocks.ITEM_PIPE.get()).defaultBlockState());
        var abs = h.absolutePos(p);
        BasePipeBlock.refreshArms(h.getLevel(),abs);
        BasePipeBlock.setPullSidesForTest(h.getLevel(),abs,universal ? 20 : 16);
        var pipe = (PipeDataBlockEntity)h.getLevel().getBlockEntity(abs);
        pipe.setUpgradeLevel(WEST,2);
        if (mixed) pipe.setUpgradeLevel(EAST,2);
        // Numbered setup begins
        for (int i=1;i<n;i++) {
            boolean reverse = mixed && i%2==1;
            pipe.configureChannel(WEST,i,reverse,true,false);
            pipe.configureChannel(EAST,i,!reverse,true,false);
            if (universal) {
                pipe.configureChannel(Direction.NORTH,i,false,true,false);
                pipe.configureChannel(Direction.SOUTH,i,true,true,false);
            }
        }
        if (mixed && n>1) for (int i=0;i<n;i++) {
            boolean reverse = i%2==1;
            for (var side : new Direction[]{WEST,EAST}) {
                pipe.channels(side).rule(i).setFilterEntry(side,0,new ItemStack(reverse ? Items.COAL : Items.STONE),
                        reverse == (side==WEST),0);
            }
        }
        // Numbered setup ends
        var manager = NetworkManager.get(h.getLevel());
        long[] totals = new long[6];
        for (int t=35;t<=95;t+=20) {
            int tick=t;
            h.runAfterDelay(t,()->{
                int items = count(b,Items.STONE)+count(a,Items.COAL);
                long fe = universal ? com.daisychain.command.StressTestEnergy.received(
                        h.getLevel().getBlockEntity(h.absolutePos(p.south()))) : 0;
                if (tick==35) { totals[3]=items; totals[4]=fe; return; }
                totals[0]+=manager.lastSecondAverageNanos();
                totals[1]+=manager.lastSecondCalls();
                totals[2]+=manager.lastSecondBudgetHits();
                if (tick<95) return;
                System.out.println("CHANNELBENCH "+n+" "+name+" "+totals[0]/3+" "+totals[1]+" "+totals[2]
                        +" "+(items-totals[3])+" "+(fe-totals[4]));
                h.assertTrue(count(a,Items.STONE)+count(b,Items.STONE)==(name.equals("empty") ? 0 : 1536),"Loss");
                for (var d : Direction.Plane.HORIZONTAL) h.setBlock(p.relative(d),Blocks.AIR.defaultBlockState());
                h.setBlock(p,Blocks.AIR.defaultBlockState());
                SwitchableInventory.set(h.absolutePos(p.west()),false);
                SwitchableInventory.set(h.absolutePos(p.east()),false);
                if (last) h.succeed();
            });
        }
    }

    private static int count(ItemStackHandler inventory, net.minecraft.world.item.Item item) {
        int amount=0;
        for (int i=0;i<inventory.getSlots();i++) {
            var stack=inventory.getStackInSlot(i);
            if (stack.is(item)) amount+=stack.getCount();
        }
        return amount;
    }
}
