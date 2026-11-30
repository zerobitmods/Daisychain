package com.daisychain.gametest;

import com.daisychain.Daisychain;
import com.daisychain.block.BasePipeBlock;
import com.daisychain.block.SideState;
import com.daisychain.registry.ModBlocks;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.DispenserBlockEntity;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

/**
 * Step 197: the daisychain:never_connect block tag. The dev copy of the tag lists the dropper (the shipped tag is
 * empty). A pipe next to a dropper puts no arm into it, so nothing is sent there; the chest at the end gets it all.
 */
@GameTestHolder(Daisychain.MOD_ID)
@PrefixGameTestTemplate(false)
public final class NeverConnectTests {
    private static final String EMPTY = "empty";

    private NeverConnectTests() {
    }

    @GameTest(template = EMPTY, timeoutTicks = 100)
    public static void taggedBlockGetsNoArm(GameTestHelper helper) {
        BlockPos source = new BlockPos(1, 1, 2);
        BlockPos dropper = new BlockPos(2, 1, 3); // south of the first pipe: nearest destination if it connected
        BlockPos chest = new BlockPos(4, 1, 2);
        helper.setBlock(source, Blocks.CHEST.defaultBlockState());
        if (helper.getLevel().getBlockEntity(helper.absolutePos(source)) instanceof ChestBlockEntity c) {
            c.setItem(0, new ItemStack(Items.COBBLESTONE, 16));
        }
        helper.setBlock(dropper, Blocks.DROPPER.defaultBlockState());
        helper.setBlock(chest, Blocks.CHEST.defaultBlockState());
        for (int x = 2; x <= 3; x++) {
            helper.setBlock(new BlockPos(x, 1, 2), ModBlocks.ITEM_PIPE.get().defaultBlockState());
        }
        for (int x = 2; x <= 3; x++) {
            BasePipeBlock.refreshArms(helper.getLevel(), helper.absolutePos(new BlockPos(x, 1, 2)));
        }
        BlockPos first = helper.absolutePos(new BlockPos(2, 1, 2));
        BasePipeBlock.setPullSidesForTest(helper.getLevel(), first, 1 << Direction.WEST.get3DDataValue());
        SideState toDropper = helper.getLevel().getBlockState(first).getValue(BasePipeBlock.propertyFor(Direction.SOUTH));
        helper.assertTrue(toDropper == SideState.NONE, "The pipe put an arm into the tagged dropper (" + toDropper + ")");
        helper.succeedWhen(() -> {
            int inChest = 0;
            if (helper.getLevel().getBlockEntity(helper.absolutePos(chest)) instanceof ChestBlockEntity c) {
                for (int i = 0; i < c.getContainerSize(); i++) {
                    inChest += c.getItem(i).getCount();
                }
            }
            int inDropper = 0;
            if (helper.getLevel().getBlockEntity(helper.absolutePos(dropper)) instanceof DispenserBlockEntity d) {
                for (int i = 0; i < d.getContainerSize(); i++) {
                    inDropper += d.getItem(i).getCount();
                }
            }
            helper.assertTrue(inDropper == 0, inDropper + " items went into the tagged dropper");
            helper.assertTrue(inChest == 16, "The chest has " + inChest + " (should be 16)");
        });
    }
}
