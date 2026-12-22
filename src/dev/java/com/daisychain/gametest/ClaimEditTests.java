package com.daisychain.gametest;

import com.daisychain.Daisychain;
import com.daisychain.block.BasePipeBlock;
import com.daisychain.block.EnergyPipeBlock;
import com.daisychain.block.PipeDataBlockEntity;
import com.daisychain.item.CopiedSettings;
import com.daisychain.item.FacadeItem;
import com.daisychain.net.PipeAccess;
import com.daisychain.registry.ModBlocks;
import com.daisychain.registry.ModItems;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

import java.util.List;

import static com.daisychain.gametest.SideTestKit.EAST;
import static com.daisychain.gametest.SideTestKit.PIPE;
import static com.daisychain.gametest.SideTestKit.WEST;

/**
 * A claim can let a guest click (interact) and still refuse changes (build). TestClaims stands in for such a claim: it
 * refuses the build question only, so these clicks do reach the pipe.
 */
@GameTestHolder(Daisychain.MOD_ID)
@PrefixGameTestTemplate(false)
public final class ClaimEditTests {
    private static final String EMPTY = "empty";

    private ClaimEditTests() {
    }

    /** Wrench, upgrade, facade and empty-hand clicks change nothing in a claim that refuses building, and say why. */
    @GameTest(template = EMPTY)
    public static void directClicksAskTheClaim(GameTestHelper h) {
        PipeDataBlockEntity pipe = SideTestKit.line(h);
        pipe.setUpgradeLevel(WEST, 2);
        BlockPos at = pipe.getBlockPos();
        TestClaims.refuse(at);
        try {
            var guest = refused(h, true, ItemStack.EMPTY);
            h.assertTrue(pipe.upgradeLevel(WEST) == 2 && guest.getMainHandItem().isEmpty(), "A guest took the upgrade");
            refused(h, true, SideTestKit.wrench());
            h.assertTrue(BasePipeBlock.isPullSide(h.getLevel(), at, h.getLevel().getBlockState(at), WEST)
                    && !pipe.isDisconnected(WEST), "A guest changed the side with a wrench");
            guest = refused(h, false, new ItemStack(ModItems.upgradeFor(3)));
            h.assertTrue(pipe.upgradeLevel(WEST) == 2 && guest.getMainHandItem().getCount() == 1,
                    "A guest swapped the upgrade");
            refused(h, false, FacadeItem.of(Blocks.STONE.defaultBlockState(), 1));
            h.assertTrue(!pipe.hasCover(), "A guest covered the pipe");
            pipe.setCover(Blocks.STONE.defaultBlockState());
            refused(h, true, ItemStack.EMPTY);
            h.assertTrue(pipe.hasCover(), "A guest took the cover");
        } finally {
            TestClaims.allow(at);
        }
        var owner = SideTestKit.clicker(h, true);
        SideTestKit.click(h, owner, ItemStack.EMPTY, PIPE, WEST);
        SideTestKit.click(h, owner, ItemStack.EMPTY, PIPE, WEST);
        h.assertTrue(!pipe.hasCover() && pipe.upgradeLevel(WEST) == 0, "The owner's clicks stopped working");
        SideTestKit.click(h, owner, SideTestKit.wrench(), PIPE, WEST);
        h.assertTrue(!owner.wasTold(SideTestKit.REFUSED), "The owner was refused");
        h.succeed();
    }

    private static SideTestKit.Clicker refused(GameTestHelper h, boolean sneaking, ItemStack held) {
        var guest = SideTestKit.clicker(h, sneaking);
        SideTestKit.click(h, guest, held, PIPE, WEST);
        h.assertTrue(guest.wasTold(SideTestKit.REFUSED), "No reason given for " + held + "; told: " + guest.told);
        return guest;
    }

    /** In adventure mode nothing changes either, but no claim is to blame, so none is mentioned. */
    @GameTest(template = EMPTY)
    public static void adventureModeIsNotAClaim(GameTestHelper h) {
        PipeDataBlockEntity pipe = SideTestKit.line(h);
        var player = SideTestKit.clicker(h, true);
        player.getAbilities().mayBuild = false;
        SideTestKit.click(h, player, SideTestKit.wrench(), PIPE, WEST);
        BlockPos at = pipe.getBlockPos();
        h.assertTrue(BasePipeBlock.isPullSide(h.getLevel(), at, h.getLevel().getBlockState(at), WEST)
                && !pipe.isDisconnected(WEST), "The wrench worked in adventure mode");
        h.assertTrue(player.told.isEmpty(), "Told: " + player.told);
        h.succeed();
    }

    /** The Settings Copier's paste onto one side asks too. */
    @GameTest(template = EMPTY)
    public static void copierSidePasteAsksTheClaim(GameTestHelper h) {
        PipeDataBlockEntity pipe = SideTestKit.line(h);
        CompoundTag settings = new CompoundTag();
        settings.putByte("Distribution", (byte) 1);
        var copy = new CopiedSettings(false, BuiltInRegistries.BLOCK.getKey(ModBlocks.ITEM_PIPE.get()).toString(), settings);
        var guest = SideTestKit.clicker(h, true);
        TestClaims.refuse(pipe.getBlockPos());
        try {
            SideTestKit.useCopier(h, guest, SideTestKit.copier(copy), PIPE, WEST);
            SideTestKit.useCopier(h, guest, SideTestKit.copier(copy), PIPE, WEST);
        } finally {
            TestClaims.allow(pipe.getBlockPos());
        }
        h.assertTrue(pipe.distribution(WEST).ordinal() == 0, "A guest pasted over the side's settings");
        h.assertTrue(guest.wasTold(SideTestKit.REFUSED), "No reason given; told: " + guest.told);
        SideTestKit.useCopier(h, guest, SideTestKit.copier(copy), PIPE, WEST);
        SideTestKit.useCopier(h, guest, SideTestKit.copier(copy), PIPE, WEST);
        h.assertTrue(pipe.distribution(WEST).ordinal() == 1, "An allowed paste did nothing; told: " + guest.told);
        com.daisychain.item.CopierSessions.remove(guest.getUUID());
        h.succeed();
    }

