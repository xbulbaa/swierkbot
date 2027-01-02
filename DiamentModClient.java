package pl.swierkbot;

import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.gui.widget.TextFieldWidget;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.CustomModelDataComponent;
import net.minecraft.component.type.LoreComponent;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.particle.ParticleEffect;
import net.minecraft.particle.ParticleTypes;
import net.minecraft.registry.Registries;
import net.minecraft.sound.SoundEvent;
import net.minecraft.text.Text;
import net.minecraft.util.Identifier;
import org.lwjgl.glfw.GLFW;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;

/**
 * FakeEve v1.0.0 — katalog eventowek anarchia.gg (tylko lokalny podglad wizualny).
 * Klawisz: O | Komendy: /fakeeve, /fe, /dgui
 * Modele 3D: /fe model <id> (zapisuje z reki do config/fakeeve_models.properties).
 * Wszystkie przedmioty i efekty sa wylacznie lokalne (widzi je tylko gracz).
 */
public class DiamentModClient implements ClientModInitializer {
    public static final String MOD_VERSION = "1.0.0";
    private static final Logger LOGGER = LoggerFactory.getLogger("FakeEve");
    private static final String FAKE_MARKER = "Wizualny item (FakeEve)";
    private static final Path CONFIG_PATH = FabricLoader.getInstance().getConfigDir().resolve("fakeeve.properties");
    private static final Path MODELS_PATH = FabricLoader.getInstance().getConfigDir().resolve("fakeeve_models.properties");

    private static boolean giveToHotbarFirst = true;
    private static boolean enableGlint = true;
    private static boolean showStatusInLore = true;
    private static boolean showSourceInLore = true;
    private static String defaultCategory = "all";

    private static final List<EventEntry> CATALOG = new ArrayList<>();
    private static final Map<String, ModelOverride> MODEL_OVERRIDES = new HashMap<>();
    private static boolean catalogLoaded = false;
    private static boolean welcomeShown = false;
    private static boolean wasUsePressed = false;
    private static int localEffectCooldown = 0;
    private static KeyBinding openGuiKey;

