package com.daisychain.gametest;

import com.daisychain.Daisychain;
import com.daisychain.block.BasePipeBlock;
import com.daisychain.block.PipeDataBlockEntity;
import com.daisychain.block.PipeKind;
import com.daisychain.block.SideState;
import com.daisychain.compat.Chemicals;
import com.daisychain.registry.ModBlocks;
import com.daisychain.registry.ModItems;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.CraftingInput;
import net.minecraft.world.item.crafting.RecipeType;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;

/**
 * Step 171: the gas pipe block and the Mekanism hookup. With Mekanism a gas pipe connects to a chemical tank (found by
 * its registry name, so this class names no Mekanism class) and not to a chest; gas pipes link with each other with or
 * without Mekanism. With the hookup switched off (as if a Mekanism update broke it), gas pipes don't connect to the
 * tank and item pipes still move items.
 */
public final class GasPipeTests {
    private static final String EMPTY = "empty";
    private static final Identifier TANK = Identifier.fromNamespaceAndPath("mekanism", "basic_chemical_tank");

    private GasPipeTests() {
    }

    private static SideState side(GameTestHelper helper, BlockPos pos, Direction direction) {
        return helper.getLevel().getBlockState(helper.absolutePos(pos)).getValue(BasePipeBlock.propertyFor(direction));
    }

    /** A gas pipe with a chemical tank north (only with Mekanism), a chest south and another gas pipe east. */
    private static void gasPipeWithNeighbours(GameTestHelper helper, BlockPos pipe) {
        if (Chemicals.mekanismLoaded()) {
            Block tank = BuiltInRegistries.BLOCK.get(TANK);
            helper.assertTrue(tank != Blocks.AIR, "Setup: Mekanism is loaded but has no " + TANK);
            helper.setBlock(pipe.north(), tank.defaultBlockState());
            chemicalSidesOn(helper, pipe.north());
        }
        helper.setBlock(pipe.south(), Blocks.CHEST.defaultBlockState());
        helper.setBlock(pipe.east(), ModBlocks.GAS_PIPE.get().defaultBlockState());
        helper.setBlock(pipe, ModBlocks.GAS_PIPE.get().defaultBlockState());
        for (BlockPos pos : new BlockPos[] {pipe, pipe.east()}) {
            BasePipeBlock.refreshArms(helper.getLevel(), helper.absolutePos(pos));
        }
    }

    /**
     * A Mekanism block placed by command has every chemical side set to "none" (a player's gets Mekanism's defaults from
     * the item), so it offers chemicals nowhere. Switches every side to input / output (side config "config2", the
     * chemical one, value 7), the way a player sets it with the side config screen.
     */
    static void chemicalSidesOn(GameTestHelper helper, BlockPos pos) {
        BlockPos at = helper.absolutePos(pos);
        BlockEntity blockEntity = helper.getLevel().getBlockEntity(at);
        helper.assertTrue(blockEntity != null, "Setup: no block entity at " + pos);
        var registries = helper.getLevel().registryAccess();
        CompoundTag tag = blockEntity.saveWithoutMetadata(registries);
        CompoundTag config = tag.getCompound("component_config");
        config.putIntArray("config2", new int[] {7, 7, 7, 7, 7, 7});
        tag.put("component_config", config);
        blockEntity.loadWithComponents(tag, registries);
        helper.getLevel().invalidateCapabilities(at);
    }

    @GameTest(template = EMPTY)
    public static void gasPipeConnects(GameTestHelper helper) {
        BlockPos pipe = new BlockPos(4, 1, 2);
        gasPipeWithNeighbours(helper, pipe);
        if (Chemicals.mekanismLoaded()) {
            helper.assertTrue(side(helper, pipe, Direction.NORTH) == SideState.CONNECTED, "No arm to the chemical tank");
        }
        helper.assertTrue(side(helper, pipe, Direction.SOUTH) == SideState.NONE, "Arm into a chest");
        helper.assertTrue(side(helper, pipe, Direction.EAST) == SideState.CONNECTED, "Gas pipes didn't link");
        helper.succeed();
    }

