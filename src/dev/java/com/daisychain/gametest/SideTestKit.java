package com.daisychain.gametest;

import com.daisychain.block.BasePipeBlock;
import com.daisychain.block.PipeDataBlockEntity;
import com.daisychain.block.PipeKind;
import com.daisychain.block.SideState;
import com.daisychain.filter.FilterMatch;
import com.daisychain.filter.MatchMode;
import com.daisychain.item.CopiedSettings;
import com.daisychain.menu.PullSideMenu;
import com.daisychain.net.DaisychainNetwork;
import com.daisychain.registry.ModBlocks;
import com.daisychain.registry.ModDataComponents;
import com.daisychain.registry.ModItems;
import com.mojang.authlib.GameProfile;
import io.netty.buffer.Unpooled;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.Container;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.context.UseOnContext;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.common.util.FakePlayer;
import net.neoforged.neoforge.network.handling.IPayloadContext;

import javax.annotation.Nullable;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Shared setup for the tests of sides, clicks, screens and the Settings Copier: barrel (x 1), item pipe (x 2) pulling
 * from it, barrel (x 3), and a player whose hotbar messages can be read. What differs between Minecraft versions is
 * kept in here, so the tests read the same everywhere.
 */
final class SideTestKit {
    static final Direction WEST = Direction.WEST, EAST = Direction.EAST;
    static final BlockPos PIPE = new BlockPos(2, 1, 2);

    private SideTestKit() {
    }

    /** A server player without a connection that remembers the lines shown above its hotbar (as language keys). */
    static final class Clicker extends FakePlayer {
        final List<String> told = new ArrayList<>();

        Clicker(ServerLevel level) {
            super(level, new GameProfile(UUID.randomUUID(), "daisychain_test"));
        }

        @Override
        public void sendSystemMessage(Component message, boolean overlay) {
            told.add(message.getContents() instanceof TranslatableContents text ? text.getKey() : message.getString());
        }

        boolean wasTold(String key) {
            return told.contains(key);
        }
    }

    /** What a refused edit says. */
    static final String REFUSED = "message.daisychain.protected";

    static Clicker clicker(GameTestHelper h, boolean sneaking) {
        Clicker player = new Clicker(h.getLevel());
        player.getAbilities().mayBuild = true;
        BlockPos at = h.absolutePos(PIPE);
        player.setPos(at.getX(), at.getY(), at.getZ());
        player.setShiftKeyDown(sneaking);
        return player;
    }

    static PipeDataBlockEntity line(GameTestHelper h) {
        h.setBlock(PIPE.west(), Blocks.BARREL.defaultBlockState());
        h.setBlock(PIPE.east(), Blocks.BARREL.defaultBlockState());
        return pipe(h, PIPE, ModBlocks.ITEM_PIPE.get(), 1 << WEST.get3DDataValue());
    }

    static PipeDataBlockEntity pipe(GameTestHelper h, BlockPos pos, Block block, int pulls) {
        h.setBlock(pos, block.defaultBlockState());
        BlockPos at = h.absolutePos(pos);
        BasePipeBlock.refreshArms(h.getLevel(), at);
        BasePipeBlock.setPullSidesForTest(h.getLevel(), at, pulls);
        BasePipeBlock.ensureData(h.getLevel(), at);
        return data(h, pos);
    }

    static PipeDataBlockEntity data(GameTestHelper h, BlockPos pos) {
        BlockPos at = h.absolutePos(pos);
        PipeDataBlockEntity data = BasePipeBlock.getData(h.getLevel(), at, h.getLevel().getBlockState(at));
        if (data == null) {
            throw new IllegalStateException("No pipe settings at " + pos);
        }
        return data;
    }

    static Container inventory(GameTestHelper h, BlockPos pos) {
        return (Container) h.getLevel().getBlockEntity(h.absolutePos(pos));
    }

    static SideState side(GameTestHelper h, BlockPos pos, Direction side) {
        return h.getLevel().getBlockState(h.absolutePos(pos)).getValue(BasePipeBlock.propertyFor(side));
    }

    static BasePipeBlock block(GameTestHelper h, BlockPos pos) {
        return (BasePipeBlock) h.getLevel().getBlockState(h.absolutePos(pos)).getBlock();
    }

    /** A click on the end of one arm, or (side null) on the middle of the pipe. */
    private static BlockHitResult hit(GameTestHelper h, BlockPos pos, @Nullable Direction side) {
        BlockPos at = h.absolutePos(pos);
        Vec3 middle = Vec3.atCenterOf(at);
        return side == null ? new BlockHitResult(middle, Direction.UP, at, false)
                : new BlockHitResult(middle.add(side.getStepX() * 0.45, side.getStepY() * 0.45, side.getStepZ() * 0.45),
                        side, at, false);
    }

