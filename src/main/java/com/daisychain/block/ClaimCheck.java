package com.daisychain.block;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.player.Player;
import net.minecraftforge.common.util.BlockSnapshot;
import net.minecraftforge.event.ForgeEventFactory;

/**
 * Steps 132/133: may this player change this pipe, which they didn't click? (Mass facade click, Settings Copier
 * network paste, copier undo and redo.) Build rights and spawn protection first (BasePipeBlock.mayChange), then claim
 * mods: FTB Chunks and others guard claims through Forge's place and right-click events, not Level.mayInteract, so
 * without this a change could reach into someone else's claim. A place event for the pipe as it stands asks them;
 * cancelled = not allowed here. The pipe itself does not change. Recheck later menu edits too, since
 * permission may have changed since the original click.
 */
public final class ClaimCheck {
    private ClaimCheck() {
    }

    public static boolean mayChange(ServerLevel level, BlockPos pos, Player player) {
        return BasePipeBlock.mayChange(level, pos, player)
                && !ForgeEventFactory.onBlockPlace(player, BlockSnapshot.create(level.dimension(), level, pos), Direction.UP);
    }

    /** Step F132: shown on the action bar when a pipe's settings can't be opened or changed here. */
    public static void tellProtected(Player player) {
        if (!player.mayBuild()) {
            return; // adventure mode: no claim is to blame
        }
        player.displayClientMessage(Component.translatable("message.daisychain.pipe_protected"), true);
    }
}
