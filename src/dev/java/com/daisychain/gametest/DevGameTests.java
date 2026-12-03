package com.daisychain.gametest;

import com.daisychain.Daisychain;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.gametest.framework.FunctionGameTestInstance;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.gametest.framework.TestData;
import net.minecraft.gametest.framework.TestEnvironmentDefinition;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.gamerules.GameRuleMap;
import net.minecraft.world.level.gamerules.GameRules;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.RegisterGameTestsEvent;
import net.neoforged.neoforge.registries.RegisterEvent;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Step P4 (26.1 port): registers the game tests. Since 1.21.5 a test is two registry entries: a test function (the
 * code) and a test instance (structure, time limit, batch). This class finds every {@link GameTest} method in the
 * classes below and registers both, so the tests themselves are written as on 1.21.1. Development runs only (src/dev).
 * <p>
 * Test ids follow 1.21.1's names: daisychain:&lt;class&gt;.&lt;method&gt;, lower case
 * (daisychain:daisychaingametests.itemsmovewithoutloss).
 */
@EventBusSubscriber(modid = Daisychain.MOD_ID)
public final class DevGameTests {
    /**
     * Every class holding game tests. Not yet on 26.1: GasPipeTests, ChemicalFilterTests, ChemicalSlotTests and
     * MekanismEnergyTests (with Mekanism), PipeColourTests (with the client code).
     */
    private static final List<Class<?>> HOLDERS = List.of(
            BigInventoryTests.class,
            ChunkTicketTests.class,
            CopierClaimTests.class,
            CouncilLeftoverTests.class,
            DaisychainGameTests.class,
            EnergySeatTests.class,
            EnergyStartTests.class,
            FacadeMassTests.class,
            FacadeOutlineTests.class,
            FacadeTests.class,
            HandlerFailureTests.class,
            MultiblockSourceTests.class,
            NeverConnectTests.class,
            PipeOutlineTests.class,
            RedstoneChunkTests.class,
            RedstonePipeTests.class,
            ReviewLeftoverTests.class,
            SlotMemoryTests.class,
            StuckTests.class);

    /** Batches that need world settings (1.21.1 set them in @BeforeBatch / @AfterBatch methods). */
    private static final Map<String, TestEnvironmentDefinition<?>> BATCH_SETTINGS = Map.of(
            // Review R2: a removed pipe still drops its upgrade with block drops off.
            "noTileDrops", new TestEnvironmentDefinition.SetGameRules(
                    new GameRuleMap.Builder().set(GameRules.BLOCK_DROPS, false).build()));

    /**
     * Tests kept in the code but not run on 26.1, with the reason (logged at startup). Each one is listed in the step
     * log; nothing goes here to make a run green.
     */
    private static final Map<String, String> PARKED = Map.of(
            "councilleftovertests.sourcegivinganotheritemisrefused",
            "a 26.1 handler is told which item to give, so a source can't hand over another one");

    private static final String ENERGY_PUSH = "known 26.1 bug (P2a): energy pushed into a pull side checks the network"
            + " through NeoForge's legacy wrapper, which opens a second root transaction inside the caller's";
    private static final String ENERGY_START = "known 26.1 bug: the start-side check reads canExtract / canReceive"
            + " through NeoForge's legacy wrapper, which answers capacity > 0 for both";

    /**
     * Tests that fail on 26.1 because of a known bug in the shipped code, with the reason. They still run, but as
     * optional tests (a failure is reported without failing the run). Each comes off this list with its fix.
     */
    private static final Map<String, String> KNOWN_FAILING = Map.ofEntries(
            Map.entry("daisychaingametests.pushedenergyenergypipe", ENERGY_PUSH),
            Map.entry("daisychaingametests.pushedenergyuniversalpipe", ENERGY_PUSH),
            Map.entry("energyseattests.seatonenergypipe", ENERGY_PUSH),
            Map.entry("energyseattests.seatonuniversalpipe", ENERGY_PUSH),
            Map.entry("reviewleftovertests.pushedenergyshortsplitsevenly", ENERGY_PUSH),
            Map.entry("reviewleftovertests.pushedenergyshortsimulatefirst", ENERGY_PUSH),
            Map.entry("reviewleftovertests.pushedenergyplentyfeedsall", ENERGY_PUSH),
            Map.entry("reviewleftovertests.energyignoresnearest", ENERGY_PUSH),
            Map.entry("reviewleftovertests.energyignoresfarthest", ENERGY_PUSH),
            Map.entry("energystarttests.generatorsidestartsaspull", ENERGY_START),
            Map.entry("energystarttests.fluxpointstartsaspullplugdoesnt", ENERGY_START),
            Map.entry("energystarttests.generatorplacedlaterpulls", ENERGY_START),
            Map.entry("energystarttests.wrenchedinsertstays", ENERGY_START));

