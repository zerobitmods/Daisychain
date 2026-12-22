package com.daisychain.gametest;

import com.daisychain.Daisychain;
import com.daisychain.block.PipeDataBlockEntity;
import com.daisychain.block.PipeKind;
import com.daisychain.filter.ItemFilter;
import com.daisychain.filter.MatchMode;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraftforge.gametest.GameTestHolder;
import net.minecraftforge.gametest.PrefixGameTestTemplate;
import net.minecraftforge.items.ItemStackHandler;

import static com.daisychain.gametest.SideTestKit.PIPE;
import static com.daisychain.gametest.SideTestKit.WEST;

/** What a filter accepts from saved data and from the block next to it. */
@GameTestHolder(Daisychain.MOD_ID)
@PrefixGameTestTemplate(false)
public final class FilterLoadTests {
    private static final String EMPTY = "empty";

    private FilterLoadTests() {
    }

    /**
     * A tag name longer than the 256 letters the slot packet may carry (only from edited data) disconnected everyone who
     * opened the side. The entry falls back to plain item matching; 256 letters still work.
     */
    @GameTest(template = EMPTY)
    public static void tooLongTagNameIsDropped(GameTestHelper h) {
        for (int length : new int[]{256, 257}) {
            ItemFilter filter = new ItemFilter();
            filter.set(3, new ItemStack(Items.STONE), h.getLevel().registryAccess());
            String name = "c:" + "a".repeat(length - 2);
            filter.setMatch(3, MatchMode.TAG, ResourceLocation.tryParse(name));
            ItemFilter loaded = new ItemFilter();
            loaded.load(filter.save(h.getLevel().registryAccess()), h.getLevel().registryAccess());
            String sent = SideTestKit.sendable(h, loaded.display(3));
            h.assertTrue(sent == null, "A slot with a " + length + " letter tag can't be sent: " + sent);
            boolean tag = SideTestKit.matchMode(loaded.display(3)) == MatchMode.TAG;
            h.assertTrue(tag == (length == 256) && loaded.isActive(), "Mode after loading " + length + " letters: tag "
                    + tag);
        }
        h.succeed();
    }

    /** "Add from block" with a full filter doesn't read the block, and lists each item once, first come first served. */
    @GameTest(template = EMPTY)
    public static void addFromBlockSkipsFullFilter(GameTestHelper h) {
        PipeDataBlockEntity pipe = SideTestKit.line(h);
        int[] reads = {0};
        ItemStackHandler many = new ItemStackHandler(100) {
            @Override
            public ItemStack getStackInSlot(int slot) {
                reads[0]++;
                return super.getStackInSlot(slot);
            }
        };
        for (int i = 0; i < 100; i++) {
            many.setStackInSlot(i, SideTestKit.named(i % 2 == 0 ? Items.STONE : Items.COAL, "number " + i));
        }
        SwitchableInventory.setHandler(h.absolutePos(PIPE.west()), many);
        h.setBlock(PIPE.west(), net.minecraft.world.level.block.Blocks.ENCHANTING_TABLE.defaultBlockState());
        int added = pipe.addFromNeighbor(h.getLevel(), pipe.getBlockPos(), WEST, false, PipeKind.ITEMS, 512);
        h.assertTrue(added == 2, added + " entries added (should be 2)");
        h.assertTrue(pipe.filterEntry(WEST, 0, false, PipeKind.ITEMS).getHoverName().getString().equals("number 0")
                && pipe.filterEntry(WEST, 1, false, PipeKind.ITEMS).getHoverName().getString().equals("number 1"),
                "Not the first stack of each item");
        var items = net.minecraft.core.registries.BuiltInRegistries.ITEM.stream()
                .filter(item -> item != Items.AIR && item != Items.STONE && item != Items.COAL).iterator();
        for (int i = 2; i < ItemFilter.SIZE; i++) {
            pipe.setFilterEntry(WEST, i, new ItemStack(items.next()), false, PipeKind.ITEMS);
        }
        reads[0] = 0;
        added = pipe.addFromNeighbor(h.getLevel(), pipe.getBlockPos(), WEST, false, PipeKind.ITEMS, 512);
        SwitchableInventory.set(h.absolutePos(PIPE.west()), false);
        h.assertTrue(added == 0 && reads[0] == 0, "A full filter: " + added + " added, " + reads[0] + " slots read");
        h.succeed();
    }