    // ---------------------------------------------------------------- step 173: recipe only with Mekanism

    /**
     * The gas pipe recipe loads only with Mekanism: steel / glass, circuit, glass / steel makes 8 (step 175; was 16), with Mekanism's own
     * steel and Basic Control Circuit (found through the c:ingots/steel and c:circuits/basic tags).
     */
    @GameTest(template = EMPTY)
    public static void gasPipeRecipeOnlyWithMekanism(GameTestHelper helper) {
        ServerLevel level = helper.getLevel();
        boolean loaded = level.getRecipeManager()
                .byKey(Identifier.fromNamespaceAndPath(Daisychain.MOD_ID, "gas_pipe")).isPresent();
        helper.assertTrue(loaded == Chemicals.mekanismLoaded(), "Gas pipe recipe loaded: " + loaded + ", Mekanism: "
                + Chemicals.mekanismLoaded());
        if (Chemicals.mekanismLoaded()) {
            ItemStack steel = new ItemStack(BuiltInRegistries.ITEM.get(Identifier.fromNamespaceAndPath("mekanism", "ingot_steel")));
            ItemStack circuit = new ItemStack(BuiltInRegistries.ITEM.get(
                    Identifier.fromNamespaceAndPath("mekanism", "basic_control_circuit")));
            ItemStack glass = new ItemStack(Items.GLASS);
            CraftingInput input = CraftingInput.of(3, 3, java.util.List.of(steel, steel, steel, glass, circuit, glass,
                    steel, steel, steel));
            ItemStack out = level.getRecipeManager().getRecipeFor(RecipeType.CRAFTING, input, level)
                    .map(recipe -> recipe.value().assemble(input, level.registryAccess())).orElse(ItemStack.EMPTY);
            helper.assertTrue(out.is(ModItems.GAS_PIPE.get()) && out.getCount() == 8, "Crafted " + out);
        }
        helper.succeed();
    }

    // ---------------------------------------------------------------- hookup switched off (own batch: it's global)

    @BeforeBatch(batch = "gasHookupOff")
    public static void hookupOff(ServerLevel level) {
        Chemicals.setBrokenForTest(true);
    }

    @AfterBatch(batch = "gasHookupOff")
    public static void hookupOn(ServerLevel level) {
        Chemicals.setBrokenForTest(false);
    }

    @GameTest(template = EMPTY, batch = "gasHookupOff", timeoutTicks = 200)
    public static void hookupOffRestKeepsWorking(GameTestHelper helper) {
        helper.assertFalse(Chemicals.available(), "Setup: gas is still on");
        BlockPos pipe = new BlockPos(4, 1, 2);
        gasPipeWithNeighbours(helper, pipe);
        helper.assertTrue(side(helper, pipe, Direction.NORTH) == SideState.NONE, "Arm to the tank with gas off");
        helper.assertTrue(side(helper, pipe, Direction.EAST) == SideState.CONNECTED, "Gas pipes stopped linking");
        // Items still move: chest -> 3 item pipes -> chest.
        BlockPos from = new BlockPos(1, 1, 5);
        BlockPos to = new BlockPos(5, 1, 5);
        helper.setBlock(from, Blocks.CHEST.defaultBlockState());
        helper.setBlock(to, Blocks.CHEST.defaultBlockState());
        if (helper.getLevel().getBlockEntity(helper.absolutePos(from)) instanceof ChestBlockEntity chest) {
            chest.setItem(0, new ItemStack(Items.COBBLESTONE, 64));
        }
        for (int i = 1; i <= 3; i++) {
            helper.setBlock(from.east(i), ModBlocks.ITEM_PIPE.get().defaultBlockState());
        }
        for (int i = 1; i <= 3; i++) {
            BasePipeBlock.refreshArms(helper.getLevel(), helper.absolutePos(from.east(i)));
        }
        BasePipeBlock.setPullSidesForTest(helper.getLevel(), helper.absolutePos(from.east()),
                1 << Direction.WEST.get3DDataValue());
        helper.succeedWhen(() -> helper.assertTrue(count(helper, to) == 64, "Items moved: " + count(helper, to)));
    }

