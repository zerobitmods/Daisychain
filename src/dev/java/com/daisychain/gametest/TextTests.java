package com.daisychain.gametest;

import com.daisychain.Daisychain;
import com.daisychain.block.Distribution;
import com.daisychain.block.PipeKind;
import com.daisychain.block.RedstoneMode;
import com.daisychain.config.DaisychainClientConfig;
import com.daisychain.config.DaisychainConfig;
import com.daisychain.menu.PullSideMenu;
import com.daisychain.network.SideStatus;
import com.electronwill.nightconfig.core.UnmodifiableConfig;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.gametest.framework.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.neoforged.neoforge.common.ModConfigSpec;
import net.neoforged.neoforge.gametest.GameTestHolder;
import net.neoforged.neoforge.gametest.PrefixGameTestTemplate;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** The English texts: every key the code uses is there, and takes the values it is given. No client needed. */
@GameTestHolder(Daisychain.MOD_ID)
@PrefixGameTestTemplate(false)
public final class TextTests {
    private static final String EMPTY = "empty";
    /** Texts of ours a key can start with. Block and item names are looked up by the game from their ids. */
    private static final Pattern KEY = Pattern.compile(
            "(screen|message|tooltip|jade|jei|hud|upgrade|key)\\.daisychain\\..*"
            + "|daisychain\\.(configuration|guide)\\..*");
    /** What Minecraft's translated texts understand; anything else ("%d") makes it show the raw text. */
    private static final Pattern PLACE = Pattern.compile("%(?:\\d+\\$)?(.?)");

    private TextTests() {
    }

    private static Map<String, String> texts() throws IOException {
        Map<String, String> texts = new HashMap<>();
        try (InputStream in = TextTests.class.getResourceAsStream("/assets/daisychain/lang/en_us.json")) {
            InputStreamReader reader = new InputStreamReader(in, StandardCharsets.UTF_8);
            JsonObject json = JsonParser.parseReader(reader).getAsJsonObject();
            json.entrySet().forEach(entry -> texts.put(entry.getKey(), entry.getValue().getAsString()));
        }
        return texts;
    }

    /**
     * Every text key written in the mod's code is in en_us.json; for one put together from pieces, some key starts with
     * its first piece. Reads the class files, so it covers the screens without opening them.
     */
    @GameTest(template = EMPTY)
    public static void everyKeyInTheCodeHasAText(GameTestHelper helper) throws IOException, URISyntaxException {
        Map<String, String> texts = texts();
        Set<String> constants = new TreeSet<>();
        Path root = Path.of(Daisychain.class.getResource("Daisychain.class").toURI()).getParent();
        try (Stream<Path> files = Files.walk(root)) {
            for (Path file : files.filter(path -> path.toString().endsWith(".class")).toList()) {
                try (InputStream in = Files.newInputStream(file)) {
                    addStrings(in, constants);
                }
            }
        }
        Set<String> missing = new TreeSet<>();
        int keys = 0;
        for (String constant : constants) {
            if (!KEY.matcher(constant).matches()) {
                continue;
            }
            keys++;
            int hole = constant.indexOf('\u0001'); // where javac puts the variable part of a joined text
            String piece = hole < 0 ? constant : constant.substring(0, hole);
            boolean whole = hole < 0 && !constant.endsWith(".");
            if (whole ? !texts.containsKey(piece) : texts.keySet().stream().noneMatch(key -> key.startsWith(piece))) {
                missing.add(constant);
            }
        }
        helper.assertTrue(keys > 200, "Only found " + keys + " text keys in the code; the scan is broken");
        helper.assertTrue(missing.isEmpty(), "No text for " + missing);
        helper.succeed();
    }

    /** Adds every string constant of a class file: in its constant pool, tag 8 points at the text with tag 1. */
    private static void addStrings(InputStream in, Set<String> out) throws IOException {
        DataInputStream data = new DataInputStream(new BufferedInputStream(in));
        data.readLong(); // magic and version
        int count = data.readUnsignedShort();
        String[] texts = new String[count];
        List<Integer> strings = new ArrayList<>();
        for (int i = 1; i < count; i++) {
            int tag = data.readUnsignedByte();
            switch (tag) {
                case 1 -> texts[i] = data.readUTF();
                case 8 -> strings.add(data.readUnsignedShort());
                case 5, 6 -> {
                    data.readLong();
                    i++; // long and double take two entries
                }
                case 15 -> {
                    data.readUnsignedByte();
                    data.readUnsignedShort();
                }
                case 7, 16, 19, 20 -> data.readUnsignedShort();
                default -> data.readInt();
            }
        }
        strings.forEach(index -> out.add(texts[index]));
    }

