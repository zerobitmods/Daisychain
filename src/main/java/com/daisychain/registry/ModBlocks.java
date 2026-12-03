package com.daisychain.registry;

import com.daisychain.Daisychain;
import com.daisychain.block.EnergyPipeBlock;
import com.daisychain.block.BasePipeBlock;
import com.daisychain.block.FluidPipeBlock;
import com.daisychain.block.GasPipeBlock;
import com.daisychain.block.ItemPipeBlock;
import com.daisychain.block.RedstonePipeBlock;
import com.daisychain.block.UniversalPipeBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.SoundType;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.material.MapColor;
import net.minecraft.world.level.material.PushReaction;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.registries.DeferredBlock;
import net.neoforged.neoforge.registries.DeferredRegister;

// 26.1 port: blocks are made through registerBlock, which gives their properties the block's id (required since 1.21.2).
public final class ModBlocks {
    public static final DeferredRegister.Blocks BLOCKS = DeferredRegister.createBlocks(Daisychain.MOD_ID);

    public static final DeferredBlock<ItemPipeBlock> ITEM_PIPE =
            BLOCKS.registerBlock("item_pipe", ItemPipeBlock::new, ModBlocks::pipeProperties);
    public static final DeferredBlock<FluidPipeBlock> FLUID_PIPE =
            BLOCKS.registerBlock("fluid_pipe", FluidPipeBlock::new,
                    () -> pipeProperties().mapColor(MapColor.WATER));
    /** Step 84: energy pipe tiers. The basic one keeps its old id, so existing worlds keep their pipes. */
    public static final DeferredBlock<EnergyPipeBlock> ENERGY_PIPE = energyPipe(0, "energy_pipe");
    public static final DeferredBlock<EnergyPipeBlock> IRON_ENERGY_PIPE = energyPipe(1, "iron_energy_pipe");
    public static final DeferredBlock<EnergyPipeBlock> GOLD_ENERGY_PIPE = energyPipe(2, "gold_energy_pipe");
    public static final DeferredBlock<EnergyPipeBlock> DIAMOND_ENERGY_PIPE = energyPipe(3, "diamond_energy_pipe");
    public static final DeferredBlock<EnergyPipeBlock> NETHERITE_ENERGY_PIPE = energyPipe(4, "netherite_energy_pipe");
    public static final DeferredBlock<EnergyPipeBlock> NETHER_STAR_ENERGY_PIPE =
            energyPipe(5, "nether_star_energy_pipe");
    public static final DeferredBlock<UniversalPipeBlock> UNIVERSAL_PIPE =
            BLOCKS.registerBlock("universal_pipe", UniversalPipeBlock::new,
                    () -> pipeProperties().mapColor(MapColor.COLOR_BLACK));
    /** Step 161: carries an on / off redstone signal along its line (RedstonePipeBlock). */
    public static final DeferredBlock<RedstonePipeBlock> REDSTONE_PIPE =
            BLOCKS.registerBlock("redstone_pipe", RedstonePipeBlock::new,
                    () -> pipeProperties().mapColor(MapColor.COLOR_RED));
    /** Step 171: carries Mekanism chemicals (GasPipeBlock). Always registered; only shown and crafted with Mekanism. */
    public static final DeferredBlock<GasPipeBlock> GAS_PIPE =
            BLOCKS.registerBlock("gas_pipe", GasPipeBlock::new,
                    () -> pipeProperties().mapColor(MapColor.COLOR_MAGENTA));

    /**
     * Step 134 (transparent facade): the "block" a transparent facade covers a pipe with. Never placed in the world by
     * the mod and has no item; it only exists so the facade code (apply, swap, remove, drops, mass apply, icon) treats
     * it like any other cover. Its model is the wrench-only hologram cube. If someone /setblocks it: no collision,
     * breaks instantly, drops nothing, anything can replace it.
     */
    public static final DeferredBlock<Block> TRANSPARENT_COVER = BLOCKS.registerBlock("transparent_cover", Block::new,
            () -> BlockBehaviour.Properties.of()
                    .noCollision()
                    .noOcclusion()
                    .instabreak()
                    .noLootTable()
                    .replaceable()
                    .sound(SoundType.GLASS)
                    .pushReaction(PushReaction.DESTROY)
                    .isRedstoneConductor((state, level, pos) -> false)
                    .isSuffocating((state, level, pos) -> false)
                    .isViewBlocking((state, level, pos) -> false));

    private ModBlocks() {
    }

    private static DeferredBlock<EnergyPipeBlock> energyPipe(int tier, String id) {
        return BLOCKS.registerBlock(id, properties -> new EnergyPipeBlock(tier, properties),
                () -> pipeProperties().mapColor(MapColor.COLOR_GREEN));
    }

    /** Every energy pipe block, basic first (index = tier). */
    public static EnergyPipeBlock[] energyPipes() {
        return new EnergyPipeBlock[]{ENERGY_PIPE.get(), IRON_ENERGY_PIPE.get(), GOLD_ENERGY_PIPE.get(),
                DIAMOND_ENERGY_PIPE.get(), NETHERITE_ENERGY_PIPE.get(), NETHER_STAR_ENERGY_PIPE.get()};
    }

    /** Every pipe block: item, fluid, all energy tiers, universal, redstone (step 161), gas (step 171). */
    public static Block[] allPipes() {
        return new Block[]{ITEM_PIPE.get(), FLUID_PIPE.get(), ENERGY_PIPE.get(), IRON_ENERGY_PIPE.get(),
                GOLD_ENERGY_PIPE.get(), DIAMOND_ENERGY_PIPE.get(), NETHERITE_ENERGY_PIPE.get(),
                NETHER_STAR_ENERGY_PIPE.get(), UNIVERSAL_PIPE.get(), REDSTONE_PIPE.get(), GAS_PIPE.get()};
    }

    private static BlockBehaviour.Properties pipeProperties() {
        return BlockBehaviour.Properties.of()
                .mapColor(MapColor.METAL)
                // Quick to mine (0.5), but as blast resistant as stone (6) so creepers don't wreck networks.
                .strength(0.5F, 6.0F)
                .sound(SoundType.METAL)
                .noOcclusion()
                // Step 127 (facades step 3): an opaque cover makes the pipe act like stone for redstone, suffocation and
                // mob spawning; see-through covers and bare pipes like glass (none of those).
                .isRedstoneConductor((state, level, pos) -> BasePipeBlock.isSolidCover(state, level, pos))
                .isSuffocating((state, level, pos) -> BasePipeBlock.isSolidCover(state, level, pos))
                .isViewBlocking((state, level, pos) -> BasePipeBlock.isSolidCover(state, level, pos))
                .isValidSpawn((state, level, pos, type) -> BasePipeBlock.isSolidCover(state, level, pos)
                        && state.isFaceSturdy(level, pos, net.minecraft.core.Direction.UP))
                // Count as solid so flowing water and lava can't wash pipes away (thin blocks aren't solid by default).
                .forceSolidOn()
                // Pistons can't push or break pipes.
                .pushReaction(PushReaction.BLOCK);
    }

    public static void register(IEventBus modEventBus) {
        BLOCKS.register(modEventBus);
    }
}