    /** The click a pipe handles itself (wrench, upgrade, facade, empty hand, energy pipe swap). */
    static void click(GameTestHelper h, Clicker player, ItemStack held, BlockPos pos, Direction side) {
        player.setItemInHand(InteractionHand.MAIN_HAND, held);
        BlockState state = h.getLevel().getBlockState(h.absolutePos(pos));
        state.useItemOn(player.getMainHandItem(), h.getLevel(), player, InteractionHand.MAIN_HAND, hit(h, pos, side));
    }

    static ItemStack named(net.minecraft.world.item.Item item, String name) {
        ItemStack stack = new ItemStack(item);
        stack.set(net.minecraft.core.component.DataComponents.CUSTOM_NAME, Component.literal(name));
        return stack;
    }

    static ItemStack wrench() {
        return new ItemStack(ModItems.BLOOM_WRENCH.get());
    }

    static ItemStack copier(@Nullable CopiedSettings settings) {
        ItemStack copier = new ItemStack(ModItems.SETTINGS_COPIER.get());
        if (settings != null) {
            copier.set(ModDataComponents.COPIED_SETTINGS.get(), settings);
        }
        return copier;
    }

    @Nullable
    static CopiedSettings held(ItemStack copier) {
        return copier.get(ModDataComponents.COPIED_SETTINGS.get());
    }

    /** A click with the Settings Copier on one side, or (side null) on the middle of the pipe. */
    static void useCopier(GameTestHelper h, Clicker player, ItemStack copier, BlockPos pos, @Nullable Direction side) {
        player.setItemInHand(InteractionHand.MAIN_HAND, copier);
        ModItems.SETTINGS_COPIER.get().useOn(new UseOnContext(player, InteractionHand.MAIN_HAND, hit(h, pos, side)));
    }

    static CompoundTag save(GameTestHelper h, PipeDataBlockEntity pipe) {
        return pipe.saveWithoutMetadata(h.getLevel().registryAccess());
    }

    static void load(GameTestHelper h, PipeDataBlockEntity pipe, CompoundTag saved) {
        pipe.loadWithComponents(TagValueInput.create(ProblemReporter.DISCARDING, h.getLevel().registryAccess(), saved));
    }

    /** Runs "<name> <position> <rest>" as the server. */
    static void command(GameTestHelper h, String name, BlockPos pos, String rest) {
        BlockPos at = h.absolutePos(pos);
        var server = h.getLevel().getServer();
        server.getCommands().performPrefixedCommand(server.createCommandSourceStack().withSuppressedOutput()
                .withPermission(net.minecraft.server.permissions.LevelBasedPermissionSet.OWNER), name + " " + at.getX() + " " + at.getY() + " " + at.getZ() + " " + rest);
    }

    /** How a filter slot's stack says it matches (plain item matching isn't marked). */
    static MatchMode matchMode(ItemStack shown) {
        FilterMatch match = shown.get(ModDataComponents.FILTER_MATCH.get());
        return match == null ? MatchMode.ITEM : MatchMode.byId(match.mode());
    }

    /** Null if this stack can be sent to a client, else what goes wrong. */
    @Nullable
    static String sendable(GameTestHelper h, ItemStack stack) {
        try {
            ItemStack.OPTIONAL_STREAM_CODEC.encode(new RegistryFriendlyByteBuf(Unpooled.buffer(),
                    h.getLevel().registryAccess()), stack);
            return null;
        } catch (RuntimeException e) {
            return e.toString();
        }
    }

    /** The server's half of a side's settings screen, opened for this player. */
    static PullSideMenu menu(Clicker player, PipeDataBlockEntity pipe, Direction side, boolean insert, int resource,
                             int channel) {
        try {
            var made = PullSideMenu.class.getDeclaredConstructor(int.class,
                    net.minecraft.world.entity.player.Inventory.class, BlockPos.class, Direction.class, boolean.class,
                    PipeKind.class, int.class, PipeDataBlockEntity.class, int.class);
            made.setAccessible(true);
            PullSideMenu menu = made.newInstance(7, player.getInventory(), pipe.getBlockPos(), side, insert, pipe.kind(),
                    resource, pipe, channel);
            menu.setView(false);
            player.containerMenu = menu;
            return menu;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Hands a client packet to its server handler, as if this player had sent it. */
    static void send(Clicker player, Object payload) {
        Object context = Proxy.newProxyInstance(SideTestKit.class.getClassLoader(), new Class<?>[]{IPayloadContext.class},
                (proxy, method, args) -> method.getName().equals("player") ? player : null);
        try {
            for (Method method : DaisychainNetwork.class.getDeclaredMethods()) {
                if (method.getName().startsWith("handle") && method.getParameterTypes()[0] == payload.getClass()) {
                    method.setAccessible(true);
                    method.invoke(null, payload, context);
                    return;
                }
            }
        } catch (InvocationTargetException e) {
            throw new IllegalStateException(e.getCause());
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
        throw new IllegalStateException("No handler for " + payload);
    }
}