    /** The keys the code puts together: the per-resource help texts and the names of statuses and choices. */
    @GameTest(template = EMPTY)
    public static void builtKeysHaveTexts(GameTestHelper helper) throws IOException {
        Map<String, String> texts = texts();
        Set<String> missing = new TreeSet<>();
        String[] forAll = {"batch_help", "keep_help", "fill_help", "max_stock_help", "number_help", "keep_paused",
                "fill_paused", "max_stock_paused", "upgrade_rate"};
        String[] forFilters = {"entry_numbers_help", "entry_stock_help"};
        for (PipeKind kind : new PipeKind[] {PipeKind.ITEM, PipeKind.FLUID, PipeKind.ENERGY, PipeKind.GAS}) {
            for (String[] bases : kind.hasFilter() ? new String[][] {forAll, forFilters} : new String[][] {forAll}) {
                for (String base : bases) {
                    String plain = "screen.daisychain." + base;
                    String key = plain + kind.langSuffix();
                    if (!texts.containsKey(key)) {
                        missing.add(key);
                    } else if (places(texts.get(key)) != places(texts.get(plain))) {
                        missing.add(key + " (takes other values than " + plain + ")");
                    }
                }
            }
        }
        List<String> built = new ArrayList<>();
        int[] statuses = {SideStatus.STARTING, SideStatus.MOVING, SideStatus.WAITING, SideStatus.NOTHING_TO_PULL,
                SideStatus.NO_SOURCE, SideStatus.NO_DESTINATION, SideStatus.REDSTONE_OFF, SideStatus.WAITING_FOR_PULSE,
                SideStatus.SWITCHED_OFF, SideStatus.FACE_PAUSED, SideStatus.CHANNEL_OFF, SideStatus.NO_MATCHING_INSERT};
        for (int status : statuses) {
            built.add("screen.daisychain.status." + SideStatus.name(status));
            built.add("screen.daisychain.status." + SideStatus.name(status) + ".help");
        }
        for (RedstoneMode mode : RedstoneMode.values()) {
            built.add("screen.daisychain.redstone." + mode.getSerializedName());
        }
        for (Distribution distribution : Distribution.values()) {
            built.add("screen.daisychain.distribution." + distribution.getSerializedName());
        }
        built.stream().filter(key -> !texts.containsKey(key)).forEach(missing::add);
        helper.assertTrue(missing.isEmpty(), "No text for " + missing);
        helper.succeed();
    }

    /** The channel texts of the side screen take exactly the values PullSideScreen hands them. */
    @GameTest(template = EMPTY)
    public static void channelTextsTakeTheirValues(GameTestHelper helper) throws IOException {
        Map<String, Integer> values = Map.of("number", 1, "number_short", 1, "add", 1, "copy_from", 1,
                "copy_replace", 1, "hover", 2, "hover_off", 2, "hover_unused", 1);
        String prefix = "screen.daisychain.channel.";
        texts().forEach((key, text) -> {
            if (key.startsWith(prefix)) {
                int expected = values.getOrDefault(key.substring(prefix.length()), 0);
                helper.assertTrue(places(text) == expected,
                        key + " takes " + places(text) + " values, not " + expected);
            }
        });
        for (PullSideMenu.OverviewStatus status : PullSideMenu.OverviewStatus.values()) {
            helper.assertTrue(texts().containsKey(status.key), "No text for " + status);
        }
        helper.succeed();
    }

    /** Only %s, %1$s and %% work in a translated text. */
    @GameTest(template = EMPTY)
    public static void textsUsePlainPlaces(GameTestHelper helper) throws IOException {
        Set<String> wrong = new TreeSet<>();
        texts().forEach((key, text) -> {
            Matcher place = PLACE.matcher(text);
            while (place.find()) {
                if (!place.group(1).equals("s") && !place.group(1).equals("%")) {
                    wrong.add(key);
                }
            }
        });
        helper.assertTrue(wrong.isEmpty(), "Texts Minecraft can't fill in: " + wrong);
        helper.succeed();
    }

    /** How many values a text takes. */
    private static int places(String text) {
        int places = 0;
        Matcher place = PLACE.matcher(text);
        while (place.find()) {
            places += place.group(1).equals("s") ? 1 : 0;
        }
        return places;
    }

    /**
     * The config screen (mod list > Daisychain > Config) names every entry and section, as ConfigurationScreen looks
     * them up: its own translation key, else daisychain.configuration.(name). The only other fallback is the raw key.
     */
    @GameTest(template = EMPTY)
    public static void configEntriesHaveNames(GameTestHelper helper) throws IOException {
        Set<String> missing = new TreeSet<>();
        Map<String, String> texts = texts();
        for (ModConfigSpec spec : List.of(DaisychainClientConfig.SPEC, DaisychainConfig.SERVER_SPEC)) {
            checkConfig(spec, spec.getSpec(), new ArrayList<>(), texts, missing);
        }
        helper.assertTrue(missing.isEmpty(), "No name for config entries " + missing);
        helper.succeed();
    }

    private static void checkConfig(ModConfigSpec spec, UnmodifiableConfig section, List<String> path,
                                    Map<String, String> texts, Set<String> missing) {
        for (Map.Entry<String, Object> entry : section.valueMap().entrySet()) {
            List<String> here = new ArrayList<>(path);
            here.add(entry.getKey());
            String key = entry.getValue() instanceof ModConfigSpec.ValueSpec value ? value.getTranslationKey()
                    : spec.getLevelTranslationKey(here);
            if (key == null) {
                key = "daisychain.configuration." + entry.getKey();
            }
            if (!texts.containsKey(key)) {
                missing.add(key);
            }
            if (entry.getValue() instanceof UnmodifiableConfig inner) {
                checkConfig(spec, inner, here, texts, missing);
            }
        }
    }
}