    @Override
    public void onInitializeClient() {
        // 1. Najpierw rejestrujemy klawisz i komendy — nic z configu/katalogu nie moze ich zablokowac
        openGuiKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.fakeeve.gui",
                InputUtil.Type.KEYSYM,
                GLFW.GLFW_KEY_O,
                "category.fakeeve"
        ));

        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> {
            dispatcher.register(ClientCommandManager.literal("fakeeve").executes(ctx -> {
                openGuiLater();
                return 1;
            }));
            dispatcher.register(ClientCommandManager.literal("dgui").executes(ctx -> {
                openGuiLater();
                return 1;
            }));
            dispatcher.register(ClientCommandManager.literal("fe")
                    .executes(ctx -> {
                        openGuiLater();
                        return 1;
                    })
                    .then(ClientCommandManager.literal("model")
                            .executes(ctx -> {
                                inspectHeldModel();
                                return 1;
                            })
                            .then(ClientCommandManager.argument("id", StringArgumentType.word())
                                    .suggests((ctx, builder) -> {
                                        ensureCatalogLoaded();
                                        for (EventEntry entry : CATALOG) {
                                            builder.suggest(entry.id);
                                        }
                                        return builder.buildFuture();
                                    })
                                    .executes(ctx -> {
                                        String id = StringArgumentType.getString(ctx, "id");
                                        copyHeldModelToEntry(id);
                                        return 1;
                                    })))
                    .then(ClientCommandManager.literal("model_clear")
                            .then(ClientCommandManager.argument("id", StringArgumentType.word())
                                    .suggests((ctx, builder) -> {
                                        ensureCatalogLoaded();
                                        for (EventEntry entry : CATALOG) {
                                            builder.suggest(entry.id);
                                        }
                                        return builder.buildFuture();
                                    })
                                    .executes(ctx -> {
                                        String id = StringArgumentType.getString(ctx, "id");
                                        clearModelOverride(id);
                                        return 1;
                                    }))));
        });

        ClientTickEvents.START_CLIENT_TICK.register(client -> {
            if (client.player == null) {
                welcomeShown = false;
                wasUsePressed = false;
                return;
            }
            if (!welcomeShown) {
                welcomeShown = true;
                client.player.sendMessage(
                        Text.literal("[FakeEve] v" + MOD_VERSION + " aktywny! Nacisnij O lub wpisz /fakeeve (lub /fe).")
                                .styled(s -> s.withColor(0x72D697)),
                        false
                );
            }
            if (localEffectCooldown > 0) {
                localEffectCooldown--;
            }
            while (openGuiKey != null && openGuiKey.wasPressed()) {
                if (client.currentScreen == null) {
                    openGuiNow(client);
                }
            }
            boolean useNow = client.currentScreen == null && client.options != null && client.options.useKey.isPressed();
            if (useNow && !wasUsePressed && localEffectCooldown == 0 && client.world != null) {
                try {
                    EventEntry heldEntry = findFakeEntryFromStack(client.player.getMainHandStack());
                    if (heldEntry != null) {
                        triggerLocalEffect(client.player, client.world, heldEntry);
                        localEffectCooldown = 14;
                    }
                } catch (Throwable t) {
                    LOGGER.error("[FakeEve] Blad efektu PPM", t);
                }
            }
            wasUsePressed = useNow;
        });

        // 2. Bezpieczne wczytanie ustawien (katalog laduje sie leniwie przy pierwszym otwarciu)
        try {
            loadConfig();
        } catch (Throwable t) {
            LOGGER.error("[FakeEve] Blad ladowania fakeeve.properties", t);
        }
        try {
            loadModelOverrides();
        } catch (Throwable t) {
            LOGGER.error("[FakeEve] Blad ladowania fakeeve_models.properties", t);
        }

        LOGGER.info("[FakeEve] v{} zaladowany poprawnie! Klawisz: {}, komendy: /fakeeve, /fe, /dgui", MOD_VERSION, "O");
    }

    private static synchronized void ensureCatalogLoaded() {
        if (catalogLoaded) return;
        catalogLoaded = true;
        try {
            CATALOG.clear();
        CATALOG.add(new EventEntry("korona_anarchii", "Korona ANARCHII", "stale", "znane", Items.GOLDEN_HELMET, 0xFACC15, true, "Stałe efekty po założeniu na głowę: Speed II, Fire Resistance I, Strength II, Resistance III oraz Luck I.", "wiki.anarchia.gg, SpigotMC"));
        CATALOG.add(new EventEntry("totem_ulaskawienia", "Totem ułaskawienia", "stale", "znane", Items.TOTEM_OF_UNDYING, 0x4ADE80, true, "Chroni sprzęt i uzbrojenie przed utratą.", "wiki.anarchia.gg"));
        CATALOG.add(new EventEntry("excalibur", "Excalibur", "stale", "znane", Items.DIAMOND_SWORD, 0x22D3EE, true, "Miecz eventowy, którego siła/ostrość rośnie wraz z liczbą zabójstw.", "wiki.anarchia.gg, SpigotMC"));
        CATALOG.add(new EventEntry("boski_topor", "Boski Topór", "stale", "znane", Items.NETHERITE_AXE, 0xFB923C, true, "Po użyciu (PPM) wyzwala falę uderzeniową, odpycha pobliskich graczy i daje chwilową odporność.", "SpigotMC, opisy YouTube"));
        CATALOG.add(new EventEntry("trojzab_posejdona", "Trójząb Posejdona", "stale", "znane", Items.TRIDENT, 0x38BDF8, true, "Specjalny trójząb z cooldownem — przywołuje błyskawicę i odrzuca pobliskich wrogów.", "SpigotMC"));
        CATALOG.add(new EventEntry("luk_kupidyna", "Łuk Kupidyna", "stale", "znane", Items.BOW, 0xF472B6, true, "Łuk z szansą na nałożenie oślepienia na trafionego gracza.", "SpigotMC, opisy YouTube"));
        CATALOG.add(new EventEntry("arcus_magnus", "Arcus Magnus", "stale", "znane", Items.BOW, 0xC084FC, true, "Łuk eventowy (Halloween), którego obrażenia rosną z kolejnymi trafieniami w combo.", "opisy YouTube, SpigotMC"));
        CATALOG.add(new EventEntry("sakiewka_dropu", "Sakiewka dropu", "stale", "znane", Items.BUNDLE, 0xD97706, true, "Zbiera łupy z graczy/mobów, które można później wypłacić.", "wiki.anarchia.gg, opisy YouTube"));
        CATALOG.add(new EventEntry("bombarda_maxima", "Bombarda Maxima", "zuzywalne", "znane", Items.TNT, 0xF87171, true, "Jednorazowy ładunek wybuchowy niszczący bloki.", "wiki.anarchia.gg, SpigotMC"));
        CATALOG.add(new EventEntry("krew_wampira", "Krew wampira", "zuzywalne", "znane", Items.POTION, 0xEF4444, true, "Jednorazowy przedmiot natychmiast leczący do pełnego HP.", "wiki.anarchia.gg, opisy YouTube"));
        CATALOG.add(new EventEntry("sniezka_zamiany", "Śnieżka zamiany miejsc", "zuzywalne", "znane", Items.SNOWBALL, 0xE2E8F0, true, "Pozwala zamienić się pozycją z trafionym przeciwnikiem.", "wiki.anarchia.gg"));
        CATALOG.add(new EventEntry("kostka_rubika", "Kostka Rubika", "zuzywalne", "znane", Items.MAGENTA_GLAZED_TERRACOTTA, 0xF472B6, true, "Jednorazowy przedmiot mieszający ekwipunek przeciwnika.", "wiki.anarchia.gg"));
        CATALOG.add(new EventEntry("dynamit_na_skale", "Dynamit na skałę", "zuzywalne", "znane", Items.TNT, 0xFB923C, true, "Ładunek ułatwiający niszczenie twardych struktur / bedrocku (wg opisów).", "wiki.anarchia.gg, SpigotMC"));
        CATALOG.add(new EventEntry("hydro_klatka", "Hydro klatka", "stale", "czesc", Items.WATER_BUCKET, 0x38BDF8, true, "Stały gadżet/wyrzutnia PvP tworzący wodną pułapkę — dokładny rozmiar, czas trwania i cooldown niepotwierdzone.", "opisy YouTube, społeczność anarchia.gg"));
        CATALOG.add(new EventEntry("piekielny_miecz", "Piekielny miecz", "stale", "czesc", Items.NETHERITE_SWORD, 0xF87171, true, "Stała broń eventowa — dokładne statystyki i zdolność specjalna niepotwierdzone.", "wiki.anarchia.gg"));
        CATALOG.add(new EventEntry("smoczy_miecz", "Smoczy miecz", "stale", "czesc", Items.DIAMOND_SWORD, 0xC084FC, true, "Stała broń eventowa — dokładne statystyki i efekt niepotwierdzone.", "wiki.anarchia.gg"));
        CATALOG.add(new EventEntry("piekielna_tarcza", "Piekielna tarcza", "stale", "czesc", Items.SHIELD, 0xFB923C, true, "Stały przedmiot defensywny — dokładne bonusy i umiejętność niepotwierdzone.", "wiki.anarchia.gg"));
        CATALOG.add(new EventEntry("rog_jednorozca", "Róg Jednorożca", "stale", "czesc", Items.GOAT_HORN, 0xF472B6, true, "Rzadki gadżet mobilności/walki — dokładny efekt niepotwierdzony.", "wiki.anarchia.gg"));
        CATALOG.add(new EventEntry("wedka_surferka", "Wędka surferka", "stale", "czesc", Items.FISHING_ROD, 0x38BDF8, true, "Gadżet mobilnościowy (ograniczany w strefach walki) — dokładny zasięg/cooldown niepotwierdzone.", "wiki.anarchia.gg"));
        CATALOG.add(new EventEntry("rozdzka_iluzjonisty", "Różdżka iluzjonisty", "stale", "czesc", Items.BLAZE_ROD, 0xA78BFA, true, "Gadżet manipulacyjny/teleportacyjny — dokładne działanie niepotwierdzone.", "wiki.anarchia.gg"));
        CATALOG.add(new EventEntry("turbo_trap", "Turbo Trap", "zuzywalne", "czesc", Items.TRIPWIRE_HOOK, 0xFACC15, true, "Szybkie rozstawianie pułapki w PvP — dokładne wymiary i działanie niepotwierdzone.", "SpigotMC, opisy YouTube"));
        CATALOG.add(new EventEntry("cudowna_latarnia", "Cudowna Latarnia", "stale", "czesc", Items.LANTERN, 0xFDE047, true, "Rzadki, cenny przedmiot eventowy — dokładne działanie niepotwierdzone.", "opisy YouTube"));
        CATALOG.add(new EventEntry("jajko_olafa", "Jajko Olafa", "wycofane", "czesc", Items.EGG, 0xBAE6FD, true, "Zimowy/świąteczny item eventowy do zaskoczenia przeciwnika — dokładny efekt niepotwierdzony.", "opisy YouTube"));
        CATALOG.add(new EventEntry("ksiega_ulaskawienie", "Księga: Ułaskawienie", "stale", "czesc", Items.ENCHANTED_BOOK, 0x4ADE80, true, "Księga związana z ułaskawieniem / ochroną sprzętu — dokładna mechanika niepotwierdzona.", "wiki.anarchia.gg"));
        CATALOG.add(new EventEntry("siekiera_grincha", "Siekiera Grincha", "stale", "nieznane", Items.IRON_AXE, 0x86EFAC, true, "Nie wiem dokładnie jak działa — nazwa z listy eventów świątecznych.", "wiki.anarchia.gg"));
        CATALOG.add(new EventEntry("lopata_grincha", "Łopata Grincha", "wycofane", "nieznane", Items.IRON_SHOVEL, 0x86EFAC, true, "Nie wiem dokładnie jak działa — nazwa znaleziona w opisach filmów / SpigotMC.", "opisy YouTube, SpigotMC"));
        CATALOG.add(new EventEntry("kosa", "Kosa", "stale", "nieznane", Items.NETHERITE_HOE, 0x94A3B8, true, "Nie wiem dokładnie jak działa — nazwa z listy eventówek.", "wiki.anarchia.gg, SpigotMC"));
        CATALOG.add(new EventEntry("legendarna_fontanna", "Legendarna Fontanna", "stale", "nieznane", Items.BEACON, 0x67E8F9, true, "Nie wiem dokładnie jak działa — nazwa z wiki serwera.", "wiki.anarchia.gg"));
        CATALOG.add(new EventEntry("mlot_thora", "Młot Thora (Mjollnir)", "wycofane", "nieznane", Items.MACE, 0xCBD5E1, true, "Nie wiem dokładnie jak działa — wycofana/historyczna nazwa z opisów YouTube.", "opisy YouTube"));
        CATALOG.add(new EventEntry("katana_samuraja", "Katana Samuraja", "wycofane", "nieznane", Items.IRON_SWORD, 0xE2E8F0, true, "Nie wiem dokładnie jak działa — wycofana/historyczna nazwa z opisów YouTube.", "opisy YouTube"));
        CATALOG.add(new EventEntry("zabi_hak", "Żabi hak", "wycofane", "nieznane", Items.FISHING_ROD, 0x4ADE80, true, "Nie wiem dokładnie jak działa — wycofana/historyczna nazwa z opisów YouTube.", "opisy YouTube"));
        CATALOG.add(new EventEntry("piracka_szabla", "Piracka szabla", "wycofane", "nieznane", Items.GOLDEN_SWORD, 0xFBBF24, true, "Nie wiem dokładnie jak działa — wycofana/historyczna nazwa z opisów YouTube.", "opisy YouTube"));
        CATALOG.add(new EventEntry("latarnia_zniwiarza", "Latarnia Żniwiarza", "wycofane", "nieznane", Items.SOUL_LANTERN, 0x38BDF8, true, "Nie wiem dokładnie jak działa — nazwa z eventu Halloween na YouTube.", "opisy YouTube"));
        CATALOG.add(new EventEntry("wzmocniona_elytra", "Wzmocniona Elytra", "wycofane", "nieznane", Items.ELYTRA, 0xC084FC, true, "Nie wiem dokładnie jak działa — nazwa z opisów paczek eventówek na YouTube.", "opisy YouTube"));
        CATALOG.add(new EventEntry("magiczny_cukierek", "Magiczny cukierek", "zuzywalne", "nieznane", Items.COOKIE, 0xFDBA74, true, "Nie wiem dokładnie jak działa — nazwa z materiałów o eventach.", "opisy YouTube, wiki.anarchia.gg"));
            LOGGER.info("[FakeEve] Zaladowano {} eventowek do katalogu", CATALOG.size());
        } catch (Throwable t) {
            catalogLoaded = false;
            LOGGER.error("[FakeEve] Blad ladowania katalogu", t);
        }
    }

    private static void rebuildPreviewStacks() {
        ensureCatalogLoaded();
        for (EventEntry entry : CATALOG) {
            try {
                entry.previewStack = buildFakeStack(entry);
            } catch (Throwable t) {
                LOGGER.error("[FakeEve] Blad odswiezania {}", entry.id, t);
            }
        }
    }

    private static void openGuiNow(MinecraftClient client) {
        try {
            ensureCatalogLoaded();
            client.setScreen(new FakeEveScreen());
        } catch (Throwable t) {
            LOGGER.error("[FakeEve] Nie udalo sie otworzyc GUI", t);
            if (client.player != null) {
                client.player.sendMessage(Text.literal("[FakeEve] Blad otwarcia GUI: " + t.getMessage()).styled(s -> s.withColor(0xF87171)), false);
            }
        }
    }

    private static void openGuiLater() {
        MinecraftClient client = MinecraftClient.getInstance();
        client.execute(() -> {
            if (client.player != null) {
                openGuiNow(client);
            }
        });
    }

    private static EventEntry findEntry(String id) {
        ensureCatalogLoaded();
        if (id == null) return null;
        String norm = id.trim().toLowerCase(Locale.ROOT);
        for (EventEntry entry : CATALOG) {
            if (entry.id.equalsIgnoreCase(norm)) return entry;
        }
        return null;
    }

    private static void playSafeSound(ClientPlayerEntity player, String soundPath, float volume, float pitch) {
        try {
            Identifier id = Identifier.tryParse("minecraft:" + soundPath);
            if (id != null && Registries.SOUND_EVENT.containsId(id)) {
                SoundEvent sound = Registries.SOUND_EVENT.get(id);
                if (sound != null) {
                    player.playSound(sound, volume, pitch);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static ModelOverride readModelFromStack(ItemStack held) {
        ModelOverride ov = new ModelOverride();
        ov.baseItemId = Registries.ITEM.getId(held.getItem()).toString();
        Identifier modelId = held.get(DataComponentTypes.ITEM_MODEL);
        if (modelId != null) {
            ov.modelId = modelId.toString();
        }
        CustomModelDataComponent cmd = held.get(DataComponentTypes.CUSTOM_MODEL_DATA);
        if (cmd != null) {
            if (!cmd.floats().isEmpty()) {
                ov.cmdFloat = cmd.floats().get(0);
            }
            if (!cmd.strings().isEmpty()) {
                ov.cmdString = cmd.strings().get(0);
            }
        }
        return ov;
    }

    private static void inspectHeldModel() {
        MinecraftClient client = MinecraftClient.getInstance();
        ClientPlayerEntity player = client.player;
        if (player == null) return;
        ItemStack held = player.getMainHandStack();
        if (held.isEmpty()) {
            player.sendMessage(Text.literal("[FakeEve] Wez przedmiot do reki i wpisz /fe model lub /fe model <id>").styled(s -> s.withColor(0xFBBF24)), false);
            return;
        }
        ModelOverride ov = readModelFromStack(held);
        String msg = "[FakeEve] W rece: item=" + ov.baseItemId
                + " | item_model=" + (ov.modelId != null ? ov.modelId : "brak")
                + " | cmd=" + (ov.cmdFloat != null ? ov.cmdFloat : "brak")
                + (ov.cmdString != null ? " | cmd_str=" + ov.cmdString : "");
        player.sendMessage(Text.literal(msg).styled(s -> s.withColor(0x38BDF8)), false);
    }

    private static void copyHeldModelToEntry(String id) {
        MinecraftClient client = MinecraftClient.getInstance();
        ClientPlayerEntity player = client.player;
        if (player == null) return;
        EventEntry entry = findEntry(id);
        if (entry == null) {
            player.sendMessage(Text.literal("[FakeEve] Nieznane id: " + id + " (uzyj podpowiedzi Tab)").styled(s -> s.withColor(0xF87171)), false);
            return;
        }
        ItemStack held = player.getMainHandStack();
        if (held.isEmpty()) {
            player.sendMessage(Text.literal("[FakeEve] Najpierw wez prawdziwy przedmiot (lub item z resourcepacka) do reki!").styled(s -> s.withColor(0xFBBF24)), false);
            return;
        }
        ModelOverride ov = readModelFromStack(held);
        MODEL_OVERRIDES.put(entry.id, ov);
        saveModelOverrides();
        entry.previewStack = buildFakeStack(entry);
        player.sendMessage(Text.literal("[FakeEve] Zapisano model 3D dla " + entry.name + " (" + ov.summary() + ")").styled(s -> s.withColor(0x72D697)), false);
    }

    private static void clearModelOverride(String id) {
        MinecraftClient client = MinecraftClient.getInstance();
        ClientPlayerEntity player = client.player;
        if (player == null) return;
        EventEntry entry = findEntry(id);
        if (entry == null) {
            player.sendMessage(Text.literal("[FakeEve] Nieznane id: " + id).styled(s -> s.withColor(0xF87171)), false);
            return;
        }
        MODEL_OVERRIDES.remove(entry.id);
        saveModelOverrides();
        entry.previewStack = buildFakeStack(entry);
        player.sendMessage(Text.literal("[FakeEve] Usunieto przypisany model 3D dla " + entry.name).styled(s -> s.withColor(0xFBBF24)), false);
    }

    private static void loadModelOverrides() {
        MODEL_OVERRIDES.clear();
        if (!Files.exists(MODELS_PATH)) {
            writeDefaultModelsFile();
            return;
        }
        Properties props = new Properties();
        try (InputStream in = Files.newInputStream(MODELS_PATH)) {
            props.load(in);
            for (String key : props.stringPropertyNames()) {
                int dot = key.lastIndexOf('.');
                if (dot <= 0) continue;
                String id = key.substring(0, dot).trim().toLowerCase(Locale.ROOT);
                String field = key.substring(dot + 1).trim();
                String value = props.getProperty(key, "").trim();
                if (value.isEmpty()) continue;
                ModelOverride ov = MODEL_OVERRIDES.computeIfAbsent(id, k -> new ModelOverride());
                if ("item".equals(field)) {
                    ov.baseItemId = value;
                } else if ("model".equals(field)) {
                    ov.modelId = value;
                } else if ("cmd".equals(field)) {
                    try {
                        ov.cmdFloat = Float.parseFloat(value);
                    } catch (NumberFormatException ignored) {
                    }
                } else if ("cmd_str".equals(field)) {
                    ov.cmdString = value;
                }
            }
        } catch (Exception ignored) {
        }
    }

    private static void writeDefaultModelsFile() {
        String content = "# FakeEve - przypisanie prawdziwych modeli 3D z resourcepacka\n"
                + "# Najlatwiej: wez przedmiot na serwerze (lub z lokalnego resourcepacka) do reki i wpisz /fe model <id>\n"
                + "# Przyklad reczny:\n"
                + "# korona_anarchii.item=minecraft:golden_helmet\n"
                + "# korona_anarchii.model=anarchia:item/korona_anarchii\n"
                + "# korona_anarchii.cmd=1001\n"
                + "# hydro_klatka.item=minecraft:paper\n"
                + "# hydro_klatka.cmd_str=hydro_klatka\n";
        try {
            Files.createDirectories(MODELS_PATH.getParent());
            Files.writeString(MODELS_PATH, content);
        } catch (Exception ignored) {
        }
    }

    private static void saveModelOverrides() {
        StringBuilder sb = new StringBuilder();
        sb.append("# FakeEve - zapisane modele 3D (edytowane przez /fe model <id>)\n");
        for (Map.Entry<String, ModelOverride> e : MODEL_OVERRIDES.entrySet()) {
            String id = e.getKey();
            ModelOverride ov = e.getValue();
            if (ov.baseItemId != null && !ov.baseItemId.isEmpty()) {
                sb.append(id).append(".item=").append(ov.baseItemId).append("\n");
            }
            if (ov.modelId != null && !ov.modelId.isEmpty()) {
                sb.append(id).append(".model=").append(ov.modelId).append("\n");
            }
            if (ov.cmdFloat != null) {
                sb.append(id).append(".cmd=").append(ov.cmdFloat).append("\n");
            }
            if (ov.cmdString != null && !ov.cmdString.isEmpty()) {
                sb.append(id).append(".cmd_str=").append(ov.cmdString).append("\n");
            }
        }
        try {
            Files.createDirectories(MODELS_PATH.getParent());
            Files.writeString(MODELS_PATH, sb.toString());
        } catch (Exception ignored) {
        }
    }

    private static void loadConfig() {
        if (!Files.exists(CONFIG_PATH)) return;
        Properties props = new Properties();
        try (InputStream in = Files.newInputStream(CONFIG_PATH)) {
            props.load(in);
            giveToHotbarFirst = Boolean.parseBoolean(props.getProperty("giveToHotbarFirst", String.valueOf(giveToHotbarFirst)));
            enableGlint = Boolean.parseBoolean(props.getProperty("enableGlint", String.valueOf(enableGlint)));
            showStatusInLore = Boolean.parseBoolean(props.getProperty("showStatusInLore", String.valueOf(showStatusInLore)));
            showSourceInLore = Boolean.parseBoolean(props.getProperty("showSourceInLore", String.valueOf(showSourceInLore)));
            defaultCategory = props.getProperty("defaultCategory", defaultCategory);
        } catch (Exception ignored) {
        }
    }

    private static void saveConfig() {
        Properties props = new Properties();
        props.setProperty("giveToHotbarFirst", String.valueOf(giveToHotbarFirst));
        props.setProperty("enableGlint", String.valueOf(enableGlint));
        props.setProperty("showStatusInLore", String.valueOf(showStatusInLore));
        props.setProperty("showSourceInLore", String.valueOf(showSourceInLore));
        props.setProperty("defaultCategory", defaultCategory);
        try {
            Files.createDirectories(CONFIG_PATH.getParent());
            try (OutputStream out = Files.newOutputStream(CONFIG_PATH)) {
                props.store(out, "FakeEve v" + MOD_VERSION);
            }
        } catch (Exception ignored) {
        }
    }

    private static int statusColor(String status) {
        if ("znane".equals(status)) return 0xFF4ADE80;
        if ("czesc".equals(status)) return 0xFFFACC15;
        return 0xFF94A3B8;
    }

    private static String statusLabel(String status) {
        if ("znane".equals(status)) return "Info: potwierdzone";
        if ("czesc".equals(status)) return "Info: czesciowe";
        return "Info: nie wiem jak dziala";
    }

    private static String categoryLabel(String category) {
        if ("stale".equals(category)) return "Stale";
        if ("zuzywalne".equals(category)) return "Zuzywalne";
        if ("wycofane".equals(category)) return "Wycofane";
        return "Wszystkie";
    }

    private static List<String> wrapText(String text, int maxLen) {
        List<String> lines = new ArrayList<>();
        String[] words = text.split(" ");
        StringBuilder current = new StringBuilder();
        for (String w : words) {
            if (current.length() > 0 && current.length() + w.length() + 1 > maxLen) {
                lines.add(current.toString());
                current.setLength(0);
            }
            if (current.length() > 0) current.append(' ');
            current.append(w);
        }
        if (current.length() > 0) lines.add(current.toString());
        return lines;
    }

    private static Item resolveItem(EventEntry entry, ModelOverride override) {
        if (override != null && override.baseItemId != null && !override.baseItemId.isEmpty()) {
            Identifier id = Identifier.tryParse(override.baseItemId);
            if (id != null && Registries.ITEM.containsId(id)) {
                Item resolved = Registries.ITEM.get(id);
                if (resolved != Items.AIR) {
                    return resolved;
                }
            }
        }
        return entry.item;
    }

    private static ItemStack buildFakeStack(EventEntry entry) {
        ModelOverride override = MODEL_OVERRIDES.get(entry.id);
        ItemStack stack = new ItemStack(resolveItem(entry, override));

        if (override != null) {
            if (override.modelId != null && !override.modelId.isEmpty()) {
                Identifier parsedModel = Identifier.tryParse(override.modelId);
                if (parsedModel != null) {
                    stack.set(DataComponentTypes.ITEM_MODEL, parsedModel);
                }
            }
            boolean hasFloat = override.cmdFloat != null;
            boolean hasStr = override.cmdString != null && !override.cmdString.isEmpty();
            if (hasFloat || hasStr) {
                List<Float> floats = hasFloat ? List.of(override.cmdFloat) : List.of();
                List<String> strings = hasStr ? List.of(override.cmdString) : List.of();
                stack.set(DataComponentTypes.CUSTOM_MODEL_DATA, new CustomModelDataComponent(floats, List.of(), strings, List.of()));
            }
        }

        List<Text> lore = new ArrayList<>();
        lore.add(Text.literal("Kategoria: " + categoryLabel(entry.category)).styled(s -> s.withItalic(false).withColor(0x94A3B8)));

        for (String line : wrapText(entry.description, 42)) {
            lore.add(Text.literal(line).styled(s -> s.withItalic(false).withColor(0xE2E8F0)));
        }

        if (override != null && override.hasCustomModel()) {
            lore.add(Text.literal("Model 3D: " + override.summary()).styled(s -> s.withItalic(false).withColor(0x38BDF8)));
        } else {
            lore.add(Text.literal("Model 3D: brak (/fe model " + entry.id + ")").styled(s -> s.withItalic(false).withColor(0x64748B)));
        }

        if (showStatusInLore) {
            lore.add(Text.literal(statusLabel(entry.status)).styled(s -> s.withItalic(false).withColor(statusColor(entry.status) & 0xFFFFFF)));
        }

        if (showSourceInLore) {
            lore.add(Text.literal("Zrodlo: " + entry.source).styled(s -> s.withItalic(false).withColor(0x64748B)));
        }

        lore.add(Text.literal(FAKE_MARKER + " - tylko u Ciebie").styled(s -> s.withItalic(false).withColor(0xF59E0B)));
        lore.add(Text.literal("Nie dziala na serwerze, znika po relogu").styled(s -> s.withItalic(false).withColor(0x78716C)));

        stack.set(DataComponentTypes.CUSTOM_NAME, Text.literal(entry.name).styled(s -> s.withItalic(false).withColor(entry.colorRgb)));
        stack.set(DataComponentTypes.LORE, new LoreComponent(lore));
        if (enableGlint && entry.glint) {
            stack.set(DataComponentTypes.ENCHANTMENT_GLINT_OVERRIDE, true);
        }
        return stack;
    }

    private static boolean isFakeItem(ItemStack stack) {
        if (stack == null || stack.isEmpty()) return false;
        LoreComponent lore = stack.get(DataComponentTypes.LORE);
        if (lore == null) return false;
        for (Text line : lore.lines()) {
            if (line != null && line.getString().contains(FAKE_MARKER)) {
                return true;
            }
        }
        return false;
    }

    private static EventEntry findFakeEntryFromStack(ItemStack stack) {
        if (!isFakeItem(stack)) return null;
        ensureCatalogLoaded();
        String displayName = stack.getName().getString();
        for (EventEntry entry : CATALOG) {
            if (entry.name.equals(displayName)) {
                return entry;
            }
        }
        return null;
    }

    private static void spawnParticle(ClientWorld world, ParticleEffect effect, double x, double y, double z, double vx, double vy, double vz) {
        world.addParticleClient(effect, x, y, z, vx, vy, vz);
    }

    private static void spawnRing(ClientWorld world, ParticleEffect effect, double cx, double cy, double cz, double radius, int points) {
        for (int i = 0; i < points; i++) {
            double angle = (Math.PI * 2.0 * i) / points;
            spawnParticle(world, effect, cx + Math.cos(angle) * radius, cy, cz + Math.sin(angle) * radius, 0.0, 0.03, 0.0);
        }
    }

    private static void triggerLocalEffect(ClientPlayerEntity player, ClientWorld world, EventEntry entry) {
        double px = player.getX();
        double py = player.getY();
        double pz = player.getZ();
        double lookX = player.getRotationVec(1.0f).x;
        double lookY = player.getRotationVec(1.0f).y;
        double lookZ = player.getRotationVec(1.0f).z;
        double fx = px + lookX * 3.0;
        double fy = py + 1.2 + lookY * 2.0;
        double fz = pz + lookZ * 3.0;

        String id = entry.id;
        if ("korona_anarchii".equals(id)) {
            spawnRing(world, ParticleTypes.END_ROD, px, py + 2.1, pz, 0.65, 16);
            spawnRing(world, ParticleTypes.FLAME, px, py + 0.3, pz, 0.9, 16);
            playSafeSound(player, "block.amethyst_block.chime", 0.9f, 1.25f);
            player.sendMessage(Text.literal("[FakeEve] Korona ANARCHII (tylko wizualnie): Speed II, Fire Res I, Strength II, Resistance III, Luck I").styled(s -> s.withColor(0xFACC15)), true);
        } else if ("totem_ulaskawienia".equals(id)) {
            for (int i = 0; i < 36; i++) {
                double rx = (world.random.nextDouble() - 0.5) * 1.4;
                double ry = world.random.nextDouble() * 1.8;
                double rz = (world.random.nextDouble() - 0.5) * 1.4;
                spawnParticle(world, ParticleTypes.TOTEM_OF_UNDYING, px + rx, py + 0.4 + ry, pz + rz, rx * 0.25, 0.15, rz * 0.25);
            }
            playSafeSound(player, "item.totem.use", 0.7f, 1.0f);
            player.sendMessage(Text.literal("[FakeEve] Totem ulaskawienia (efekt tylko u Ciebie)").styled(s -> s.withColor(0x4ADE80)), true);
        } else if ("excalibur".equals(id)) {
            spawnParticle(world, ParticleTypes.SWEEP_ATTACK, px + lookX * 1.8, py + 1.2, pz + lookZ * 1.8, 0.0, 0.0, 0.0);
            spawnRing(world, ParticleTypes.ENCHANT, px + lookX * 1.8, py + 1.2, pz + lookZ * 1.8, 1.1, 20);
            playSafeSound(player, "entity.player.attack.sweep", 0.9f, 1.1f);
            player.sendMessage(Text.literal("[FakeEve] Excalibur (tylko wizualnie — ciecie)").styled(s -> s.withColor(0x22D3EE)), true);
        } else if ("boski_topor".equals(id)) {
            spawnRing(world, ParticleTypes.CLOUD, px, py + 0.3, pz, 2.2, 28);
            spawnRing(world, ParticleTypes.EXPLOSION, px, py + 0.5, pz, 2.6, 8);
            playSafeSound(player, "entity.firework_rocket.large_blast", 0.9f, 0.75f);
            player.sendMessage(Text.literal("[FakeEve] Boski Topor — fala uderzeniowa (tylko u Ciebie)").styled(s -> s.withColor(0xFB923C)), true);
        } else if ("trojzab_posejdona".equals(id)) {
            for (int y = 0; y < 14; y++) {
                spawnParticle(world, ParticleTypes.ELECTRIC_SPARK, fx, py + y * 0.6, fz, 0.0, 0.02, 0.0);
            }
            spawnRing(world, ParticleTypes.SPLASH, fx, py + 0.4, fz, 1.8, 24);
            playSafeSound(player, "entity.lightning_bolt.thunder", 0.65f, 1.1f);
            player.sendMessage(Text.literal("[FakeEve] Trojzab Posejdona — blyskawica (tylko u Ciebie)").styled(s -> s.withColor(0x38BDF8)), true);
        } else if ("luk_kupidyna".equals(id)) {
            for (int i = 0; i < 18; i++) {
                double rx = (world.random.nextDouble() - 0.5) * 1.2;
                double ry = (world.random.nextDouble() - 0.5) * 1.2;
                double rz = (world.random.nextDouble() - 0.5) * 1.2;
                spawnParticle(world, ParticleTypes.HEART, fx + rx, fy + ry, fz + rz, 0.0, 0.05, 0.0);
            }
            playSafeSound(player, "entity.arrow.shoot", 0.9f, 1.3f);
            player.sendMessage(Text.literal("[FakeEve] Luk Kupidyna (tylko wizualnie)").styled(s -> s.withColor(0xF472B6)), true);
        } else if ("arcus_magnus".equals(id)) {
            for (int i = 0; i < 24; i++) {
                double rx = (world.random.nextDouble() - 0.5) * 1.0;
                double ry = (world.random.nextDouble() - 0.5) * 1.0;
                double rz = (world.random.nextDouble() - 0.5) * 1.0;
                spawnParticle(world, ParticleTypes.WITCH, fx + rx, fy + ry, fz + rz, 0.0, 0.04, 0.0);
            }
            playSafeSound(player, "entity.arrow.shoot", 0.9f, 0.9f);
            player.sendMessage(Text.literal("[FakeEve] Arcus Magnus (tylko wizualnie)").styled(s -> s.withColor(0xC084FC)), true);
        } else if ("sakiewka_dropu".equals(id)) {
            spawnRing(world, ParticleTypes.HAPPY_VILLAGER, px, py + 1.0, pz, 0.9, 14);
            playSafeSound(player, "entity.experience_orb.pickup", 0.8f, 1.2f);
            player.sendMessage(Text.literal("[FakeEve] Sakiewka dropu (tylko wizualnie)").styled(s -> s.withColor(0xD97706)), true);
        } else if ("bombarda_maxima".equals(id) || "dynamit_na_skale".equals(id)) {
            spawnParticle(world, ParticleTypes.EXPLOSION, fx, py + 0.9, fz, 0.0, 0.0, 0.0);
            for (int i = 0; i < 22; i++) {
                double rx = (world.random.nextDouble() - 0.5) * 1.8;
                double ry = world.random.nextDouble() * 1.2;
                double rz = (world.random.nextDouble() - 0.5) * 1.8;
                spawnParticle(world, "bombarda_maxima".equals(id) ? ParticleTypes.FLAME : ParticleTypes.LARGE_SMOKE, fx + rx, py + 0.4 + ry, fz + rz, rx * 0.1, 0.08, rz * 0.1);
            }
            playSafeSound(player, "entity.firework_rocket.large_blast", 1.0f, 0.6f);
            player.sendMessage(Text.literal("[FakeEve] " + entry.name + " — wybuch (tylko u Ciebie)").styled(s -> s.withColor(0xF87171)), true);
        } else if ("krew_wampira".equals(id)) {
            spawnRing(world, ParticleTypes.HEART, px, py + 1.1, pz, 0.85, 14);
            playSafeSound(player, "entity.witch.drink", 0.8f, 1.0f);
            player.sendMessage(Text.literal("[FakeEve] Krew wampira — pelne HP (tylko wizualnie)").styled(s -> s.withColor(0xEF4444)), true);
        } else if ("sniezka_zamiany".equals(id)) {
            for (int i = 0; i < 22; i++) {
                double rx = (world.random.nextDouble() - 0.5) * 1.2;
                double ry = world.random.nextDouble() * 1.8;
                double rz = (world.random.nextDouble() - 0.5) * 1.2;
                spawnParticle(world, i % 2 == 0 ? ParticleTypes.SNOWFLAKE : ParticleTypes.PORTAL, px + rx, py + ry, pz + rz, 0.0, 0.04, 0.0);
            }
            playSafeSound(player, "entity.enderman.teleport", 0.75f, 1.2f);
            player.sendMessage(Text.literal("[FakeEve] Sniezka zamiany miejsc (tylko wizualnie)").styled(s -> s.withColor(0xE2E8F0)), true);
        } else if ("kostka_rubika".equals(id)) {
            spawnRing(world, ParticleTypes.PORTAL, fx, fy, fz, 1.0, 20);
            spawnRing(world, ParticleTypes.ENCHANT, fx, fy, fz, 0.8, 16);
            playSafeSound(player, "entity.enderman.teleport", 0.65f, 1.45f);
            player.sendMessage(Text.literal("[FakeEve] Kostka Rubika — przetasowanie EQ (tylko wizualnie)").styled(s -> s.withColor(0xF472B6)), true);
        } else if ("hydro_klatka".equals(id)) {
            double r = 2.0;
            for (int i = -2; i <= 2; i++) {
                double offset = (i / 2.0) * r;
                spawnParticle(world, ParticleTypes.SPLASH, px + offset, py + 0.2, pz - r, 0.0, 0.1, 0.0);
                spawnParticle(world, ParticleTypes.SPLASH, px + offset, py + 0.2, pz + r, 0.0, 0.1, 0.0);
                spawnParticle(world, ParticleTypes.SPLASH, px - r, py + 0.2, pz + offset, 0.0, 0.1, 0.0);
                spawnParticle(world, ParticleTypes.SPLASH, px + r, py + 0.2, pz + offset, 0.0, 0.1, 0.0);
                spawnParticle(world, ParticleTypes.DRIPPING_WATER, px + offset, py + 2.8, pz - r, 0.0, -0.05, 0.0);
                spawnParticle(world, ParticleTypes.DRIPPING_WATER, px + offset, py + 2.8, pz + r, 0.0, -0.05, 0.0);
                spawnParticle(world, ParticleTypes.DRIPPING_WATER, px - r, py + 2.8, pz + offset, 0.0, -0.05, 0.0);
                spawnParticle(world, ParticleTypes.DRIPPING_WATER, px + r, py + 2.8, pz + offset, 0.0, -0.05, 0.0);
            }
            for (int y = 0; y <= 5; y++) {
                double hy = py + y * 0.55;
                spawnParticle(world, ParticleTypes.BUBBLE, px - r, hy, pz - r, 0.0, 0.02, 0.0);
                spawnParticle(world, ParticleTypes.BUBBLE, px + r, hy, pz - r, 0.0, 0.02, 0.0);
                spawnParticle(world, ParticleTypes.BUBBLE, px - r, hy, pz + r, 0.0, 0.02, 0.0);
                spawnParticle(world, ParticleTypes.BUBBLE, px + r, hy, pz + r, 0.0, 0.02, 0.0);
            }
            playSafeSound(player, "entity.player.splash", 0.9f, 1.0f);
            player.sendMessage(Text.literal("[FakeEve] Hydro klatka (wizualny podglad — dokladny rozmiar/czas nieznane)").styled(s -> s.withColor(0x38BDF8)), true);
        } else {
            spawnRing(world, ParticleTypes.CLOUD, px, py + 1.0, pz, 0.6, 10);
            playSafeSound(player, "block.amethyst_block.chime", 0.55f, 1.0f);
            player.sendMessage(Text.literal("[FakeEve] " + entry.name + " — nie wiem dokladnie jak dziala (tylko wizualne)").styled(s -> s.withColor(0x94A3B8)), true);
        }
    }

    private static void giveLocalItem(EventEntry entry) {
        MinecraftClient client = MinecraftClient.getInstance();
        ClientPlayerEntity player = client.player;
        if (player == null) return;

        ItemStack stack = buildFakeStack(entry);
        int targetSlot = findTargetSlot(player);
        player.getInventory().setStack(targetSlot, stack);
        playSafeSound(player, "entity.item.pickup", 0.7f, 1.15f);
        player.sendMessage(Text.literal("[FakeEve] Otrzymano (lokalnie): " + entry.name).styled(s -> s.withColor(0x72D697)), true);
    }

    private static int findTargetSlot(ClientPlayerEntity player) {
        if (giveToHotbarFirst) {
            for (int i = 0; i < 9; i++) {
                if (player.getInventory().getStack(i).isEmpty()) return i;
            }
            for (int i = 9; i < 36; i++) {
                if (player.getInventory().getStack(i).isEmpty()) return i;
            }
        } else {
            for (int i = 9; i < 36; i++) {
                if (player.getInventory().getStack(i).isEmpty()) return i;
            }
            for (int i = 0; i < 9; i++) {
                if (player.getInventory().getStack(i).isEmpty()) return i;
            }
        }
        return player.getInventory().getSelectedSlot();
    }

    private static int clearFakeItems() {
        MinecraftClient client = MinecraftClient.getInstance();
        ClientPlayerEntity player = client.player;
        if (player == null) return 0;

        int removed = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack st = player.getInventory().getStack(i);
            if (isFakeItem(st)) {
                player.getInventory().setStack(i, ItemStack.EMPTY);
                removed++;
            }
        }
        player.sendMessage(Text.literal("[FakeEve] Usunieto lokalne itemy: " + removed).styled(s -> s.withColor(0xFBBF24)), true);
        return removed;
    }

    private static final class ModelOverride {
        String baseItemId;
        String modelId;
        Float cmdFloat;
        String cmdString;

        boolean hasCustomModel() {
            return (modelId != null && !modelId.isEmpty())
                    || cmdFloat != null
                    || (cmdString != null && !cmdString.isEmpty());
        }

        String summary() {
            if (modelId != null && !modelId.isEmpty()) return modelId;
            if (cmdString != null && !cmdString.isEmpty()) return "cmd_str=" + cmdString;
            if (cmdFloat != null) return "cmd=" + cmdFloat;
            return baseItemId != null ? baseItemId : "vanilla";
        }
    }

    private static final class EventEntry {
        final String id;
        final String name;
        final String category;
        final String status;
        final Item item;
        final int colorRgb;
        final boolean glint;
        final String description;
        final String source;
        ItemStack previewStack;

        EventEntry(String id, String name, String category, String status, Item item, int colorRgb, boolean glint, String description, String source) {
            this.id = id;
            this.name = name;
            this.category = category;
            this.status = status;
            this.item = item;
            this.colorRgb = colorRgb;
            this.glint = glint;
            this.description = description;
            this.source = source;
            this.previewStack = buildFakeStack(this);
        }
    }

    private static final class FakeEveScreen extends Screen {
        private static final int PANEL_W = 420;
        private static final int PANEL_H = 276;
        private static final int COLS = 6;
        private static final int ROWS = 3;
        private static final int PER_PAGE = COLS * ROWS;
        private static final int CELL_W = 62;
        private static final int CELL_H = 44;
        private static final int GAP = 6;

        private String activeCategory = defaultCategory;
        private String searchQuery = "";
        private int page = 0;

        private final List<EventEntry> filtered = new ArrayList<>();
        private final ButtonWidget[] slotButtons = new ButtonWidget[PER_PAGE];
        private final int[] slotX = new int[PER_PAGE];
        private final int[] slotY = new int[PER_PAGE];

        private TextFieldWidget searchField;
        private ButtonWidget prevBtn;
        private ButtonWidget nextBtn;
        private ButtonWidget glintBtn;
        private ButtonWidget tabAll;
        private ButtonWidget tabStale;
        private ButtonWidget tabZuz;
        private ButtonWidget tabWyc;

        private int panelX;
        private int panelY;
        private int gridStartX;
        private int gridStartY;

        FakeEveScreen() {
            super(Text.literal("FakeEve"));
            ensureCatalogLoaded();
            rebuildFiltered();
        }

        private void rebuildFiltered() {
            filtered.clear();
            String q = searchQuery.trim().toLowerCase(Locale.ROOT);
            for (EventEntry entry : CATALOG) {
                if (!"all".equals(activeCategory) && !activeCategory.equals(entry.category)) {
                    continue;
                }
                if (!q.isEmpty()) {
                    boolean matches = entry.name.toLowerCase(Locale.ROOT).contains(q)
                            || entry.description.toLowerCase(Locale.ROOT).contains(q)
                            || entry.source.toLowerCase(Locale.ROOT).contains(q)
                            || entry.id.toLowerCase(Locale.ROOT).contains(q);
                    if (!matches) continue;
                }
                filtered.add(entry);
            }
            int maxPage = Math.max(0, (filtered.size() - 1) / PER_PAGE);
            if (page > maxPage) page = maxPage;
            if (page < 0) page = 0;
        }

        @Override
        protected void init() {
            panelX = (this.width - PANEL_W) / 2;
            panelY = (this.height - PANEL_H) / 2;
            int totalGridW = COLS * CELL_W + (COLS - 1) * GAP;
            gridStartX = panelX + (PANEL_W - totalGridW) / 2;
            gridStartY = panelY + 86;

            int tabY = panelY + 34;
            tabAll = this.addDrawableChild(ButtonWidget.builder(Text.literal("Wszystkie"), b -> setCategory("all"))
                    .dimensions(panelX + 10, tabY, 68, 20).build());
            tabStale = this.addDrawableChild(ButtonWidget.builder(Text.literal("Stale"), b -> setCategory("stale"))
                    .dimensions(panelX + 82, tabY, 54, 20).build());
            tabZuz = this.addDrawableChild(ButtonWidget.builder(Text.literal("Zuzywalne"), b -> setCategory("zuzywalne"))
                    .dimensions(panelX + 140, tabY, 68, 20).build());
            tabWyc = this.addDrawableChild(ButtonWidget.builder(Text.literal("Wycofane"), b -> setCategory("wycofane"))
                    .dimensions(panelX + 212, tabY, 66, 20).build());

            glintBtn = this.addDrawableChild(ButtonWidget.builder(Text.literal(enableGlint ? "Glint: ON" : "Glint: OFF"), b -> {
                enableGlint = !enableGlint;
                saveConfig();
                rebuildPreviewStacks();
                updateControlStates();
            }).dimensions(panelX + PANEL_W - 84, tabY, 74, 20).build());

            searchField = new TextFieldWidget(this.textRenderer, panelX + 58, panelY + 60, PANEL_W - 68, 18, Text.literal("Szukaj"));
            searchField.setMaxLength(40);
            searchField.setText(searchQuery);
            searchField.setChangedListener(q -> {
                searchQuery = q == null ? "" : q;
                page = 0;
                rebuildFiltered();
                updateControlStates();
            });
            this.addDrawableChild(searchField);

            for (int i = 0; i < PER_PAGE; i++) {
                final int slotIdx = i;
                int col = i % COLS;
                int row = i / COLS;
                int x = gridStartX + col * (CELL_W + GAP);
                int y = gridStartY + row * (CELL_H + GAP);
                slotX[i] = x;
                slotY[i] = y;
                slotButtons[i] = this.addDrawableChild(ButtonWidget.builder(Text.empty(), b -> onSlotClick(slotIdx))
                        .dimensions(x, y, CELL_W, CELL_H).build());
            }

            int footY = panelY + PANEL_H - 28;
            prevBtn = this.addDrawableChild(ButtonWidget.builder(Text.literal("< Poprz."), b -> {
                if (page > 0) {
                    page--;
                    updateControlStates();
                }
            }).dimensions(panelX + 10, footY, 56, 20).build());

            nextBtn = this.addDrawableChild(ButtonWidget.builder(Text.literal("Nast. >"), b -> {
                int maxPage = Math.max(0, (filtered.size() - 1) / PER_PAGE);
                if (page < maxPage) {
                    page++;
                    updateControlStates();
                }
            }).dimensions(panelX + 102, footY, 56, 20).build());

            this.addDrawableChild(ButtonWidget.builder(Text.literal("Przeladuj 3D"), b -> {
                loadModelOverrides();
                rebuildPreviewStacks();
                ClientPlayerEntity p = MinecraftClient.getInstance().player;
                if (p != null) {
                    p.sendMessage(Text.literal("[FakeEve] Przeladowano modele 3D (" + MODEL_OVERRIDES.size() + " wpisow)").styled(s -> s.withColor(0x38BDF8)), true);
                }
            }).dimensions(panelX + 164, footY, 78, 20).build());

            this.addDrawableChild(ButtonWidget.builder(Text.literal("Usun fake"), b -> clearFakeItems())
                    .dimensions(panelX + 246, footY, 94, 20).build());

            this.addDrawableChild(ButtonWidget.builder(Text.literal("Zamknij"), b -> this.close())
                    .dimensions(panelX + 346, footY, 64, 20).build());

            updateControlStates();
        }

        private void setCategory(String cat) {
            activeCategory = cat;
            defaultCategory = cat;
            saveConfig();
            page = 0;
            rebuildFiltered();
            updateControlStates();
        }

        private void onSlotClick(int slotIdx) {
            int idx = page * PER_PAGE + slotIdx;
            if (idx < 0 || idx >= filtered.size()) return;
            giveLocalItem(filtered.get(idx));
        }

        private void updateControlStates() {
            int totalPages = Math.max(1, (filtered.size() + PER_PAGE - 1) / PER_PAGE);
            if (prevBtn != null) prevBtn.active = page > 0;
            if (nextBtn != null) nextBtn.active = page < totalPages - 1;
            if (glintBtn != null) glintBtn.setMessage(Text.literal(enableGlint ? "Glint: ON" : "Glint: OFF"));
            if (tabAll != null) tabAll.active = !"all".equals(activeCategory);
            if (tabStale != null) tabStale.active = !"stale".equals(activeCategory);
            if (tabZuz != null) tabZuz.active = !"zuzywalne".equals(activeCategory);
            if (tabWyc != null) tabWyc.active = !"wycofane".equals(activeCategory);

            for (int i = 0; i < PER_PAGE; i++) {
                if (slotButtons[i] == null) continue;
                int idx = page * PER_PAGE + i;
                boolean hasItem = idx < filtered.size();
                slotButtons[i].visible = hasItem;
                slotButtons[i].active = hasItem;
            }
        }

        private void drawRectBorder(DrawContext context, int x, int y, int w, int h, int color) {
            context.fill(x, y, x + w, y + 1, color);
            context.fill(x, y + h - 1, x + w, y + h, color);
            context.fill(x, y, x + 1, y + h, color);
            context.fill(x + w - 1, y, x + w, y + h, color);
        }

        @Override
        public void render(DrawContext context, int mouseX, int mouseY, float delta) {
        this.renderBackground(context, mouseX, mouseY, delta);

            context.fill(panelX, panelY, panelX + PANEL_W, panelY + PANEL_H, 0xF00F1412);
            drawRectBorder(context, panelX, panelY, PANEL_W, PANEL_H, 0xFF28362F);
            context.fill(panelX, panelY, panelX + PANEL_W, panelY + 26, 0xFF0A0F0D);
            context.fill(panelX, panelY + 26, panelX + PANEL_W, panelY + 27, 0xFF233029);

            context.drawTextWithShadow(this.textRenderer, "FakeEve v" + MOD_VERSION, panelX + 10, panelY + 9, 0xFFEDF1EE);
            String note = "tylko u Ciebie | 3D: " + MODEL_OVERRIDES.size() + " | " + filtered.size() + " szt.";
            int nw = this.textRenderer.getWidth(note);
            context.drawTextWithShadow(this.textRenderer, note, panelX + PANEL_W - nw - 10, panelY + 9, 0xFFF59E0B);

            context.drawTextWithShadow(this.textRenderer, "Szukaj:", panelX + 12, panelY + 65, 0xFF93A198);

            super.render(context, mouseX, mouseY, delta);

            int totalPages = Math.max(1, (filtered.size() + PER_PAGE - 1) / PER_PAGE);
            String pageStr = (page + 1) + "/" + totalPages;
            int pw = this.textRenderer.getWidth(pageStr);
            context.drawTextWithShadow(this.textRenderer, pageStr, panelX + 66 + (36 - pw) / 2, panelY + PANEL_H - 22, 0xFFCBD5CE);

            ItemStack hoveredStack = null;
            for (int i = 0; i < PER_PAGE; i++) {
                int idx = page * PER_PAGE + i;
                if (idx >= filtered.size()) break;
                EventEntry entry = filtered.get(idx);
                int sx = slotX[i];
                int sy = slotY[i];
                boolean hovered = mouseX >= sx && mouseX < sx + CELL_W && mouseY >= sy && mouseY < sy + CELL_H;
                int bg = hovered ? 0xFF1E2C24 : 0xFF141B18;
                int sCol = statusColor(entry.status);
                int border = hovered ? 0xFF72D697 : ((sCol & 0x00FFFFFF) | 0x66000000);

                context.fill(sx, sy, sx + CELL_W, sy + CELL_H, bg);
                drawRectBorder(context, sx, sy, CELL_W, CELL_H, border);

                context.fill(sx + CELL_W - 7, sy + 4, sx + CELL_W - 3, sy + 8, sCol);

                ModelOverride ov = MODEL_OVERRIDES.get(entry.id);
                if (ov != null && ov.hasCustomModel()) {
                    context.fill(sx + 3, sy + 4, sx + 7, sy + 8, 0xFF38BDF8);
                }

                context.drawItem(entry.previewStack, sx + 23, sy + 5);

                String shortName = this.textRenderer.trimToWidth(entry.name, CELL_W - 6);
                int tw = this.textRenderer.getWidth(shortName);
                context.drawTextWithShadow(this.textRenderer, shortName, sx + (CELL_W - tw) / 2, sy + 27, 0xFFEDF1EE);

                if (hovered) {
                    hoveredStack = entry.previewStack;
                }
            }

            if (filtered.isEmpty()) {
                String emptyMsg = "Brak pasujacych eventowek";
                int ew = this.textRenderer.getWidth(emptyMsg);
                context.drawTextWithShadow(this.textRenderer, emptyMsg, panelX + (PANEL_W - ew) / 2, gridStartY + 56, 0xFF8E9C93);
            }

            if (hoveredStack != null) {
                context.drawItemTooltip(this.textRenderer, hoveredStack, mouseX, mouseY);
            }
        }

        @Override
        public boolean shouldPause() {
            return false;
        }
    }
}
