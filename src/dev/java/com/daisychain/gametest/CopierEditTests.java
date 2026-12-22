package com.daisychain.gametest;

import com.daisychain.Daisychain;
import com.daisychain.block.PipeDataBlockEntity;
import com.daisychain.block.PipeKind;
import com.daisychain.item.CopiedSettings;
import com.daisychain.item.CopierSessions;
import com.daisychain.item.SettingsCopierItem;
import com.daisychain.registry.ModBlocks;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

import static com.daisychain.gametest.SideTestKit.PIPE;
import static com.daisychain.gametest.SideTestKit.WEST;

/** The Settings Copier with numbered channels: undo, and copies that hold a lot. */
@GameTestHolder(Daisychain.MOD_ID)
@PrefixGameTestTemplate(false)
public final class CopierEditTests {
    private static final String EMPTY = "empty";

    private CopierEditTests() {
    }

    private static CopiedSettings copyOf(GameTestHelper h, PipeDataBlockEntity pipe, Direction side, Block block) {
        return new CopiedSettings(false, BuiltInRegistries.BLOCK.getKey(block).toString(),
                pipe.copySide(side, false, h.getLevel().registryAccess()));
    }

    /**
     * An Extract side keeps the Insert settings it had before, for when it is switched back. Pasting channels writes both
     * directions; undo must bring both back, also after undo, redo, undo.
     */
    @GameTest(template = EMPTY)
    public static void undoChannelPasteKeepsOtherDirection(GameTestHelper h) {
        PipeDataBlockEntity from = SideTestKit.pipe(h, new BlockPos(6, 1, 2), ModBlocks.ITEM_PIPE.get(),
                1 << WEST.get3DDataValue());
        from.configureChannel(WEST, 1, true, true, false);
        from.setFilterEntry(WEST, 0, new ItemStack(Items.STONE), true, PipeKind.ITEMS);
        PipeDataBlockEntity pipe = SideTestKit.line(h);
        pipe.setFilterEntry(WEST, 0, new ItemStack(Items.DIRT), true, PipeKind.ITEMS);
        pipe.applySetting(WEST, PipeDataBlockEntity.SETTING_PRIORITY, 5, PipeKind.ITEMS);
        pipe.setFilterEntry(WEST, 0, new ItemStack(Items.COAL), false, PipeKind.ITEMS);

        var player = SideTestKit.clicker(h, true);
        ItemStack copier = SideTestKit.copier(copyOf(h, from, WEST, ModBlocks.ITEM_PIPE.get()));
        SideTestKit.useCopier(h, player, copier, PIPE, WEST);
        SideTestKit.useCopier(h, player, copier, PIPE, WEST);
        h.assertTrue(pipe.channels(WEST) != null, "Setup: the channels weren't pasted; told: " + player.told);
        SettingsCopierItem.undo(player, 0);
        checkUndone(h, pipe, "undo");
        SettingsCopierItem.redo(player);
        h.assertTrue(pipe.channels(WEST) != null, "Redo didn't paste the channels again");
        SettingsCopierItem.undo(player, 0);
        CopierSessions.remove(player.getUUID());
        checkUndone(h, pipe, "undo, redo, undo");
        h.succeed();
    }

    private static void checkUndone(GameTestHelper h, PipeDataBlockEntity pipe, String after) {
        h.assertTrue(pipe.channels(WEST) == null && pipe.filterEntry(WEST, 0, false, PipeKind.ITEMS).is(Items.COAL),
                "The Extract settings aren't back after " + after);
        h.assertTrue(pipe.filterEntry(WEST, 0, true, PipeKind.ITEMS).is(Items.DIRT) && pipe.priority(WEST) == 5,
                "The side's own Insert settings are gone after " + after + ": filter "
                        + pipe.filterEntry(WEST, 0, true, PipeKind.ITEMS) + ", priority " + pipe.priority(WEST));
    }
}