    // ---------------------------------------------------------------- step 172: chemicals move

    static final BlockPos TANK_A = new BlockPos(1, 1, 2);
    static final BlockPos TANK_B = new BlockPos(5, 1, 2);

    /** Tank A (filled with hydrogen) -> three gas pipes, pulling from A -> tank B (or another block at B). */
    static void gasLine(GameTestHelper helper, long hydrogen, @javax.annotation.Nullable Block atB) {
        gasLine(helper, hydrogen, atB, ModBlocks.GAS_PIPE.get());
    }

    static void gasLine(GameTestHelper helper, long hydrogen, @javax.annotation.Nullable Block atB, Block pipe) {
        gasLineAt(helper, 2, hydrogen, atB, pipe);
    }

    /** The same line along row z: tank A at (1,1,z), pipes x 2..4, tank B (or atB) at (5,1,z). */
    static void gasLineAt(GameTestHelper helper, int z, long hydrogen, @javax.annotation.Nullable Block atB, Block pipe) {
        Block tank = BuiltInRegistries.BLOCK.get(TANK);
        BlockPos tankA = new BlockPos(1, 1, z);
        BlockPos tankB = new BlockPos(5, 1, z);
        helper.setBlock(tankA, tank.defaultBlockState());
        chemicalSidesOn(helper, tankA);
        if (atB == null) {
            helper.setBlock(tankB, tank.defaultBlockState());
            chemicalSidesOn(helper, tankB);
        } else {
            helper.setBlock(tankB, atB.defaultBlockState());
        }
        if (hydrogen > 0) {
            long in = MekanismTestKit.fill(helper.getLevel(), helper.absolutePos(tankA), "mekanism:hydrogen", hydrogen);
            helper.assertTrue(in == hydrogen, "Setup: tank A took " + in + " mB");
        }
        for (int x = 2; x <= 4; x++) {
            helper.setBlock(new BlockPos(x, 1, z), pipe.defaultBlockState());
        }
        for (int x = 2; x <= 4; x++) {
            BasePipeBlock.refreshArms(helper.getLevel(), helper.absolutePos(new BlockPos(x, 1, z)));
        }
        BasePipeBlock.setPullSidesForTest(helper.getLevel(), helper.absolutePos(new BlockPos(2, 1, z)),
                1 << Direction.WEST.get3DDataValue());
    }

    static long gas(GameTestHelper helper, BlockPos pos) {
        return MekanismTestKit.amount(helper.getLevel(), helper.absolutePos(pos));
    }

    /** All the hydrogen goes from A to B; at no tick is there more than there was. */
    @GameTest(template = EMPTY, timeoutTicks = 200)
    public static void gasMovesBetweenTanks(GameTestHelper helper) {
        if (!Chemicals.mekanismLoaded()) {
            helper.succeed();
            return;
        }
        gasLine(helper, 8_000, null);
        helper.onEachTick(() -> {
            long total = gas(helper, TANK_A) + gas(helper, TANK_B);
            if (total != 8_000) {
                helper.fail("Hydrogen " + (total > 8_000 ? "made" : "lost") + ": " + total + " mB (should be 8000)");
            }
        });
        helper.succeedWhen(() -> {
            helper.assertTrue(gas(helper, TANK_B) == 8_000, "Tank B has " + gas(helper, TANK_B));
            helper.assertTrue(gas(helper, TANK_A) == 0, "Tank A still has " + gas(helper, TANK_A));
        });
    }

