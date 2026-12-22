package com.daisychain.gametest;

import com.daisychain.Daisychain;
import com.daisychain.block.BasePipeBlock;
import com.daisychain.block.PipeDataBlockEntity;
import com.daisychain.net.PipeAccess;
import com.daisychain.registry.ModBlocks;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;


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