    /** Help texts are looked up by resource ("_fluid", "_gas"): a missing one shows its key to the player. */
    @GameTest(template = EMPTY)
    public static void everyFluidTextHasAGasText(GameTestHelper h) throws java.io.IOException {
        try (var in = Daisychain.class.getResourceAsStream("/assets/daisychain/lang/en_us.json")) {
            var texts = com.google.gson.JsonParser.parseReader(new java.io.InputStreamReader(in,
                    java.nio.charset.StandardCharsets.UTF_8)).getAsJsonObject();
            for (String key : texts.keySet()) {
                if (key.endsWith("_fluid")) {
                    String gas = key.substring(0, key.length() - "_fluid".length()) + "_gas";
                    h.assertTrue(texts.has(gas), "No text for " + gas);
                }
            }
        }
        h.succeed();
    }

    /**
     * An item without a tag can still carry a lot: 1.20.1 mods may keep an item's contents in a capability. The entry
     * keeps the item only, as it does for a big tag; it used to be saved with the pipe in full.
     */
    @GameTest(template = EMPTY)
    public static void bigCapabilityDataIsNotStored(GameTestHelper h) {
        var id = new ResourceLocation(Daisychain.MOD_ID, "test_contents");
        net.minecraftforge.common.MinecraftForge.EVENT_BUS.addGenericListener(ItemStack.class,
                (net.minecraftforge.event.AttachCapabilitiesEvent<ItemStack> event) -> {
                    if (event.getObject().getItem() == Items.KNOWLEDGE_BOOK) {
                        event.addCapability(id, new Contents());
                    }
                });
        ItemStack full = new ItemStack(Items.KNOWLEDGE_BOOK);
        full.getCapability(Contents.CONTENTS).ifPresent(contents -> ((Contents) contents).bytes = new byte[10_000]);
        h.assertTrue(full.save(new net.minecraft.nbt.CompoundTag()).sizeInBytes() > 10_000 && !full.hasTag(),
                "Setup: the item doesn't carry its contents outside its tag");
        ItemFilter filter = new ItemFilter();
        filter.set(0, full, null);
        int size = filter.save(null).sizeInBytes();
        h.assertTrue(size < 2_000, "One filter entry stores " + size + " bytes");
        h.assertTrue(filter.test(full, false), "The entry no longer matches its item");
        h.succeed();
    }

    /** Stands in for a mod's item that keeps an inventory in a capability. Offers its bytes as an "energy" capability. */
    private static final class Contents extends net.minecraftforge.energy.EnergyStorage
            implements net.minecraftforge.common.capabilities.ICapabilitySerializable<net.minecraft.nbt.Tag> {
        static final net.minecraftforge.common.capabilities.Capability<net.minecraftforge.energy.IEnergyStorage> CONTENTS =
                net.minecraftforge.common.capabilities.ForgeCapabilities.ENERGY;
        byte[] bytes = new byte[0];

        Contents() {
            super(0);
        }

        @Override
        public <T> net.minecraftforge.common.util.LazyOptional<T> getCapability(
                net.minecraftforge.common.capabilities.Capability<T> capability, net.minecraft.core.Direction side) {
            return CONTENTS.orEmpty(capability, net.minecraftforge.common.util.LazyOptional.of(() -> this));
        }

        @Override
        public net.minecraft.nbt.Tag serializeNBT() {
            return new net.minecraft.nbt.ByteArrayTag(bytes);
        }

        @Override
        public void deserializeNBT(net.minecraft.nbt.Tag tag) {
            bytes = ((net.minecraft.nbt.ByteArrayTag) tag).getAsByteArray();
        }
    }
}