    /**
     * Not only gases: 4000 mB of redstone infusion goes from A to B (on 1.20.1 infusion is its own chemical type with
     * its own handler; on 1.21.1 one of the chemicals).
     */
    @GameTest(template = EMPTY, timeoutTicks = 200)
    public static void infusionMoves(GameTestHelper helper) {
        if (!Chemicals.mekanismLoaded()) {
            helper.succeed();
            return;
        }
        gasLine(helper, 0, null);
        long in = MekanismTestKit.fillInfusion(helper.getLevel(), helper.absolutePos(TANK_A), "mekanism:redstone", 4_000);
        helper.assertTrue(in == 4_000, "Setup: tank A took " + in + " mB of redstone");
        helper.succeedWhen(() -> {
            long b = MekanismTestKit.amountInfusion(helper.getLevel(), helper.absolutePos(TANK_B));
            long a = MekanismTestKit.amountInfusion(helper.getLevel(), helper.absolutePos(TANK_A));
            helper.assertTrue(b == 4_000 && a == 0, "Redstone: A " + a + ", B " + b + " (should be 0 and 4000)");
        });
    }

    /**
     * Step 180: a gas pipe hands chemicals to Mekanism's pressurized tubes. Tank A -> two gas pipes -> a basic
     * pressurized tube -> tank B: all 8000 mB arrive. (Before, the tube never connected to the pipe and took nothing:
     * Mekanism's tubes only connect to, and take from, a side whose neighbor offers a chemical handler.)
     */
    @GameTest(template = EMPTY, timeoutTicks = 300)
    public static void gasPipeFeedsMekanismTube(GameTestHelper helper) {
        if (!Chemicals.mekanismLoaded()) {
            helper.succeed();
            return;
        }
        Block tank = BuiltInRegistries.BLOCK.get(TANK);
        Block tube = BuiltInRegistries.BLOCK.get(Identifier.fromNamespaceAndPath("mekanism", "basic_pressurized_tube"));
        helper.assertTrue(tube != Blocks.AIR, "Setup: Mekanism has no basic_pressurized_tube");
        helper.setBlock(TANK_A, tank.defaultBlockState());
        chemicalSidesOn(helper, TANK_A);
        helper.setBlock(TANK_B, tank.defaultBlockState());
        chemicalSidesOn(helper, TANK_B);
        long in = MekanismTestKit.fill(helper.getLevel(), helper.absolutePos(TANK_A), "mekanism:hydrogen", 8_000);
        helper.assertTrue(in == 8_000, "Setup: tank A took " + in + " mB");
        helper.setBlock(new BlockPos(4, 1, 2), tube.defaultBlockState());
        for (int x = 2; x <= 3; x++) {
            helper.setBlock(new BlockPos(x, 1, 2), ModBlocks.GAS_PIPE.get().defaultBlockState());
        }
        for (int x = 2; x <= 3; x++) {
            BasePipeBlock.refreshArms(helper.getLevel(), helper.absolutePos(new BlockPos(x, 1, 2)));
        }
        BasePipeBlock.setPullSidesForTest(helper.getLevel(), helper.absolutePos(new BlockPos(2, 1, 2)),
                1 << Direction.WEST.get3DDataValue());
        helper.succeedWhen(() -> {
            helper.assertTrue(gas(helper, TANK_B) == 8_000, "Tank B has " + gas(helper, TANK_B) + " (A "
                    + gas(helper, TANK_A) + ")");
            helper.assertTrue(gas(helper, TANK_A) == 0, "Tank A still has " + gas(helper, TANK_A));
        });
    }

    /** Step 176: a universal pipe line carries hydrogen too (a new pull side has chemicals on). */
    @GameTest(template = EMPTY, timeoutTicks = 200)
    public static void universalCarriesGas(GameTestHelper helper) {
        if (!Chemicals.mekanismLoaded()) {
            helper.succeed();
            return;
        }
        gasLine(helper, 8_000, null, ModBlocks.UNIVERSAL_PIPE.get());
        helper.succeedWhen(() -> {
            helper.assertTrue(gas(helper, TANK_B) == 8_000, "Tank B has " + gas(helper, TANK_B));
            helper.assertTrue(gas(helper, TANK_A) == 0, "Tank A still has " + gas(helper, TANK_A));
        });
    }