    /** Swapping an energy pipe's tier asks: the clicked pipe, and each pipe of an FTB Ultimine selection. */
    @GameTest(template = EMPTY)
    public static void energySwapAsksTheClaim(GameTestHelper h) {
        for (int x = 1; x <= 3; x++) {
            SideTestKit.pipe(h, new BlockPos(x, 1, 2), ModBlocks.energyPipes()[0], 0);
        }
        BlockPos refused = h.absolutePos(PIPE);
        var player = SideTestKit.clicker(h, true);
        ItemStack iron = new ItemStack(ModBlocks.energyPipes()[1], 5);
        int swapped;
        TestClaims.refuse(refused);
        try {
            SideTestKit.click(h, player, iron.copy(), PIPE, Direction.UP);
            h.assertBlockPresent(ModBlocks.energyPipes()[0], PIPE);
            h.assertTrue(player.wasTold(SideTestKit.REFUSED), "No reason given; told: " + player.told);
            player.setItemInHand(InteractionHand.MAIN_HAND, iron);
            swapped = EnergyPipeBlock.swapMany(h.getLevel(), player, iron, List.of(refused.west(), refused, refused.east()));
        } finally {
            TestClaims.allow(refused);
        }
        h.assertBlockPresent(ModBlocks.energyPipes()[0], PIPE);
        h.assertBlockPresent(ModBlocks.energyPipes()[1], PIPE.west());
        h.assertBlockPresent(ModBlocks.energyPipes()[1], PIPE.east());
        h.assertTrue(swapped == 2 && iron.getCount() == 3, "Swapped " + swapped + ", " + iron.getCount() + " left of 5");
        SideTestKit.click(h, player, iron, PIPE, Direction.UP);
        h.assertBlockPresent(ModBlocks.energyPipes()[1], PIPE);
        h.succeed();
    }

    /** Every refusal gives a reason: placing next to a protected pipe, a link's far end, the screens' packets. */
    @GameTest(template = EMPTY)
    public static void claimRefusalsAreTold(GameTestHelper h) {
        PipeDataBlockEntity pipe = SideTestKit.pipe(h, PIPE, ModBlocks.ITEM_PIPE.get(), 1 << EAST.get3DDataValue());
        BlockPos at = pipe.getBlockPos();
        TestClaims.refuse(at);
        try {
            // A pipe placed where the protected one pulls from would change it.
            var guest = SideTestKit.clicker(h, false);
            BlockPos spot = PIPE.east();
            h.setBlock(spot.below(), Blocks.STONE.defaultBlockState());
            BlockPos floor = h.absolutePos(spot.below());
            guest.setItemInHand(InteractionHand.MAIN_HAND, new ItemStack(ModBlocks.ITEM_PIPE.get()));
            var state = ModBlocks.ITEM_PIPE.get().getStateForPlacement(new BlockPlaceContext(new UseOnContext(guest,
                    InteractionHand.MAIN_HAND, new BlockHitResult(Vec3.atCenterOf(floor).add(0, 0.5, 0), Direction.UP,
                    floor, false))));
            h.assertTrue(state == null, "Setup: the placement wasn't refused");
            h.assertTrue(guest.wasTold(SideTestKit.REFUSED), "Placement refused without a reason; told: " + guest.told);

            // An edit in an open screen, and a packet of the Pipe sides screen.
            guest = SideTestKit.clicker(h, false);
            h.assertTrue(!SideTestKit.menu(guest, pipe, EAST, false, 0, 0).mayEdit(guest), "Setup: the edit wasn't refused");
            h.assertTrue(guest.wasTold(SideTestKit.REFUSED), "Edit refused without a reason; told: " + guest.told);
            guest = SideTestKit.clicker(h, false);
            PipeAccess.grant(guest, at);
            h.assertTrue(!PipeAccess.allowed(guest, h.getLevel(), at), "Setup: the packet wasn't refused");
            PipeAccess.remove(guest.getUUID());
            h.assertTrue(guest.wasTold(SideTestKit.REFUSED), "Packet refused without a reason; told: " + guest.told);

            // Switching a link off changes the protected pipe at its far end too.
            BlockPos free = PIPE.west();
            SideTestKit.pipe(h, free, ModBlocks.ITEM_PIPE.get(), 0);
            guest = SideTestKit.clicker(h, true);
            SideTestKit.block(h, free).setSideModeFromScreen(h.getLevel(), h.absolutePos(free), EAST, guest,
                    BasePipeBlock.MODE_DISCONNECTED);
            h.assertTrue(!pipe.isDisconnected(WEST), "Setup: the link edit wasn't refused");
            h.assertTrue(guest.wasTold(SideTestKit.REFUSED), "Link edit refused without a reason; told: " + guest.told);
        } finally {
            TestClaims.allow(at);
        }
        h.succeed();
    }
}