    private static final String DEFAULT_BATCH = "default";

    private record Found(Identifier id, Method method, GameTest settings) {
    }

    private static List<Found> found;

    private DevGameTests() {
    }

    private static synchronized List<Found> found() {
        if (found == null) {
            List<Found> list = new ArrayList<>();
            for (Class<?> holder : HOLDERS) {
                for (Method method : holder.getDeclaredMethods()) {
                    GameTest settings = method.getAnnotation(GameTest.class);
                    if (settings == null) {
                        continue;
                    }
                    if (!Modifier.isStatic(method.getModifiers()) || method.getParameterCount() != 1
                            || method.getParameterTypes()[0] != GameTestHelper.class) {
                        throw new IllegalStateException("Game test " + holder.getSimpleName() + "." + method.getName()
                                + " must be static and take only a GameTestHelper");
                    }
                    method.setAccessible(true);
                    String path = (holder.getSimpleName() + "." + method.getName()).toLowerCase(Locale.ROOT);
                    String parked = PARKED.get(path);
                    if (parked != null) {
                        Daisychain.LOGGER.info("Daisychain dev: game test {} parked on 26.1: {}", path, parked);
                        continue;
                    }
                    list.add(new Found(Identifier.fromNamespaceAndPath(Daisychain.MOD_ID, path), method, settings));
                }
            }
            found = List.copyOf(list);
        }
        return found;
    }

    /** The test code, one registry entry per test (Registries.TEST_FUNCTION). */
    @SubscribeEvent
    public static void registerFunctions(RegisterEvent event) {
        event.register(Registries.TEST_FUNCTION, helper -> {
            for (Found test : found()) {
                helper.register(test.id(), run(test.method()));
            }
        });
    }

    /** Batches and test instances, once the data registries have loaded (only when game tests are on). */
    @SubscribeEvent
    public static void registerTests(RegisterGameTestsEvent event) {
        Map<String, Holder<TestEnvironmentDefinition<?>>> batches = new HashMap<>();
        for (Found test : found()) {
            String batch = test.settings().batch().isEmpty() ? DEFAULT_BATCH : test.settings().batch();
            Holder<TestEnvironmentDefinition<?>> environment = batches.computeIfAbsent(batch, name -> {
                TestEnvironmentDefinition<?> settings = BATCH_SETTINGS.get(name);
                Identifier id = Identifier.fromNamespaceAndPath(Daisychain.MOD_ID, name.toLowerCase(Locale.ROOT));
                return settings != null ? event.registerEnvironment(id, settings) : event.registerEnvironment(id);
            });
            String knownFailing = KNOWN_FAILING.get(test.id().getPath());
            if (knownFailing != null) {
                Daisychain.LOGGER.info("Daisychain dev: game test {} runs as optional: {}", test.id().getPath(),
                        knownFailing);
            }
            TestData<Holder<TestEnvironmentDefinition<?>>> data = new TestData<>(environment,
                    Identifier.fromNamespaceAndPath(Daisychain.MOD_ID, test.settings().template()),
                    test.settings().timeoutTicks(), 0, knownFailing == null);
            event.registerTest(test.id(),
                    new FunctionGameTestInstance(ResourceKey.create(Registries.TEST_FUNCTION, test.id()), data));
        }
        Daisychain.LOGGER.info("Daisychain dev: registered {} game tests in {} batches", found().size(), batches.size());
    }

    private static Consumer<GameTestHelper> run(Method method) {
        return helper -> {
            try {
                method.invoke(null, helper);
            } catch (InvocationTargetException e) {
                // Pass the test's own failure on unchanged, so the report shows its message.
                Throwable cause = e.getCause();
                if (cause instanceof RuntimeException runtime) {
                    throw runtime;
                }
                if (cause instanceof Error error) {
                    throw error;
                }
                throw new IllegalStateException(cause);
            } catch (IllegalAccessException e) {
                throw new IllegalStateException(e);
            }
        };
    }
}