    /** Keep in source 3000 mB: A stops at 3000, B gets the other 5000. */
    @GameTest(template = EMPTY, timeoutTicks = 200)
    public static void gasKeepsInSource(GameTestHelper helper) {
        if (!Chemicals.mekanismLoaded()) {
            helper.succeed();
            return;
        }
        gasLine(helper, 8_000, null);
        BlockPos pull = helper.absolutePos(new BlockPos(2, 1, 2));
        PipeDataBlockEntity data = BasePipeBlock.getData(helper.getLevel(), pull, helper.getLevel().getBlockState(pull));
        helper.assertTrue(data != null, "Setup: no pull side settings");
        data.applySetting(Direction.WEST, PipeDataBlockEntity.SETTING_KEEP, 3_000, PipeKind.CHEMICALS);
        helper.assertTrue(data.keepInSource(Direction.WEST, PipeKind.CHEMICALS) == 3_000, "Setup: Keep didn't stick");
        helper.runAfterDelay(100, () -> {
            helper.assertTrue(gas(helper, TANK_A) == 3_000, "Tank A has " + gas(helper, TANK_A) + " (keep 3000)");
            helper.assertTrue(gas(helper, TANK_B) == 5_000, "Tank B has " + gas(helper, TANK_B));
            helper.succeed();
        });
    }

    @BeforeBatch(batch = "gasThrows")
    public static void beforeThrows(ServerLevel level) {
        Chemicals.setBrokenForTest(false);
        if (Chemicals.mekanismLoaded()) {
            MekanismTestKit.throwingArmed = true;
        }
    }

    @AfterBatch(batch = "gasThrows")
    public static void afterThrows(ServerLevel level) {
        if (Chemicals.mekanismLoaded()) {
            MekanismTestKit.throwingArmed = false;
        }
        Chemicals.setBrokenForTest(false);
    }

    /**
     * A destination that accepts in simulation but throws when the hydrogen really arrives (a barrel with the test
     * handler): the hydrogen taken out goes back into tank A, and (step 184) gas stays on: a second line next to it
     * still delivers everything. Before step 184 one throwing block switched gas off for the whole server.
     */
    @GameTest(template = EMPTY, batch = "gasThrows", timeoutTicks = 200)
    public static void throwingHandlerLeavesGasOn(GameTestHelper helper) {
        if (!Chemicals.mekanismLoaded()) {
            helper.succeed();
            return;
        }
        gasLine(helper, 1_000, Blocks.BARREL);
        gasLineAt(helper, 4, 2_000, null, ModBlocks.GAS_PIPE.get());
        BlockPos otherB = new BlockPos(5, 1, 4);
        helper.runAfterDelay(30, () -> {
            helper.assertTrue(Chemicals.available(), "Gas switched off after one handler threw");
            helper.assertTrue(gas(helper, TANK_A) == 1_000, "Tank A has " + gas(helper, TANK_A) + " (should be back to 1000)");
        });
        helper.succeedWhen(() -> {
            helper.assertTrue(Chemicals.available(), "Gas switched off after one handler threw");
            helper.assertTrue(gas(helper, otherB) == 2_000, "The other line's tank B has " + gas(helper, otherB));
            helper.assertTrue(gas(helper, TANK_A) == 1_000, "Tank A has " + gas(helper, TANK_A) + " (should be back to 1000)");
            // Finished tests stay in the world: without this the barrel would keep throwing in later batches.
            helper.setBlock(TANK_B, Blocks.AIR.defaultBlockState());
        });
    }

    @BeforeBatch(batch = "gasBreaksMidRun")
    public static void beforeBreak(ServerLevel level) {
        Chemicals.setBrokenForTest(false);
    }

