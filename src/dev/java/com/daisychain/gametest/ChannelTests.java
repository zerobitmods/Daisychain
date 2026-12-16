package com.daisychain.gametest;

import com.daisychain.Daisychain;
import com.daisychain.block.BasePipeBlock;
import com.daisychain.network.NetworkManager;
import com.daisychain.registry.ModBlocks;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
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

    @GameTest(template = "empty", batch = "channels_measure", timeoutTicks = 160)
    public static void channelBenchmark(GameTestHelper h) {
        int n = Integer.parseInt(System.getenv().getOrDefault("DAISY_BENCH", "0"));
        if (n == 0) { h.succeed(); return; }
        var pipe = line(h);
        var source = barrel(h,1);
        var sink = barrel(h,3);
        for (int i=0;i<27;i++) source.setItem(i,new ItemStack(Items.STONE,64));
        pipe.setUpgradeLevel(WEST, 2);
        // Configure numbered rules here after recording the baseline.
        var manager = NetworkManager.get(h.getLevel());
        for (int t=60;t<=120;t+=20) {
            int tick = t;
            h.runAfterDelay(t, () -> {
                System.out.println("CHANNELBENCH n="+n+" tick="+tick+" ns/tick="+manager.lastSecondAverageNanos()
                        +" calls/20t="+manager.lastSecondCalls()+" hits="+manager.lastSecondBudgetHits()
                        +" arrived="+sink.countItem(Items.STONE));
                h.assertTrue(source.countItem(Items.STONE)+sink.countItem(Items.STONE)==1728,"Conservation");
                if (tick==120) h.succeed();
            });
        }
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
}