    @AfterBatch(batch = "gasBreaksMidRun")
    public static void afterBreak(ServerLevel level) {
        Chemicals.setBrokenForTest(false);
    }

    /**
     * Gas and items moving; the hookup breaks half way (as if Mekanism changed): gas stops where it is (nothing lost),
     * items keep moving.
     */
    @GameTest(template = EMPTY, batch = "gasBreaksMidRun", timeoutTicks = 200)
    public static void hookupBreaksMidRun(GameTestHelper helper) {
        if (!Chemicals.mekanismLoaded()) {
            helper.succeed();
            return;
        }
        gasLine(helper, 60_000, null);
        BlockPos from = new BlockPos(1, 1, 5);
        BlockPos to = new BlockPos(5, 1, 5);
        helper.setBlock(from, Blocks.CHEST.defaultBlockState());
        helper.setBlock(to, Blocks.CHEST.defaultBlockState());
        if (helper.getLevel().getBlockEntity(helper.absolutePos(from)) instanceof ChestBlockEntity chest) {
            for (int i = 0; i < 9; i++) {
                chest.setItem(i, new ItemStack(Items.COBBLESTONE, 64));
            }
        }
        for (int i = 1; i <= 3; i++) {
            helper.setBlock(from.east(i), ModBlocks.ITEM_PIPE.get().defaultBlockState());
        }
        for (int i = 1; i <= 3; i++) {
            BasePipeBlock.refreshArms(helper.getLevel(), helper.absolutePos(from.east(i)));
        }
        BasePipeBlock.setPullSidesForTest(helper.getLevel(), helper.absolutePos(from.east()),
                1 << Direction.WEST.get3DDataValue());
        long[] atBreak = new long[2];
        helper.runAfterDelay(25, () -> {
            helper.assertTrue(gas(helper, TANK_B) > 0, "Setup: no gas moved before the break (gas on: "
                    + Chemicals.available() + ", A " + gas(helper, TANK_A) + ", items moved " + count(helper, to) + ")");
            Chemicals.setBrokenForTest(true);
            atBreak[0] = gas(helper, TANK_B);
            atBreak[1] = count(helper, to);
        });
        helper.runAfterDelay(120, () -> {
            helper.assertTrue(gas(helper, TANK_A) + gas(helper, TANK_B) == 60_000,
                    "Hydrogen total " + (gas(helper, TANK_A) + gas(helper, TANK_B)));
            helper.assertTrue(gas(helper, TANK_B) == atBreak[0], "Gas kept moving after the break");
            helper.assertTrue(count(helper, to) > atBreak[1], "Items stopped after the gas hookup broke");
            helper.succeed();
        });
    }

    private static int count(GameTestHelper helper, BlockPos pos) {
        int total = 0;
        if (helper.getLevel().getBlockEntity(helper.absolutePos(pos)) instanceof ChestBlockEntity chest) {
            for (int i = 0; i < chest.getContainerSize(); i++) {
                total += chest.getItem(i).getCount();
            }
        }
        return total;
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
        var from = (PipeDataBlockEntity) h.getLevel().getBlockEntity(h.absolutePos(TANK_A.east()));
        var to = (PipeDataBlockEntity) h.getLevel().getBlockEntity(h.absolutePos(TANK_B.west()));
        if (mixed) {
            from.configureChannel(Direction.WEST,2,true,true,false);
            to.configureChannel(Direction.EAST,1,false,true,false);
        } else {
            from.configureChannel(Direction.WEST,6,false,true,false);
            to.configureChannel(Direction.EAST,6,true,true,false);
            to.configureChannel(Direction.EAST,0,true,false,false);
        }
        h.runAfterDelay(80,()->{
            long moved = GasPipeTests.gas(h,GasPipeTests.TANK_B);
            h.assertTrue(moved>0 && moved+GasPipeTests.gas(h,GasPipeTests.TANK_A)==8000,"Chemical loss");
            h.succeed();
        });
    }
}
