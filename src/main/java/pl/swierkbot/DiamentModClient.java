package pl.swierkbot;

import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
import net.minecraft.client.gui.DrawContext;
import net.minecraft.client.gui.screen.Screen;
import net.minecraft.client.gui.widget.ButtonWidget;
import net.minecraft.client.gui.widget.TextFieldWidget;
import net.minecraft.client.network.AbstractClientPlayerEntity;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.option.KeyBinding;
import net.minecraft.client.util.InputUtil;
import net.minecraft.client.world.ClientWorld;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.network.packet.c2s.play.PlayerActionC2SPacket;
import net.minecraft.particle.ParticleTypes;
import net.minecraft.registry.Registries;
import net.minecraft.registry.tag.ItemTags;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.text.Text;
import net.minecraft.util.Hand;
import net.minecraft.util.Identifier;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.RaycastContext;
import org.lwjgl.glfw.GLFW;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * DiamentBot v1.9.8 — Naprawione niezawodne kopanie (START/STOP + raycast + szybka kamera 180°),
 * TURBO na rudy (zwykła prędkość 1.0x), obszar bez Y, regeneracja Box PvP i GUI (1.21.8)
 *
 * Domyślne klawisze (do zmiany w GUI lub w Opcje -> Sterowanie):
 *   Start / Stop: F7
 *   Otwórz GUI:   O
 *   Zmień tryb:   M (RUDY / TUNEL / TURBO)
 *
 * Komendy klienckie:
 *   /dgui                           — otwórz GUI DiamentBot (4 zakładki)
 *   /dstart / /dstop                — uruchom / zatrzymaj kopanie
 *   /dmode                          — przełącz tryb RUDY / TUNEL / TURBO
 *   /dpos1 / /dpos2                 — ustaw narożnik 1 / 2 obszaru w miejscu stania
 *   /dlogout                        — włącz / wyłącz AutoLog
 *   /diament area on|off|clear|info — zarządzaj zaznaczonym obszarem
 *   /diament whitelist add|remove|list <nick> — whitelist graczy dla AutoLog
 *   /diament info                   — pokaż ustawienia i prawdziwy licznik wykopanych bloków
 */
public class DiamentModClient implements ClientModInitializer {

    private static final String MOD_VERSION = "1.9.8";
    private static final boolean DIAMOND_MINER_ENABLED = true;
    private static final boolean STOP_ON_FULL_INVENTORY = true;
    private static final int MIN_PICKAXE_DURABILITY = 10;
    private static final double MINE_REACH = 4.35;
    private static final int TARGET_TIMEOUT_TICKS = 100; // 5 sekund na jeden blok — potem kopie następny!
    private static final int SKIP_COOLDOWN_TICKS = 600; // 30 sekund przerwy zanim wróci do pominiętego bloku
    private static final int SERVER_CONFIRM_TIMEOUT_TICKS = 22; // ~1.1 s na potwierdzenie rozbicia bloku przez serwer
    private static final String SELECTED_RESOURCES = "Diament, Szmaragd, Złoto, Żelazo, Miedź, Węgiel, Redstone, Lazuryt, Netheryt, Kwarc";

    private static final Path CONFIG_PATH = FabricLoader.getInstance().getConfigDir().resolve("diamentbot.properties");

    // --- Konfiguracja zapisywana w config/diamentbot.properties ---
    private static final int CONFIG_VERSION = 2;
    private static String botMode = "RUDY"; // "RUDY", "TUNEL", "TURBO"
    private static float mineSpeedFactor = 0.75f; // 0.30 - 2.00
    private static int breakCooldownTicks = 6; // 0 - 20 ticków przerwy między blokami (RUDY / TUNEL)
    private static int turboParallel = 1; // domyślnie 1 = pewne rozbicie każdego bloku na każdym serwerze (1 - 6 w GUI)
    private static int tunnelWidth = 3; // 1 - 5
    private static int tunnelHeight = 3; // 2 - 5
    private static int scanRadius = 4; // 4 - 32 (zasięg szukania rud / bloków)
    private static boolean mineNearbyOres = true; // w trybie TUNEL wykopuje też widoczne rudy w zasięgu
    private static boolean autoLogoutEnabled = true;
    private static double autoLogoutRadius = 15.0; // 3 - 50
    private static boolean avoidLava = true;
    private static boolean collectDrops = false; // domyślnie WYŁĄCZONE (bot nie marnuje czasu na zbieranie)
    private static boolean holdAttackMode = true; // domyślnie WŁĄCZONE: cały czas trzyma LPM i błyskawicznie obraca kamerę
    private static String blockFilterMode = "ALL"; // "ALL", "ONLY", "EXCLUDE"
    private static final List<String> blockFilterList = new ArrayList<>();
    private static final List<String> logoutWhitelist = new ArrayList<>();

    // --- Zaznaczony obszar (bot nie może z niego wyjść ani kopać poza nim) ---
    private static boolean areaEnabled = false;
    private static boolean areaIgnoreY = true; // domyślnie ignoruj wysokość Y (kluczowe na płaskich kopalniach Box PvP!)
    private static BlockPos areaPos1 = null;
    private static BlockPos areaPos2 = null;

    private static KeyBinding diamondToggleKey;
    private static KeyBinding openGuiKey;
    private static KeyBinding toggleModeKey;

    private static boolean diamondRunning = false;
    private static boolean welcomed = false;
    private static boolean announcedFirstBreak = false;

    private static BlockPos tunnelOrigin = null;
    private static Direction tunnelDir = Direction.NORTH;
    private static Direction tunnelRight = Direction.EAST;
    private static int tunnelStep = 1;
    // Liczy WYŁĄCZNIE bloki, które naprawdę zniknęły w świecie (potwierdzone przez serwer!)
    private static int minedBlocksCount = 0;

    private static BlockPos lockedTarget = null;
    private static BlockPos lastHoldTarget = null;
    private static BlockPos lastTurboOre = null;
    private static Block holdTargetBlock = null;
    private static int targetAttemptTicks = 0;
    private static int aimHoldTicks = 0; // czeka 1 tick na celowniku, żeby serwer znał nasz kąt patrzenia przed START_DESTROY_BLOCK
    private static int breakCooldown = 0;
    // Bloki pominięte czasowo (po 5 s bez rozbicia lub gdy serwer odrzucił rozbicie) -> tick wygaśnięcia
    private static final Map<BlockPos, Integer> skippedCooldowns = new HashMap<>();
    private static final Map<BlockPos, Float> packetProgress = new HashMap<>();
    private static final Map<BlockPos, Integer> packetStartTicks = new HashMap<>();
    // Bloki, dla których wysłano STOP_DESTROY_BLOCK i czekamy na faktyczne zniknięcie LUB podmianę (Box PvP regeneracja!)
    private static final Map<BlockPos, Integer> pendingVerifyBreaks = new HashMap<>();
    private static final Map<BlockPos, Block> pendingVerifyBlocks = new HashMap<>();
    private static final Random RANDOM = new Random();
    private static int currentTick = 0;
    private static BlockPos turboWalkTarget = null;

    @Override
    public void onInitializeClient() {
        loadConfig();

        diamondToggleKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.diamentbot.toggle",
                InputUtil.Type.KEYSYM,
                GLFW.GLFW_KEY_F7,
                "category.diamentbot"
        ));
        openGuiKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.diamentbot.gui",
                InputUtil.Type.KEYSYM,
                GLFW.GLFW_KEY_O,
                "category.diamentbot"
        ));
        toggleModeKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.diamentbot.mode",
                InputUtil.Type.KEYSYM,
                GLFW.GLFW_KEY_M,
                "category.diamentbot"
        ));

        registerCommands();
        ClientTickEvents.START_CLIENT_TICK.register(this::onClientTick);
        System.out.println("[DiamentBot v" + MOD_VERSION + "] Zaladowano! Tryb: " + botMode + " | GUI: O | Start/Stop: F7");
    }

    private static void loadConfig() {
        if (!Files.exists(CONFIG_PATH)) {
            return;
        }
        Properties props = new Properties();
        try (InputStream in = Files.newInputStream(CONFIG_PATH)) {
            props.load(in);
            int savedCfgVer = parseInt(props.getProperty("configVersion"), 1);
            String m = props.getProperty("botMode", botMode).toUpperCase(Locale.ROOT);
            if ("TURBO".equals(m) || "TUNEL".equals(m) || "RUDY".equals(m)) {
                botMode = m;
            } else {
                botMode = "RUDY";
            }
            mineSpeedFactor = clampFloat(parseFloat(props.getProperty("mineSpeedFactor"), mineSpeedFactor), 0.30f, 2.00f);
            breakCooldownTicks = MathHelper.clamp(parseInt(props.getProperty("breakCooldownTicks"), breakCooldownTicks), 0, 20);
            turboParallel = savedCfgVer < 2
                    ? 1
                    : MathHelper.clamp(parseInt(props.getProperty("turboParallel"), turboParallel), 1, 6);
            tunnelWidth = MathHelper.clamp(parseInt(props.getProperty("tunnelWidth"), tunnelWidth), 1, 5);
            tunnelHeight = MathHelper.clamp(parseInt(props.getProperty("tunnelHeight"), tunnelHeight), 2, 5);
            scanRadius = MathHelper.clamp(parseInt(props.getProperty("scanRadius"), scanRadius), 4, 32);
            mineNearbyOres = Boolean.parseBoolean(props.getProperty("mineNearbyOres", String.valueOf(mineNearbyOres)));
            autoLogoutEnabled = Boolean.parseBoolean(props.getProperty("autoLogoutEnabled", String.valueOf(autoLogoutEnabled)));
            autoLogoutRadius = MathHelper.clamp(parseDouble(props.getProperty("autoLogoutRadius"), autoLogoutRadius), 3.0, 50.0);
            avoidLava = Boolean.parseBoolean(props.getProperty("avoidLava", String.valueOf(avoidLava)));
            collectDrops = Boolean.parseBoolean(props.getProperty("collectDrops", "false"));
            holdAttackMode = Boolean.parseBoolean(props.getProperty("holdAttackMode", "true"));
            areaEnabled = Boolean.parseBoolean(props.getProperty("areaEnabled", "false"));
            areaIgnoreY = Boolean.parseBoolean(props.getProperty("areaIgnoreY", "true"));
            areaPos1 = parseBlockPos(props.getProperty("areaPos1"));
            areaPos2 = parseBlockPos(props.getProperty("areaPos2"));

            String fm = props.getProperty("blockFilterMode", blockFilterMode).toUpperCase(Locale.ROOT);
            if ("ONLY".equals(fm) || "EXCLUDE".equals(fm)) {
                blockFilterMode = fm;
            } else {
                blockFilterMode = "ALL";
            }

            blockFilterList.clear();
            String rawBlocks = props.getProperty("blockFilterList", "");
            if (!rawBlocks.isBlank()) {
                for (String s : rawBlocks.split(",")) {
                    String norm = normalizeBlockName(s);
                    if (!norm.isEmpty() && !blockFilterList.contains(norm)) {
                        blockFilterList.add(norm);
                    }
                }
            }

            logoutWhitelist.clear();
            String rawNicks = props.getProperty("logoutWhitelist", "");
            if (!rawNicks.isBlank()) {
                for (String s : rawNicks.split(",")) {
                    String trimmed = s.trim();
                    if (!trimmed.isEmpty() && !containsIgnoreCase(logoutWhitelist, trimmed)) {
                        logoutWhitelist.add(trimmed);
                    }
                }
            }
            if (savedCfgVer < 2) {
                // Migracja ze starszej wersji: wyłącz stary filtr ONLY który blokował rudy i ustaw pewne turboParallel=1
                blockFilterMode = "ALL";
                collectDrops = false;
                saveConfig();
            }
        } catch (IOException e) {
            System.out.println("[DiamentBot] Blad odczytu config: " + e.getMessage());
        }
    }

    private static void saveConfig() {
        Properties props = new Properties();
        props.setProperty("configVersion", String.valueOf(CONFIG_VERSION));
        props.setProperty("botMode", botMode);
        props.setProperty("mineSpeedFactor", String.format(Locale.US, "%.2f", mineSpeedFactor));
        props.setProperty("breakCooldownTicks", String.valueOf(breakCooldownTicks));
        props.setProperty("turboParallel", String.valueOf(turboParallel));
        props.setProperty("tunnelWidth", String.valueOf(tunnelWidth));
        props.setProperty("tunnelHeight", String.valueOf(tunnelHeight));
        props.setProperty("scanRadius", String.valueOf(scanRadius));
        props.setProperty("mineNearbyOres", String.valueOf(mineNearbyOres));
        props.setProperty("autoLogoutEnabled", String.valueOf(autoLogoutEnabled));
        props.setProperty("autoLogoutRadius", String.format(Locale.US, "%.0f", autoLogoutRadius));
        props.setProperty("avoidLava", String.valueOf(avoidLava));
        props.setProperty("collectDrops", String.valueOf(collectDrops));
        props.setProperty("holdAttackMode", String.valueOf(holdAttackMode));
        props.setProperty("areaEnabled", String.valueOf(areaEnabled));
        props.setProperty("areaIgnoreY", String.valueOf(areaIgnoreY));
        props.setProperty("areaPos1", areaPos1 != null ? formatBlockPos(areaPos1) : "");
        props.setProperty("areaPos2", areaPos2 != null ? formatBlockPos(areaPos2) : "");
        props.setProperty("blockFilterMode", blockFilterMode);
        props.setProperty("blockFilterList", String.join(",", blockFilterList));
        props.setProperty("logoutWhitelist", String.join(",", logoutWhitelist));
        try {
            Files.createDirectories(CONFIG_PATH.getParent());
            try (OutputStream out = Files.newOutputStream(CONFIG_PATH)) {
                props.store(out, "DiamentBot v" + MOD_VERSION + " settings");
            }
        } catch (IOException e) {
            System.out.println("[DiamentBot] Blad zapisu config: " + e.getMessage());
        }
    }

    private static String formatBlockPos(BlockPos p) {
        return p.getX() + "," + p.getY() + "," + p.getZ();
    }

    private static BlockPos parseBlockPos(String s) {
        if (s == null || s.isBlank()) return null;
        String[] parts = s.trim().split(",");
        if (parts.length != 3) return null;
        try {
            return new BlockPos(Integer.parseInt(parts[0].trim()), Integer.parseInt(parts[1].trim()), Integer.parseInt(parts[2].trim()));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static float parseFloat(String s, float def) {
        if (s == null) return def;
        try {
            return Float.parseFloat(s.trim().replace(',', '.'));
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static double parseDouble(String s, double def) {
        if (s == null) return def;
        try {
            return Double.parseDouble(s.trim().replace(',', '.'));
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static int parseInt(String s, int def) {
        if (s == null) return def;
        try {
            return Integer.parseInt(s.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static float clampFloat(float v, float min, float max) {
        return Math.max(min, Math.min(max, v));
    }

    private static String normalizeBlockName(String raw) {
        if (raw == null) return "";
        String s = raw.trim().toLowerCase(Locale.ROOT);
        if (s.startsWith("minecraft:")) {
            s = s.substring("minecraft:".length());
        }
        return s;
    }

    private static boolean containsIgnoreCase(List<String> list, String value) {
        for (String item : list) {
            if (item.equalsIgnoreCase(value)) return true;
        }
        return false;
    }

    private static boolean isNickWhitelisted(String name) {
        return containsIgnoreCase(logoutWhitelist, name);
    }

    private static boolean hasValidArea() {
        return areaEnabled && areaPos1 != null && areaPos2 != null;
    }

    private static int getAreaMinX() { return Math.min(areaPos1.getX(), areaPos2.getX()); }
    private static int getAreaMaxX() { return Math.max(areaPos1.getX(), areaPos2.getX()); }
    private static int getAreaMinY() { return Math.min(areaPos1.getY(), areaPos2.getY()); }
    private static int getAreaMaxY() { return Math.max(areaPos1.getY(), areaPos2.getY()); }
    private static int getAreaMinZ() { return Math.min(areaPos1.getZ(), areaPos2.getZ()); }
    private static int getAreaMaxZ() { return Math.max(areaPos1.getZ(), areaPos2.getZ()); }

    private static boolean isPosInsideArea(BlockPos pos) {
        if (!hasValidArea()) return true;
        boolean insideXZ = pos.getX() >= getAreaMinX() && pos.getX() <= getAreaMaxX()
                && pos.getZ() >= getAreaMinZ() && pos.getZ() <= getAreaMaxZ();
        if (!insideXZ) return false;
        return areaIgnoreY || (pos.getY() >= getAreaMinY() && pos.getY() <= getAreaMaxY());
    }

    private static boolean isPlayerInsideArea(Vec3d pos) {
        if (!hasValidArea()) return true;
        return pos.x >= getAreaMinX() + 0.05 && pos.x <= getAreaMaxX() + 0.95
                && pos.z >= getAreaMinZ() + 0.05 && pos.z <= getAreaMaxZ() + 0.95;
    }

    private static Vec3d getAreaCenter() {
        return new Vec3d(
                (getAreaMinX() + getAreaMaxX() + 1) * 0.5,
                (getAreaMinY() + getAreaMaxY()) * 0.5,
                (getAreaMinZ() + getAreaMaxZ() + 1) * 0.5
        );
    }

    private static String getAreaSummary() {
        if (areaPos1 == null || areaPos2 == null) return "nie ustawiony";
        int sx = getAreaMaxX() - getAreaMinX() + 1;
        int sy = getAreaMaxY() - getAreaMinY() + 1;
        int sz = getAreaMaxZ() - getAreaMinZ() + 1;
        return areaIgnoreY ? (sx + "x(całe Y)x" + sz) : (sx + "x" + sy + "x" + sz);
    }

    private static String getTunnelLabel() {
        return tunnelWidth + "x" + tunnelHeight;
    }

    private static String getModeDisplay() {
        return switch (botMode) {
            case "TURBO" -> "TURBO (szybka kamera na rudy)";
            case "TUNEL" -> "TUNEL " + getTunnelLabel();
            default -> "RUDY (zasięg " + scanRadius + ")";
        };
    }

    private void registerCommands() {
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> {
            dispatcher.register(ClientCommandManager.literal("dgui")
                    .executes(ctx -> openGuiNextTick()));

            dispatcher.register(ClientCommandManager.literal("dstart")
                    .executes(ctx -> {
                        MinecraftClient mc = MinecraftClient.getInstance();
                        if (mc.player != null && !diamondRunning) {
                            startBot(mc, mc.player);
                        }
                        return 1;
                    }));

            dispatcher.register(ClientCommandManager.literal("dstop")
                    .executes(ctx -> {
                        MinecraftClient mc = MinecraftClient.getInstance();
                        if (diamondRunning) {
                            stopDiamondBot(mc, getModeDisplay() + " ZATRZYMANY (/dstop). Wykopano (potw.): " + minedBlocksCount);
                        }
                        return 1;
                    }));

            dispatcher.register(ClientCommandManager.literal("dmode")
                    .executes(ctx -> toggleBotMode(MinecraftClient.getInstance())));

            dispatcher.register(ClientCommandManager.literal("dpos1")
                    .executes(ctx -> setAreaCorner(ctx.getSource().getPlayer(), true)));

            dispatcher.register(ClientCommandManager.literal("dpos2")
                    .executes(ctx -> setAreaCorner(ctx.getSource().getPlayer(), false)));

            dispatcher.register(ClientCommandManager.literal("dlogout")
                    .executes(ctx -> toggleAutoLogout(ctx.getSource().getPlayer())));

            dispatcher.register(ClientCommandManager.literal("diament")
                    .then(ClientCommandManager.literal("gui")
                            .executes(ctx -> openGuiNextTick()))
                    .then(ClientCommandManager.literal("start")
                            .executes(ctx -> {
                                MinecraftClient mc = MinecraftClient.getInstance();
                                if (mc.player != null && !diamondRunning) {
                                    startBot(mc, mc.player);
                                }
                                return 1;
                            }))
                    .then(ClientCommandManager.literal("stop")
                            .executes(ctx -> {
                                MinecraftClient mc = MinecraftClient.getInstance();
                                if (diamondRunning) {
                                    stopDiamondBot(mc, getModeDisplay() + " ZATRZYMANY. Wykopano (potw.): " + minedBlocksCount);
                                }
                                return 1;
                            }))
                    .then(ClientCommandManager.literal("mode")
                            .executes(ctx -> toggleBotMode(MinecraftClient.getInstance())))
                    .then(ClientCommandManager.literal("pos1")
                            .executes(ctx -> setAreaCorner(ctx.getSource().getPlayer(), true)))
                    .then(ClientCommandManager.literal("pos2")
                            .executes(ctx -> setAreaCorner(ctx.getSource().getPlayer(), false)))
                    .then(ClientCommandManager.literal("area")
                            .then(ClientCommandManager.literal("on")
                                    .executes(ctx -> {
                                        areaEnabled = true;
                                        saveConfig();
                                        ClientPlayerEntity p = ctx.getSource().getPlayer();
                                        if (p != null) {
                                            p.sendMessage(Text.literal("§b[DiamentBot] §fObszar: §aWŁ. §7(" + getAreaSummary() + ")"), false);
                                        }
                                        return 1;
                                    }))
                            .then(ClientCommandManager.literal("off")
                                    .executes(ctx -> {
                                        areaEnabled = false;
                                        saveConfig();
                                        ClientPlayerEntity p = ctx.getSource().getPlayer();
                                        if (p != null) {
                                            p.sendMessage(Text.literal("§b[DiamentBot] §fObszar: §cWYŁ."), false);
                                        }
                                        return 1;
                                    }))
                            .then(ClientCommandManager.literal("clear")
                                    .executes(ctx -> {
                                        areaPos1 = null;
                                        areaPos2 = null;
                                        areaEnabled = false;
                                        saveConfig();
                                        ClientPlayerEntity p = ctx.getSource().getPlayer();
                                        if (p != null) {
                                            p.sendMessage(Text.literal("§b[DiamentBot] §fWyczyszczono obszar."), false);
                                        }
                                        return 1;
                                    }))
                            .then(ClientCommandManager.literal("ignorey")
                                    .executes(ctx -> {
                                        areaIgnoreY = !areaIgnoreY;
                                        saveConfig();
                                        ClientPlayerEntity p = ctx.getSource().getPlayer();
                                        if (p != null) {
                                            p.sendMessage(Text.literal("§b[DiamentBot] §fIgnorowanie Y (Box PvP): "
                                                    + (areaIgnoreY ? "§aTAK (cała wysokość)" : "§cNIE (tylko Y Pos1-Pos2)")), false);
                                        }
                                        return 1;
                                    }))
                            .then(ClientCommandManager.literal("info")
                                    .executes(ctx -> {
                                        ClientPlayerEntity p = ctx.getSource().getPlayer();
                                        if (p != null) {
                                            p.sendMessage(Text.literal("§b[DiamentBot] §fObszar: "
                                                    + (hasValidArea() ? "§aWŁ." : "§cWYŁ.")
                                                    + " §f| " + getAreaSummary()
                                                    + " §7| IgnorujY=" + (areaIgnoreY ? "TAK" : "NIE")
                                                    + " | P1=" + (areaPos1 != null ? formatBlockPos(areaPos1) : "-")
                                                    + " P2=" + (areaPos2 != null ? formatBlockPos(areaPos2) : "-")), false);
                                        }
                                        return 1;
                                    })))
                    .then(ClientCommandManager.literal("logout")
                            .executes(ctx -> toggleAutoLogout(ctx.getSource().getPlayer())))
                    .then(ClientCommandManager.literal("hold")
                            .executes(ctx -> {
                                holdAttackMode = !holdAttackMode;
                                saveConfig();
                                ClientPlayerEntity p = ctx.getSource().getPlayer();
                                if (p != null) {
                                    p.sendMessage(Text.literal("§b[DiamentBot] §fTrzymanie LPM + szybka kamera: "
                                            + (holdAttackMode ? "§aWŁ." : "§cWYŁ.")), false);
                                }
                                return 1;
                            }))
                    .then(ClientCommandManager.literal("whitelist")
                            .then(ClientCommandManager.literal("add")
                                    .then(ClientCommandManager.argument("nick", StringArgumentType.word())
                                            .executes(ctx -> {
                                                String nick = StringArgumentType.getString(ctx, "nick").trim();
                                                if (!nick.isEmpty() && !containsIgnoreCase(logoutWhitelist, nick)) {
                                                    logoutWhitelist.add(nick);
                                                    saveConfig();
                                                }
                                                ClientPlayerEntity p = ctx.getSource().getPlayer();
                                                if (p != null) {
                                                    p.sendMessage(Text.literal("§b[DiamentBot] §fDodano do whitelisty AutoLog: §a" + nick), false);
                                                }
                                                return 1;
                                            })))
                            .then(ClientCommandManager.literal("remove")
                                    .then(ClientCommandManager.argument("nick", StringArgumentType.word())
                                            .executes(ctx -> {
                                                String nick = StringArgumentType.getString(ctx, "nick").trim();
                                                logoutWhitelist.removeIf(s -> s.equalsIgnoreCase(nick));
                                                saveConfig();
                                                ClientPlayerEntity p = ctx.getSource().getPlayer();
                                                if (p != null) {
                                                    p.sendMessage(Text.literal("§b[DiamentBot] §fUsunięto z whitelisty AutoLog: §e" + nick), false);
                                                }
                                                return 1;
                                            })))
                            .then(ClientCommandManager.literal("list")
                                    .executes(ctx -> {
                                        ClientPlayerEntity p = ctx.getSource().getPlayer();
                                        if (p != null) {
                                            String txt = logoutWhitelist.isEmpty() ? "(pusta)" : String.join(", ", logoutWhitelist);
                                            p.sendMessage(Text.literal("§b[DiamentBot] §fWhitelist AutoLog: §f" + txt), false);
                                        }
                                        return 1;
                                    })))
                    .then(ClientCommandManager.literal("info")
                            .executes(ctx -> showInfo(ctx.getSource().getPlayer()))));
        });
    }

    private static int setAreaCorner(ClientPlayerEntity player, boolean first) {
        if (player == null) return 0;
        BlockPos pos = player.getBlockPos();
        if (first) {
            areaPos1 = pos;
        } else {
            areaPos2 = pos;
        }
        if (areaPos1 != null && areaPos2 != null) {
            areaEnabled = true;
        }
        saveConfig();
        player.sendMessage(Text.literal("§b[DiamentBot v" + MOD_VERSION + "] §fUstawiono "
                + (first ? "§aPos1" : "§aPos2") + " §f= §e" + formatBlockPos(pos)
                + (hasValidArea() ? " §7(obszar AKTYWNY: " + getAreaSummary() + ")" : " §7(ustaw drugi narożnik)")), false);
        return 1;
    }

    private int openGuiNextTick() {
        MinecraftClient mc = MinecraftClient.getInstance();
        mc.execute(() -> mc.setScreen(new DiamentConfigScreen(null)));
        return 1;
    }

    private static void cycleBotMode() {
        botMode = switch (botMode) {
            case "RUDY" -> "TUNEL";
            case "TUNEL" -> "TURBO";
            default -> "RUDY";
        };
        turboWalkTarget = null;
        lockedTarget = null;
        targetAttemptTicks = 0;
        saveConfig();
    }

    private int toggleBotMode(MinecraftClient mc) {
        cycleBotMode();
        String msg = "§b[DiamentBot v" + MOD_VERSION + "] §fTryb: §e" + getModeDisplay()
                + " §f| Tempo: §b" + String.format(Locale.US, "%.2f", mineSpeedFactor) + "x"
                + ("TURBO".equals(botMode) ? " §f| Naraz: §b" + turboParallel : " §f| Przerwa: §b" + breakCooldownTicks + "t");
        if (mc.player != null) {
            mc.player.sendMessage(Text.literal(msg), false);
        }
        sendActionBar(mc, "[v" + MOD_VERSION + "] Tryb: " + getModeDisplay());
        return 1;
    }

    private int toggleAutoLogout(ClientPlayerEntity player) {
        if (player == null) return 0;
        autoLogoutEnabled = !autoLogoutEnabled;
        saveConfig();
        player.sendMessage(Text.literal("§b[DiamentBot v" + MOD_VERSION + "] §fAuto-wylogowanie (≤ " + (int) autoLogoutRadius + " m): "
                + (autoLogoutEnabled ? "§aWŁ." : "§cWYŁ.")), false);
        return 1;
    }

    private int showInfo(ClientPlayerEntity player) {
        if (player == null) return 0;
        String filterLabel = switch (blockFilterMode) {
            case "ONLY" -> "tylko (" + blockFilterList.size() + ")";
            case "EXCLUDE" -> "bez (" + blockFilterList.size() + ")";
            default -> "wszystkie";
        };
        player.sendMessage(Text.literal("§b[DiamentBot v" + MOD_VERSION + "] §f" + getModeDisplay()
                + " | Stan: " + (diamondRunning ? "§aWŁ." : "§cWYŁ.")
                + " §f| Wykopano (potw.): §a" + minedBlocksCount
                + " §f| Bloki: §b" + filterLabel
                + " §f| Obszar: " + (hasValidArea() ? "§a" + getAreaSummary() : "§7WYŁ.")
                + " §f| AutoLog: " + (autoLogoutEnabled ? "§a≤" + (int) autoLogoutRadius + "m (wl:" + logoutWhitelist.size() + ")" : "§cWYŁ.")), false);
        return 1;
    }

    private void onClientTick(MinecraftClient client) {
        if (client.player == null || client.world == null || client.interactionManager == null) {
            welcomed = false;
            return;
        }
        currentTick++;

        if (!welcomed) {
            welcomed = true;
            String toggleName = diamondToggleKey.getBoundKeyLocalizedText().getString();
            String guiName = openGuiKey.getBoundKeyLocalizedText().getString();
            String modeName = toggleModeKey.getBoundKeyLocalizedText().getString();
            client.player.sendMessage(Text.literal("§a§l========================================"), false);
            client.player.sendMessage(Text.literal("§a§l[DiamentBot v" + MOD_VERSION + " — " + getModeDisplay() + "]"), false);
            client.player.sendMessage(Text.literal("§fGUI: §b" + guiName + " §f(/dgui) | Start/Stop: §b" + toggleName + " §f| Tryb: §b" + modeName + " §f| Obszar: §b/dpos1 /dpos2"), false);
            client.player.sendMessage(Text.literal("§a§l========================================"), false);
        }

        // Pokazuj narożniki/krawędzie zaznaczonego obszaru cząsteczkami
        if (hasValidArea() && currentTick % 12 == 0) {
            spawnAreaOutlineParticles(client.world, client.player);
        }

        while (openGuiKey.wasPressed()) {
            client.setScreen(new DiamentConfigScreen(client.currentScreen));
        }

        while (toggleModeKey.wasPressed()) {
            toggleBotMode(client);
        }

        while (diamondToggleKey.wasPressed()) {
            if (!DIAMOND_MINER_ENABLED) {
                sendActionBar(client, "DiamentBot jest wyłączony w konfiguracji.");
            } else if (!diamondRunning) {
                startBot(client, client.player);
            } else {
                stopDiamondBot(client, getModeDisplay() + " ZATRZYMANY. Wykopano (potw.): " + minedBlocksCount);
            }
        }

        // Czyść wygasłe blokady czasowe i weryfikuj, czy wysłane bloki NAPRAWDĘ zniknęły w świecie
        if (currentTick % 20 == 0 && !skippedCooldowns.isEmpty()) {
            skippedCooldowns.entrySet().removeIf(e -> currentTick >= e.getValue());
        }
        verifyPendingBreaks(client.world, client.player);

        if (!diamondRunning) return;

        tickBot(client, client.player, client.world);
    }

    private static void skipBlockTemporarily(BlockPos pos) {
        if (pos != null) {
            skippedCooldowns.put(pos, currentTick + SKIP_COOLDOWN_TICKS);
        }
    }

    private static boolean isBlockSkipped(BlockPos pos) {
        Integer until = skippedCooldowns.get(pos);
        if (until == null) return false;
        if (currentTick >= until) {
            skippedCooldowns.remove(pos);
            return false;
        }
        return true;
    }

    private void spawnAreaOutlineParticles(ClientWorld world, ClientPlayerEntity player) {
        int minX = getAreaMinX();
        int maxX = getAreaMaxX() + 1;
        double minY = areaIgnoreY ? Math.floor(player.getY()) : getAreaMinY();
        double maxY = areaIgnoreY ? Math.floor(player.getY()) + 3.0 : getAreaMaxY() + 1;
        int minZ = getAreaMinZ();
        int maxZ = getAreaMaxZ() + 1;

        double[] xs = {minX, maxX};
        double[] ys = {minY, maxY};
        double[] zs = {minZ, maxZ};
        for (double x : xs) {
            for (double y : ys) {
                for (double z : zs) {
                    if (player.squaredDistanceTo(x, y, z) <= 40 * 40) {
                        world.addParticleClient(ParticleTypes.HAPPY_VILLAGER, x, y, z, 0.0, 0.0, 0.0);
                    }
                }
            }
        }
        // Środek krawędzi poziomych na wysokości gracza
        double py = areaIgnoreY ? (player.getY() + 0.5) : MathHelper.clamp(player.getY() + 0.5, minY, maxY);
        int step = Math.max(1, Math.max(maxX - minX, maxZ - minZ) / 6);
        for (int x = minX; x <= maxX; x += step) {
            if (player.squaredDistanceTo(x, py, minZ) <= 32 * 32) {
                world.addParticleClient(ParticleTypes.HAPPY_VILLAGER, x, py, minZ, 0.0, 0.0, 0.0);
            }
            if (player.squaredDistanceTo(x, py, maxZ) <= 32 * 32) {
                world.addParticleClient(ParticleTypes.HAPPY_VILLAGER, x, py, maxZ, 0.0, 0.0, 0.0);
            }
        }
        for (int z = minZ; z <= maxZ; z += step) {
            if (player.squaredDistanceTo(minX, py, z) <= 32 * 32) {
                world.addParticleClient(ParticleTypes.HAPPY_VILLAGER, minX, py, z, 0.0, 0.0, 0.0);
            }
            if (player.squaredDistanceTo(maxX, py, z) <= 32 * 32) {
                world.addParticleClient(ParticleTypes.HAPPY_VILLAGER, maxX, py, z, 0.0, 0.0, 0.0);
            }
        }
    }

    // Jedyne miejsce, gdzie rośnie licznik wykopanych bloków — po faktycznym zniknięciu LUB podmianie typu bloku (regeneracja na Box PvP!)
    private static void verifyPendingBreaks(ClientWorld world, ClientPlayerEntity player) {
        if (pendingVerifyBreaks.isEmpty()) return;
        Iterator<Map.Entry<BlockPos, Integer>> it = pendingVerifyBreaks.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<BlockPos, Integer> entry = it.next();
            BlockPos pos = entry.getKey();
            int sentAt = entry.getValue();
            Block origBlock = pendingVerifyBlocks.get(pos);
            Block curBlock = world.getBlockState(pos).getBlock();
            boolean changedType = origBlock != null && curBlock != origBlock;
            if (!isTunnelBreakable(world, pos) || changedType) {
                minedBlocksCount++;
                if (!announcedFirstBreak && player != null) {
                    announcedFirstBreak = true;
                    player.sendMessage(Text.literal("§a[DiamentBot v" + MOD_VERSION + "] §fPierwszy blok wykopany i potwierdzony przez serwer! (" + getModeDisplay() + ")"), false);
                }
                pendingVerifyBlocks.remove(pos);
                it.remove();
            } else if (currentTick - sentAt >= SERVER_CONFIRM_TIMEOUT_TICKS) {
                // Serwer nie potwierdził rozbicia — pomiń blok na 30s żeby nie utknąć w pętli!
                skipBlockTemporarily(pos);
                pendingVerifyBlocks.remove(pos);
                it.remove();
            }
        }
    }

    private static void startBot(MinecraftClient client, ClientPlayerEntity player) {
        tunnelOrigin = player.getBlockPos();
        tunnelDir = player.getHorizontalFacing();
        tunnelRight = tunnelDir.rotateYClockwise();
        tunnelStep = 1;
        minedBlocksCount = 0;
        announcedFirstBreak = false;
        lockedTarget = null;
        lastHoldTarget = null;
        lastTurboOre = null;
        holdTargetBlock = null;
        turboWalkTarget = null;
        targetAttemptTicks = 0;
        aimHoldTicks = 0;
        breakCooldown = 0;
        skippedCooldowns.clear();
        packetProgress.clear();
        packetStartTicks.clear();
        pendingVerifyBreaks.clear();
        pendingVerifyBlocks.clear();
        diamondRunning = true;

        String areaTxt = hasValidArea() ? " §f| Obszar: §a" + getAreaSummary() : "";
        String extra = "";
        if (client.world != null) {
            if ("RUDY".equals(botMode)) {
                int oreCount = countOresInRange(client.world, player, scanRadius);
                extra = " §f| Widocznych rud (" + scanRadius + "m): §a" + oreCount;
                if (oreCount == 0 && hasValidArea()) {
                    extra += " §e(sprawdź zakładkę Obszar lub zwiększ zasięg!)";
                }
            } else if ("TURBO".equals(botMode)) {
                int oreCount = countOresInRange(client.world, player, scanRadius);
                extra = " §f| Widocznych rud (" + scanRadius + "m): §a" + oreCount + " §7(szybka kamera, zwykła prędkość)";
                if (oreCount == 0 && hasValidArea()) {
                    extra += " §e(sprawdź zakładkę Obszar lub zwiększ zasięg!)";
                }
            }
        }
        player.sendMessage(Text.literal("§a[DiamentBot v" + MOD_VERSION + "] §fSTART: §e" + getModeDisplay()
                + " §f| LPM+kamera: " + (holdAttackMode ? "§aWŁ." : "§cWYŁ.")
                + " §f| Tempo: §b" + String.format(Locale.US, "%.2f", mineSpeedFactor) + "x"
                + " §f| Filtr: §b" + blockFilterMode
                + extra + areaTxt), false);
        sendActionBar(client, "[v" + MOD_VERSION + "] START " + getModeDisplay());
    }

    private static void stopDiamondBot(MinecraftClient client, String message) {
        if (client.getNetworkHandler() != null && client.player != null && !packetProgress.isEmpty()) {
            for (BlockPos p : packetProgress.keySet()) {
                Direction face = getBestHitFace(client.world, client.player, p);
                client.getNetworkHandler().sendPacket(new PlayerActionC2SPacket(
                        PlayerActionC2SPacket.Action.ABORT_DESTROY_BLOCK, p, face));
            }
        }
        packetProgress.clear();
        packetStartTicks.clear();
        pendingVerifyBreaks.clear();
        pendingVerifyBlocks.clear();
        skippedCooldowns.clear();
        lockedTarget = null;
        lastHoldTarget = null;
        lastTurboOre = null;
        holdTargetBlock = null;
        turboWalkTarget = null;
        targetAttemptTicks = 0;
        aimHoldTicks = 0;
        breakCooldown = 0;
        diamondRunning = false;
        if (client.interactionManager != null) {
            client.interactionManager.cancelBlockBreaking();
        }
        releaseAttackKey(client);
        resetMovementKeys(client);
        if (client.player != null) {
            client.player.sendMessage(Text.literal("§e[DiamentBot v" + MOD_VERSION + "] §f" + message), false);
        }
        sendActionBar(client, message);
    }

    private boolean checkPlayerAutoLogout(MinecraftClient client, ClientPlayerEntity player, ClientWorld world) {
        for (AbstractClientPlayerEntity other : world.getPlayers()) {
            if (other == player || other.isSpectator()) continue;
            String otherName = other.getName().getString();
            if (isNickWhitelisted(otherName)) continue;
            double dist = player.distanceTo(other);
            if (dist <= autoLogoutRadius) {
                String reason = "AutoLog: gracz " + otherName + " (" + String.format(Locale.US, "%.1f", dist) + " m)";
                stopDiamondBot(client, reason);
                if (client.getNetworkHandler() != null && client.getNetworkHandler().getConnection() != null) {
                    client.getNetworkHandler().getConnection().disconnect(Text.literal(reason));
                }
                return true;
            }
        }
        return false;
    }

    private void tickBot(MinecraftClient client, ClientPlayerEntity player, ClientWorld world) {
        if (autoLogoutEnabled && checkPlayerAutoLogout(client, player, world)) {
            return;
        }

        if (STOP_ON_FULL_INVENTORY && !hasInventorySpace(player)) {
            stopDiamondBot(client, "Pełne EQ! Wpisano /spawn i wyłączono bota. Wykopano (potw.): " + minedBlocksCount);
            if (client.getNetworkHandler() != null) {
                client.getNetworkHandler().sendChatCommand("spawn");
            }
            return;
        }

        int pickaxeStatus = equipBestPickaxe(client);
        if (pickaxeStatus == 0) {
            stopDiamondBot(client, "Brak kilofa w EQ (wytrzymałość > " + MIN_PICKAXE_DURABILITY + ")!");
            return;
        }
        if (pickaxeStatus == 2) {
            releaseAttackKey(client);
            resetMovementKeys(client);
            return;
        }

        // Ochrona obszaru: jeśli gracz wyszedł poza zaznaczony obszar — natychmiast zawróć do środka!
        if (hasValidArea() && !isPlayerInsideArea(player.getPos())) {
            abortAllActiveBreaks(client, player);
            walkStraightTo(client, player, getAreaCenter(), false);
            if (player.age % 6 == 0) {
                sendActionBar(client, "[v" + MOD_VERSION + "] Wracam do zaznaczonego obszaru!");
            }
            return;
        }

        if ("TURBO".equals(botMode)) {
            tickTurboChaos(client, player, world);
            return;
        }

        if ("RUDY".equals(botMode)) {
            tickOreHunter(client, player, world);
            return;
        }

        tickTunnel(client, player, world);
    }

    private void abortAllActiveBreaks(MinecraftClient client, ClientPlayerEntity player) {
        if (client.getNetworkHandler() != null && !packetProgress.isEmpty()) {
            for (BlockPos p : packetProgress.keySet()) {
                client.getNetworkHandler().sendPacket(new PlayerActionC2SPacket(
                        PlayerActionC2SPacket.Action.ABORT_DESTROY_BLOCK, p, getBestHitFace(client.world, player, p)));
            }
        }
        packetProgress.clear();
        packetStartTicks.clear();
        lockedTarget = null;
        lastHoldTarget = null;
        lastTurboOre = null;
        holdTargetBlock = null;
        targetAttemptTicks = 0;
        aimHoldTicks = 0;
    }

    private static boolean isHoldingActiveBlock(ClientWorld world, ClientPlayerEntity player) {
        return holdAttackMode
                && lastHoldTarget != null
                && packetProgress.containsKey(lastHoldTarget)
                && !pendingVerifyBreaks.containsKey(lastHoldTarget)
                && isTunnelBreakable(world, lastHoldTarget)
                && !isBlockSkipped(lastHoldTarget)
                && isPosInsideArea(lastHoldTarget)
                && player.getEyePos().distanceTo(Vec3d.ofCenter(lastHoldTarget)) <= MINE_REACH + 0.35;
    }

    // =========================================================================
    //  TRYB 1: RUDY — kopie wszystkie rudy widoczne przy sobie (bez zbierania!)
    // =========================================================================
    private void tickOreHunter(MinecraftClient client, ClientPlayerEntity player, ClientWorld world) {
        if (isHoldingActiveBlock(world, player)) {
            mineSingleBlockHoldMode(client, player, world, lastHoldTarget, "RUDY");
            return;
        }

        // Najpierw sprawdź rudę w zasięgu ręki (najpierw widoczne/odsłonięte!)
        BlockPos reachableOre = findNearestOre(world, player, MINE_REACH);
        if (reachableOre != null) {
            if (avoidLava && isTouchingLava(world, reachableOre)) {
                skipBlockTemporarily(reachableOre);
                return;
            }
            // Jeśli ruda jest w zasięgu, ale zasłonięta ścianą — najpierw przekop blok przed nią
            if (!hasExposedFace(world, reachableOre)) {
                BlockPos blocker = findPathBlockerToward(world, player, reachableOre);
                if (blocker != null && isPosInsideArea(blocker)) {
                    mineSingleBlockHonest(client, player, world, blocker, "Przekop do rudy");
                    return;
                }
            }
            mineSingleBlockHonest(client, player, world, reachableOre, "RUDY");
            return;
        }

        // Szukaj widocznej rudy w zasięgu skanowania (wewnątrz zaznaczonego obszaru)
        BlockPos nearbyOre = findNearestOre(world, player, scanRadius);
        if (nearbyOre == null) {
            releaseAttackKey(client);
            resetMovementKeys(client);
            if (player.age % 12 == 0) {
                sendActionBar(client, "[v" + MOD_VERSION + "] Brak rud w zasięgu " + scanRadius + "m | Wykopano: " + minedBlocksCount);
            }
            return;
        }

        if (avoidLava && isTouchingLava(world, nearbyOre)) {
            skipBlockTemporarily(nearbyOre);
            return;
        }

        // Jeśli między nami a rudą stoi blok na wysokości oczu/nóg — przekop go!
        BlockPos blocker = findPathBlockerToward(world, player, nearbyOre);
        if (blocker != null && isPosInsideArea(blocker)) {
            if (avoidLava && isTouchingLava(world, blocker)) {
                skipBlockTemporarily(nearbyOre);
                return;
            }
            mineSingleBlockHonest(client, player, world, blocker, "Przekop do rudy");
            return;
        }

        abortAllActiveBreaks(client, player);
        Vec3d goal = Vec3d.ofCenter(nearbyOre);
        if (hasValidArea() && !isPosInsideArea(nearbyOre)) {
            resetMovementKeys(client);
            return;
        }
        boolean needJump = nearbyOre.getY() > player.getBlockY()
                && Math.hypot(goal.x - player.getX(), goal.z - player.getZ()) > 0.85;
        walkStraightTo(client, player, goal, needJump);
        if (player.age % 6 == 0) {
            double d = player.getEyePos().distanceTo(goal);
            sendActionBar(client, "[v" + MOD_VERSION + "] Idę do rudy (" + String.format(Locale.US, "%.1f", d) + "m) | Wykopano: " + minedBlocksCount);
        }
    }

    // =========================================================================
    //  TRYB 2: TUNEL WxH (plus opcjonalnie pobliskie rudy w zasięgu ręki!)
    // =========================================================================
    private void tickTunnel(MinecraftClient client, ClientPlayerEntity player, ClientWorld world) {
        if (isHoldingActiveBlock(world, player)) {
            mineSingleBlockHoldMode(client, player, world, lastHoldTarget, "TUNEL");
            return;
        }
        if (mineNearbyOres) {
            BlockPos sideOre = findNearestOre(world, player, MINE_REACH);
            if (sideOre != null && hasExposedFace(world, sideOre) && isPosInsideArea(sideOre) && !(avoidLava && isTouchingLava(world, sideOre))) {
                mineSingleBlockHonest(client, player, world, sideOre, "Ruda obok");
                return;
            }
        }

        if (avoidLava && hasLavaAhead(world, tunnelStep)) {
            stopDiamondBot(client, "Wykryto LAWĘ w tunelu " + getTunnelLabel() + " — zatrzymano!");
            return;
        }

        List<BlockPos> sliceBlocks = getSliceBlocksToBreak(world, tunnelStep);

        if (sliceBlocks.isEmpty()) {
            abortAllActiveBreaks(client, player);
            Vec3d sliceCenter = getSliceFloorCenter(tunnelStep);
            if (hasValidArea() && !isPlayerInsideArea(sliceCenter)) {
                stopDiamondBot(client, "Osiągnięto krawędź zaznaczonego obszaru! Wykopano (potw.): " + minedBlocksCount);
                return;
            }
            double along = getAlongProgress(player.getPos());
            if (along < tunnelStep - 0.15) {
                walkStraightTo(client, player, sliceCenter, false);
                if (player.age % 6 == 0) {
                    sendActionBar(client, "[v" + MOD_VERSION + "] " + getModeDisplay() + " | Krok: "
                            + tunnelStep + " | Wykopano: " + minedBlocksCount);
                }
                return;
            }

            resetMovementKeys(client);
            tunnelStep++;
            if (tunnelStep % 5 == 0) {
                player.sendMessage(Text.literal("§b[DiamentBot v" + MOD_VERSION + "] §fWykopano §b" + (tunnelStep - 1)
                        + " §fkratek (" + getModeDisplay() + ", potwierdzone: " + minedBlocksCount + ")"), false);
            }
            return;
        }

        // Wybierz pierwszy blok ze ściany, który nie czeka już na potwierdzenie rozbicia
        BlockPos nextBlock = null;
        for (BlockPos p : sliceBlocks) {
            if (!pendingVerifyBreaks.containsKey(p)) {
                nextBlock = p;
                break;
            }
        }
        if (nextBlock == null) {
            resetMovementKeys(client);
            return;
        }

        mineSingleBlockHonest(client, player, world, nextBlock, getModeDisplay());
    }

    // =========================================================================
    //  TRYB 3: TURBO — ultra szybka kamera na rudy, kopie ze zwykłą prędkością!
    // =========================================================================
    private void tickTurboChaos(MinecraftClient client, ClientPlayerEntity player, ClientWorld world) {
        if (client.getNetworkHandler() == null) return;

        // Najpierw dokończ aktualnie kopany blok (nawet jeśli to przeszkoda przed rudą — zero pętli!)
        if (isHoldingActiveBlock(world, player)) {
            mineSingleBlockHoldMode(client, player, world, lastHoldTarget, "TURBO");
            return;
        }

        if (lockedTarget != null && (!isTunnelBreakable(world, lockedTarget)
                || !isOreBlock(world.getBlockState(lockedTarget))
                || !isPosInsideArea(lockedTarget)
                || isBlockSkipped(lockedTarget)
                || pendingVerifyBreaks.containsKey(lockedTarget)
                || player.getEyePos().distanceTo(Vec3d.ofCenter(lockedTarget)) > MINE_REACH + 0.3)) {
            if (packetProgress.containsKey(lockedTarget)) {
                client.getNetworkHandler().sendPacket(new PlayerActionC2SPacket(
                        PlayerActionC2SPacket.Action.ABORT_DESTROY_BLOCK, lockedTarget, getBestHitFace(world, player, lockedTarget)));
                packetProgress.remove(lockedTarget);
                packetStartTicks.remove(lockedTarget);
            }
            lockedTarget = null;
            targetAttemptTicks = 0;
        }

        if (lockedTarget == null) {
            List<BlockPos> ores = collectOresInReach(world, player);
            if (!ores.isEmpty()) {
                Collections.shuffle(ores, RANDOM);
                BlockPos picked = null;
                for (BlockPos c : ores) {
                    if (avoidLava && isTouchingLava(world, c)) {
                        skipBlockTemporarily(c);
                        continue;
                    }
                    if (world.getBlockState(c).calcBlockBreakingDelta(player, world, c) <= 0.0f) {
                        skipBlockTemporarily(c);
                        continue;
                    }
                    // Jeśli jest więcej niż 1 ruda w zasięgu, wybierz INNĄ niż poprzednia (szybki przeskok kamery!)
                    if (ores.size() > 1 && c.equals(lastTurboOre)) {
                        continue;
                    }
                    picked = c;
                    break;
                }
                if (picked == null) {
                    for (BlockPos c : ores) {
                        if (!isBlockSkipped(c)) {
                            picked = c;
                            break;
                        }
                    }
                }
                if (picked != null) {
                    lockedTarget = picked;
                    lastTurboOre = picked;
                    targetAttemptTicks = 0;
                }
            }
        }

        if (lockedTarget == null) {
            if (turboWalkTarget == null
                    || !isTunnelBreakable(world, turboWalkTarget)
                    || !isOreBlock(world.getBlockState(turboWalkTarget))
                    || !isPosInsideArea(turboWalkTarget)
                    || isBlockSkipped(turboWalkTarget)) {
                turboWalkTarget = findNearestOre(world, player, scanRadius);
            }
            if (turboWalkTarget != null) {
                BlockPos blocker = findPathBlockerToward(world, player, turboWalkTarget);
                if (blocker != null && isPosInsideArea(blocker) && !(avoidLava && isTouchingLava(world, blocker))) {
                    mineSingleBlockHonestFast(client, player, world, blocker, "TURBO");
                    return;
                }
                Vec3d goal = Vec3d.ofCenter(turboWalkTarget);
                boolean needJump = turboWalkTarget.getY() > player.getBlockY()
                        && Math.hypot(goal.x - player.getX(), goal.z - player.getZ()) > 0.85;
                smoothLookAt(player, goal, 180.0f, 180.0f);
                walkStraightTo(client, player, goal, needJump);
                if (player.age % 6 == 0) {
                    sendActionBar(client, "[v" + MOD_VERSION + "] TURBO idzie do rudy | Wykopano: " + minedBlocksCount);
                }
            } else {
                releaseAttackKey(client);
                resetMovementKeys(client);
                if (player.age % 12 == 0) {
                    sendActionBar(client, "[v" + MOD_VERSION + "] TURBO: brak rud w zasięgu " + scanRadius + "m | Wykopano: " + minedBlocksCount);
                }
            }
            return;
        }

        turboWalkTarget = null;
        int savedCooldown = breakCooldownTicks;
        breakCooldownTicks = 0;
        breakCooldown = 0;
        mineSingleBlockHonestFast(client, player, world, lockedTarget, "TURBO");
        breakCooldownTicks = savedCooldown;
    }

    private static void abortCurrentHoldBreak(MinecraftClient client, ClientWorld world, ClientPlayerEntity player) {
        if (lastHoldTarget != null && packetProgress.containsKey(lastHoldTarget)) {
            if (client.getNetworkHandler() != null) {
                client.getNetworkHandler().sendPacket(new PlayerActionC2SPacket(
                        PlayerActionC2SPacket.Action.ABORT_DESTROY_BLOCK, lastHoldTarget, getBestHitFace(world, player, lastHoldTarget)));
            }
            packetProgress.remove(lastHoldTarget);
            packetStartTicks.remove(lastHoldTarget);
        }
        lastHoldTarget = null;
        holdTargetBlock = null;
        lockedTarget = null;
        targetAttemptTicks = 0;
        aimHoldTicks = 0;
    }

    private static BlockHitResult findVisibleHit(ClientWorld world, ClientPlayerEntity player, BlockPos target) {
        Vec3d eyes = player.getEyePos();
        Vec3d center = Vec3d.ofCenter(target);
        Direction bestFace = getBestHitFace(world, player, target);
        Vec3d[] probes = new Vec3d[] {
                center.add(bestFace.getOffsetX() * 0.48, bestFace.getOffsetY() * 0.48, bestFace.getOffsetZ() * 0.48),
                center,
                center.add(0.0, 0.48, 0.0),
                center.add(0.0, -0.48, 0.0),
                center.add(0.48, 0.0, 0.0),
                center.add(-0.48, 0.0, 0.0),
                center.add(0.0, 0.0, 0.48),
                center.add(0.0, 0.0, -0.48)
        };
        BlockHitResult fallbackHit = null;
        for (Vec3d pt : probes) {
            if (eyes.distanceTo(pt) > MINE_REACH + 0.35) continue;
            BlockHitResult hit = world.raycast(new RaycastContext(
                    eyes, pt, RaycastContext.ShapeType.OUTLINE, RaycastContext.FluidHandling.NONE, player));
            if (hit.getType() == HitResult.Type.BLOCK) {
                if (hit.getBlockPos().equals(target)) {
                    return hit;
                }
                if (fallbackHit == null) {
                    fallbackHit = hit;
                }
            }
        }
        return fallbackHit;
    }

    private void mineSingleBlockHoldMode(MinecraftClient client, ClientPlayerEntity player, ClientWorld world, BlockPos target, String label) {
        if (client.getNetworkHandler() == null) return;
        // Nie pozwól vanilla handleBlockBreaking wysyłać ABORT/resetować postępu w trakcie naszych pakietów!
        releaseAttackKey(client);

        if (isBlockSkipped(target) || pendingVerifyBreaks.containsKey(target)) {
            return;
        }
        BlockState targetState = world.getBlockState(target);
        if (!isTunnelBreakable(world, target) || targetState.calcBlockBreakingDelta(player, world, target) <= 0.0f) {
            skipBlockTemporarily(target);
            abortCurrentHoldBreak(client, world, player);
            return;
        }

        Vec3d targetCenter = Vec3d.ofCenter(target);
        double dist = player.getEyePos().distanceTo(targetCenter);
        if (dist > MINE_REACH + 0.2) {
            abortCurrentHoldBreak(client, world, player);
            smoothLookAt(player, targetCenter, 180.0f, 180.0f);
            walkStraightTo(client, player, targetCenter, target.getY() > player.getBlockY());
            if (player.age % 6 == 0) {
                sendActionBar(client, "[v" + MOD_VERSION + "] Podchodzę (" + label + ") | Wykopano: " + minedBlocksCount);
            }
            return;
        }

        resetMovementKeys(client);

        // Raycast sprawdza dokładnie widoczną ściankę; jeśli blok zasłania inny, najpierw kopie zasłaniający!
        BlockHitResult exactHit = findVisibleHit(world, player, target);
        BlockPos minePos = target;
        Direction mineFace = getBestHitFace(world, player, target);
        Vec3d aimPoint = getBestFacePoint(world, player, target);
        if (exactHit != null && exactHit.getType() == HitResult.Type.BLOCK) {
            BlockPos hitPos = exactHit.getBlockPos();
            if (hitPos.equals(target)) {
                minePos = target;
                mineFace = exactHit.getSide();
                aimPoint = exactHit.getPos();
            } else if (isTunnelBreakable(world, hitPos) && !isBlockSkipped(hitPos)
                    && !pendingVerifyBreaks.containsKey(hitPos)
                    && isPosInsideArea(hitPos)
                    && player.getEyePos().distanceTo(exactHit.getPos()) <= MINE_REACH + 0.2
                    && !(avoidLava && isTouchingLava(world, hitPos))) {
                minePos = hitPos;
                mineFace = exactHit.getSide();
                aimPoint = exactHit.getPos();
            }
        }

        // Jeśli zmieniamy blok lub blok pod nami się zregenerował (Box PvP), przerwij stary pakiet i zacznij od nowa
        if (lastHoldTarget != null && (!lastHoldTarget.equals(minePos)
                || (holdTargetBlock != null && world.getBlockState(lastHoldTarget).getBlock() != holdTargetBlock))) {
            if (packetProgress.containsKey(lastHoldTarget)) {
                client.getNetworkHandler().sendPacket(new PlayerActionC2SPacket(
                        PlayerActionC2SPacket.Action.ABORT_DESTROY_BLOCK, lastHoldTarget, getBestHitFace(world, player, lastHoldTarget)));
                packetProgress.remove(lastHoldTarget);
                packetStartTicks.remove(lastHoldTarget);
            }
            lastHoldTarget = null;
            holdTargetBlock = null;
            targetAttemptTicks = 0;
            aimHoldTicks = 0;
        }

        BlockState mineState = world.getBlockState(minePos);
        if (!isTunnelBreakable(world, minePos) || mineState.calcBlockBreakingDelta(player, world, minePos) <= 0.0f) {
            skipBlockTemporarily(minePos);
            abortCurrentHoldBreak(client, world, player);
            return;
        }

        if (!minePos.equals(lastHoldTarget)) {
            lastHoldTarget = minePos;
            holdTargetBlock = mineState.getBlock();
            targetAttemptTicks = 0;
            aimHoldTicks = 0;
        }

        targetAttemptTicks++;
        if (targetAttemptTicks >= TARGET_TIMEOUT_TICKS) {
            abortCurrentHoldBreak(client, world, player);
            skipBlockTemporarily(minePos);
            sendActionBar(client, "[v" + MOD_VERSION + "] Pominięto blok po 5s — przeskakuję dalej!");
            return;
        }

        // Błyskawiczny obrót kamery na widoczną ściankę celu (180°)
        smoothLookAt(player, aimPoint, 180.0f, 180.0f);

        // Odczekaj 1 tick po obrocie, żeby serwer znał nasz kąt patrzenia przed START_DESTROY_BLOCK!
        if (!packetProgress.containsKey(minePos)) {
            if (aimHoldTicks < 1) {
                aimHoldTicks++;
                return;
            }
            client.getNetworkHandler().sendPacket(new PlayerActionC2SPacket(
                    PlayerActionC2SPacket.Action.START_DESTROY_BLOCK, minePos, mineFace));
            packetProgress.put(minePos, 0.0f);
            packetStartTicks.put(minePos, currentTick);
            aimHoldTicks = 0;
            player.swingHand(Hand.MAIN_HAND);
            // Gdy kilof rozbija blok w 1 tick (np. Eff V + Haste II), od razu wyślij do weryfikacji i przeskocz dalej!
            float instantDelta = Math.max(0.0f, mineState.calcBlockBreakingDelta(player, world, minePos));
            if (instantDelta >= 1.0f) {
                pendingVerifyBreaks.put(minePos, currentTick);
                pendingVerifyBlocks.put(minePos, mineState.getBlock());
                packetProgress.remove(minePos);
                packetStartTicks.remove(minePos);
                lastHoldTarget = null;
                holdTargetBlock = null;
                lockedTarget = null;
                targetAttemptTicks = 0;
            }
            return;
        }

        // Ciągłe machanie ręką jak przy stałym trzymaniu LPM
        if (player.age % 2 == 0) {
            player.swingHand(Hand.MAIN_HAND);
        }

        // W trybie TURBO kopie ze ZWYKŁĄ prędkością (1.0x), a kamera błyskawicznie przeskakuje na następną rudę!
        float speedMult = "TURBO".equals(label) ? 1.0f : mineSpeedFactor;
        float delta = Math.max(0.0f, mineState.calcBlockBreakingDelta(player, world, minePos)) * speedMult;
        float nextProg = packetProgress.getOrDefault(minePos, 0.0f) + delta;

        if (nextProg >= 1.0f) {
            client.getNetworkHandler().sendPacket(new PlayerActionC2SPacket(
                    PlayerActionC2SPacket.Action.STOP_DESTROY_BLOCK, minePos, mineFace));
            pendingVerifyBreaks.put(minePos, currentTick);
            pendingVerifyBlocks.put(minePos, mineState.getBlock());
            packetProgress.remove(minePos);
            packetStartTicks.remove(minePos);
            lastHoldTarget = null;
            holdTargetBlock = null;
            lockedTarget = null;
            targetAttemptTicks = 0;
            aimHoldTicks = 0;
        } else {
            packetProgress.put(minePos, nextProg);
        }

        if (player.age % 6 == 0) {
            int pct = Math.min(100, Math.round(nextProg * 100.0f));
            sendActionBar(client, "[v" + MOD_VERSION + "] " + label + " (" + pct + "%) | Wykopano (potw.): " + minedBlocksCount);
        }
    }

    private void mineSingleBlockHonestFast(MinecraftClient client, ClientPlayerEntity player, ClientWorld world, BlockPos target, String label) {
        if (holdAttackMode) {
            mineSingleBlockHoldMode(client, player, world, target, label);
            return;
        }
        if (client.getNetworkHandler() == null) return;
        BlockState targetState = world.getBlockState(target);
        if (targetState.calcBlockBreakingDelta(player, world, target) <= 0.0f) {
            skipBlockTemporarily(target);
            lockedTarget = null;
            targetAttemptTicks = 0;
            aimHoldTicks = 0;
            return;
        }
        targetAttemptTicks++;
        if (targetAttemptTicks >= TARGET_TIMEOUT_TICKS) {
            client.getNetworkHandler().sendPacket(new PlayerActionC2SPacket(
                    PlayerActionC2SPacket.Action.ABORT_DESTROY_BLOCK, target, getBestHitFace(world, player, target)));
            skipBlockTemporarily(target);
            packetProgress.remove(target);
            packetStartTicks.remove(target);
            lockedTarget = null;
            targetAttemptTicks = 0;
            aimHoldTicks = 0;
            sendActionBar(client, "[v" + MOD_VERSION + "] Pominięto blok po 5s — kopię następny!");
            return;
        }
        resetMovementKeys(client);
        Vec3d aimPoint = getBestFacePoint(world, player, target);
        smoothLookAt(player, aimPoint, 180.0f, 180.0f);
        if (!packetProgress.containsKey(target)) {
            if (!isAimedAt(player, aimPoint, 25.0f)) {
                aimHoldTicks = 0;
                return;
            }
            if (aimHoldTicks < 1) {
                aimHoldTicks++;
                return;
            }
        }
        Direction face = getBestHitFace(world, player, target);
        if (!packetProgress.containsKey(target)) {
            client.getNetworkHandler().sendPacket(new PlayerActionC2SPacket(
                    PlayerActionC2SPacket.Action.START_DESTROY_BLOCK, target, face));
            packetProgress.put(target, 0.0f);
            packetStartTicks.put(target, currentTick);
            aimHoldTicks = 0;
            player.swingHand(Hand.MAIN_HAND);
            return;
        }
        if (player.age % 2 == 0) {
            player.swingHand(Hand.MAIN_HAND);
        }
        // W trybie TURBO kamera przeskakuje ultra szybko na kolejne rudy, ale kopie ze zwykłą prędkością (1.0x)!
        float speedMult = "TURBO".equals(label) ? 1.0f : mineSpeedFactor;
        float delta = Math.max(0.0f, targetState.calcBlockBreakingDelta(player, world, target)) * speedMult;
        float nextProg = packetProgress.getOrDefault(target, 0.0f) + delta;
        if (nextProg >= 1.0f) {
            client.getNetworkHandler().sendPacket(new PlayerActionC2SPacket(
                    PlayerActionC2SPacket.Action.STOP_DESTROY_BLOCK, target, face));
            pendingVerifyBreaks.put(target, currentTick);
            pendingVerifyBlocks.put(target, targetState.getBlock());
            packetProgress.remove(target);
            packetStartTicks.remove(target);
            lockedTarget = null;
            targetAttemptTicks = 0;
            aimHoldTicks = 0;
        } else {
            packetProgress.put(target, nextProg);
        }
        if (player.age % 6 == 0) {
            int pct = Math.min(100, Math.round(nextProg * 100.0f));
            sendActionBar(client, "[v" + MOD_VERSION + "] " + label + " (" + pct + "%) | Wykopano (potw.): " + minedBlocksCount);
        }
    }

    private void mineSingleBlockHonest(MinecraftClient client, ClientPlayerEntity player, ClientWorld world, BlockPos target, String label) {
        if (holdAttackMode) {
            mineSingleBlockHoldMode(client, player, world, target, label);
            return;
        }
        if (client.getNetworkHandler() == null) return;

        if (lockedTarget != null && (!lockedTarget.equals(target) || !isTunnelBreakable(world, lockedTarget))) {
            if (packetProgress.containsKey(lockedTarget)) {
                client.getNetworkHandler().sendPacket(new PlayerActionC2SPacket(
                        PlayerActionC2SPacket.Action.ABORT_DESTROY_BLOCK, lockedTarget, getBestHitFace(world, player, lockedTarget)));
                packetProgress.remove(lockedTarget);
                packetStartTicks.remove(lockedTarget);
            }
            lockedTarget = null;
            targetAttemptTicks = 0;
            aimHoldTicks = 0;
        }

        if (breakCooldown > 0) {
            breakCooldown--;
            resetMovementKeys(client);
            return;
        }

        if (pendingVerifyBreaks.containsKey(target) || isBlockSkipped(target)) {
            resetMovementKeys(client);
            return;
        }

        BlockState targetState = world.getBlockState(target);
        if (targetState.calcBlockBreakingDelta(player, world, target) <= 0.0f) {
            skipBlockTemporarily(target);
            lockedTarget = null;
            targetAttemptTicks = 0;
            aimHoldTicks = 0;
            return;
        }

        if (lockedTarget == null) {
            lockedTarget = target;
            targetAttemptTicks = 0;
            aimHoldTicks = 0;
        }

        // Po 5 sekundach bez wykopania bloku — od razu pomiń i kop następny!
        targetAttemptTicks++;
        if (targetAttemptTicks >= TARGET_TIMEOUT_TICKS) {
            client.getNetworkHandler().sendPacket(new PlayerActionC2SPacket(
                    PlayerActionC2SPacket.Action.ABORT_DESTROY_BLOCK, lockedTarget, getBestHitFace(world, player, lockedTarget)));
            skipBlockTemporarily(lockedTarget);
            packetProgress.remove(lockedTarget);
            packetStartTicks.remove(lockedTarget);
            lockedTarget = null;
            targetAttemptTicks = 0;
            aimHoldTicks = 0;
            breakCooldown = Math.min(breakCooldownTicks, 2);
            sendActionBar(client, "[v" + MOD_VERSION + "] Pominięto blok po 5s — kopię następny!");
            return;
        }

        Vec3d aimPoint = Vec3d.ofCenter(lockedTarget);
        double dist = player.getEyePos().distanceTo(aimPoint);

        smoothLookAt(player, aimPoint, 48.0f, 38.0f);

        if (dist > MINE_REACH) {
            if (packetProgress.containsKey(lockedTarget)) {
                client.getNetworkHandler().sendPacket(new PlayerActionC2SPacket(
                        PlayerActionC2SPacket.Action.ABORT_DESTROY_BLOCK, lockedTarget, getBestHitFace(world, player, lockedTarget)));
                packetProgress.remove(lockedTarget);
                packetStartTicks.remove(lockedTarget);
            }
            aimHoldTicks = 0;
            walkStraightTo(client, player, aimPoint, lockedTarget.getY() > player.getBlockY());
            if (player.age % 6 == 0) {
                sendActionBar(client, "[v" + MOD_VERSION + "] Podchodzę (" + label + ") | Wykopano: " + minedBlocksCount);
            }
            return;
        }

        resetMovementKeys(client);

        if (!packetProgress.containsKey(lockedTarget)) {
            if (!isAimedAt(player, aimPoint, 20.0f)) {
                aimHoldTicks = 0;
                return;
            }
            if (aimHoldTicks < 1) {
                aimHoldTicks++;
                return;
            }
        }

        Direction face = getBestHitFace(world, player, lockedTarget);
        if (!packetProgress.containsKey(lockedTarget)) {
            client.getNetworkHandler().sendPacket(new PlayerActionC2SPacket(
                    PlayerActionC2SPacket.Action.START_DESTROY_BLOCK, lockedTarget, face));
            packetProgress.put(lockedTarget, 0.0f);
            packetStartTicks.put(lockedTarget, currentTick);
            aimHoldTicks = 0;
            player.swingHand(Hand.MAIN_HAND);
            return;
        }

        if (player.age % 4 == 0) {
            player.swingHand(Hand.MAIN_HAND);
        }

        float delta = Math.max(0.0f, targetState.calcBlockBreakingDelta(player, world, lockedTarget)) * mineSpeedFactor;
        float nextProg = packetProgress.getOrDefault(lockedTarget, 0.0f) + delta;

        if (nextProg >= 1.0f) {
            client.getNetworkHandler().sendPacket(new PlayerActionC2SPacket(
                    PlayerActionC2SPacket.Action.STOP_DESTROY_BLOCK, lockedTarget, face));
            pendingVerifyBreaks.put(lockedTarget, currentTick);
            pendingVerifyBlocks.put(lockedTarget, targetState.getBlock());
            packetProgress.remove(lockedTarget);
            packetStartTicks.remove(lockedTarget);
            breakCooldown = breakCooldownTicks;
            lockedTarget = null;
            targetAttemptTicks = 0;
            aimHoldTicks = 0;
        } else {
            packetProgress.put(lockedTarget, nextProg);
        }

        if (player.age % 6 == 0) {
            int pct = Math.min(100, Math.round(nextProg * 100.0f));
            sendActionBar(client, "[v" + MOD_VERSION + "] " + label + " (" + pct + "%) | Wykopano (potw.): " + minedBlocksCount);
        }
    }

    private List<BlockPos> collectRandomBlocksInReach(ClientWorld world, ClientPlayerEntity player) {
        List<BlockPos> exposed = new ArrayList<>();
        List<BlockPos> fallback = new ArrayList<>();
        Vec3d eyes = player.getEyePos();
        int px = player.getBlockX();
        int py = player.getBlockY();
        int pz = player.getBlockZ();
        int r = (int) Math.ceil(MINE_REACH);

        for (int dx = -r; dx <= r; dx++) {
            for (int dy = -1; dy <= r; dy++) {
                for (int dz = -r; dz <= r; dz++) {
                    // Nie kop bloku bezpośrednio pod swoimi stopami, żeby nie wpaść w przepaść
                    if (dx == 0 && dz == 0 && dy < 0) continue;
                    BlockPos pos = new BlockPos(px + dx, py + dy, pz + dz);
                    if (isBlockSkipped(pos) || pendingVerifyBreaks.containsKey(pos)) continue;
                    if (!isPosInsideArea(pos)) continue;
                    if (eyes.distanceTo(Vec3d.ofCenter(pos)) > MINE_REACH) continue;
                    BlockState state = world.getBlockState(pos);
                    if (!isTunnelBreakable(world, pos)) continue;
                    // W trybie TURBO kopie WSZYSTKO co popadnie (respektuje tylko wykluczenia EXCLUDE)
                    if ("EXCLUDE".equals(blockFilterMode) && !matchesBlockFilter(state)) continue;
                    if (hasExposedFace(world, pos)) {
                        exposed.add(pos);
                    } else {
                        fallback.add(pos);
                    }
                }
            }
        }
        return !exposed.isEmpty() ? exposed : fallback;
    }

    private List<BlockPos> collectOresInReach(ClientWorld world, ClientPlayerEntity player) {
        List<BlockPos> exposed = new ArrayList<>();
        List<BlockPos> fallback = new ArrayList<>();
        Vec3d eyes = player.getEyePos();
        int px = player.getBlockX();
        int py = player.getBlockY();
        int pz = player.getBlockZ();
        int r = (int) Math.ceil(MINE_REACH);

        for (int dx = -r; dx <= r; dx++) {
            for (int dy = -2; dy <= r; dy++) {
                for (int dz = -r; dz <= r; dz++) {
                    if (dx == 0 && dz == 0 && dy < 0) continue;
                    BlockPos pos = new BlockPos(px + dx, py + dy, pz + dz);
                    if (isBlockSkipped(pos) || pendingVerifyBreaks.containsKey(pos)) continue;
                    if (!isPosInsideArea(pos)) continue;
                    if (eyes.distanceTo(Vec3d.ofCenter(pos)) > MINE_REACH) continue;
                    BlockState state = world.getBlockState(pos);
                    if (!isTunnelBreakable(world, pos)) continue;
                    if (!isOreBlock(state)) continue;
                    if ("EXCLUDE".equals(blockFilterMode) && !matchesBlockFilter(state)) continue;
                    if (hasExposedFace(world, pos)) {
                        exposed.add(pos);
                    } else {
                        fallback.add(pos);
                    }
                }
            }
        }
        return !exposed.isEmpty() ? exposed : fallback;
    }

    private BlockPos findNearestMatchingBlock(ClientWorld world, ClientPlayerEntity player, int radius) {
        Vec3d eyes = player.getEyePos();
        int px = player.getBlockX();
        int py = player.getBlockY();
        int pz = player.getBlockZ();
        BlockPos bestExposed = null;
        double bestExposedDistSq = Double.MAX_VALUE;
        BlockPos bestAny = null;
        double bestAnyDistSq = Double.MAX_VALUE;
        int r = Math.min(radius, 14);

        for (int dx = -r; dx <= r; dx++) {
            for (int dy = -2; dy <= 5; dy++) {
                for (int dz = -r; dz <= r; dz++) {
                    if (dx == 0 && dz == 0 && dy < 0) continue;
                    BlockPos pos = new BlockPos(px + dx, py + dy, pz + dz);
                    if (isBlockSkipped(pos) || pendingVerifyBreaks.containsKey(pos)) continue;
                    if (!isPosInsideArea(pos)) continue;
                    BlockState state = world.getBlockState(pos);
                    if (!isTunnelBreakable(world, pos)) continue;
                    if ("TURBO".equals(botMode)) {
                        if ("EXCLUDE".equals(blockFilterMode) && !matchesBlockFilter(state)) continue;
                    } else if (!matchesBlockFilter(state)) {
                        continue;
                    }
                    if (avoidLava && isTouchingLava(world, pos)) continue;
                    double dSq = eyes.squaredDistanceTo(Vec3d.ofCenter(pos));
                    if (hasExposedFace(world, pos)) {
                        if (dSq < bestExposedDistSq) {
                            bestExposedDistSq = dSq;
                            bestExposed = pos;
                        }
                    } else if (dSq < bestAnyDistSq) {
                        bestAnyDistSq = dSq;
                        bestAny = pos;
                    }
                }
            }
        }
        return bestExposed != null ? bestExposed : bestAny;
    }

    private static int countOresInRange(ClientWorld world, ClientPlayerEntity player, double maxRange) {
        Vec3d eyes = player.getEyePos();
        int px = player.getBlockX();
        int py = player.getBlockY();
        int pz = player.getBlockZ();
        int r = (int) Math.ceil(maxRange);
        double maxRangeSq = maxRange * maxRange;
        int count = 0;
        int ry = Math.min(r, 12);
        for (int dx = -r; dx <= r; dx++) {
            for (int dy = -ry; dy <= ry; dy++) {
                for (int dz = -r; dz <= r; dz++) {
                    BlockPos pos = new BlockPos(px + dx, py + dy, pz + dz);
                    if (!isPosInsideArea(pos)) continue;
                    if (eyes.squaredDistanceTo(Vec3d.ofCenter(pos)) > maxRangeSq) continue;
                    BlockState state = world.getBlockState(pos);
                    if (!isTunnelBreakable(world, pos)) continue;
                    if (!isOreBlock(state)) continue;
                    if ("EXCLUDE".equals(blockFilterMode) && !matchesBlockFilter(state)) continue;
                    count++;
                }
            }
        }
        return count;
    }

    private BlockPos findNearestOre(ClientWorld world, ClientPlayerEntity player, double maxRange) {
        Vec3d eyes = player.getEyePos();
        int px = player.getBlockX();
        int py = player.getBlockY();
        int pz = player.getBlockZ();
        int r = (int) Math.ceil(maxRange);
        int ry = Math.min(r, 12);
        double maxRangeSq = maxRange * maxRange;
        BlockPos bestExposed = null;
        double bestExposedDistSq = Double.MAX_VALUE;
        BlockPos bestAny = null;
        double bestAnyDistSq = Double.MAX_VALUE;

        for (int dx = -r; dx <= r; dx++) {
            for (int dy = -ry; dy <= ry; dy++) {
                for (int dz = -r; dz <= r; dz++) {
                    BlockPos pos = new BlockPos(px + dx, py + dy, pz + dz);
                    if (isBlockSkipped(pos) || pendingVerifyBreaks.containsKey(pos)) continue;
                    if (!isPosInsideArea(pos)) continue;
                    double dSq = eyes.squaredDistanceTo(Vec3d.ofCenter(pos));
                    if (dSq > maxRangeSq) continue;
                    BlockState state = world.getBlockState(pos);
                    if (!isTunnelBreakable(world, pos)) continue;
                    if (!isOreBlock(state)) continue;
                    // Tryb RUDY ignoruje filtr ONLY (żeby np. lista kamieni nie blokowała rud!) — respektuje tylko EXCLUDE
                    if ("EXCLUDE".equals(blockFilterMode) && !matchesBlockFilter(state)) continue;
                    if (hasExposedFace(world, pos)) {
                        if (dSq < bestExposedDistSq) {
                            bestExposedDistSq = dSq;
                            bestExposed = pos;
                        }
                    } else if (dSq < bestAnyDistSq) {
                        bestAnyDistSq = dSq;
                        bestAny = pos;
                    }
                }
            }
        }
        return bestExposed != null ? bestExposed : bestAny;
    }

    private BlockPos findPathBlockerToward(ClientWorld world, ClientPlayerEntity player, BlockPos goal) {
        Vec3d eyes = player.getEyePos();
        Vec3d dir = Vec3d.ofCenter(goal).subtract(eyes);
        double len = dir.length();
        if (len < 0.5) return null;
        Vec3d step = dir.multiply(1.0 / len);

        for (double dist = 0.5; dist <= Math.min(MINE_REACH - 0.05, len); dist += 0.35) {
            Vec3d sample = eyes.add(step.multiply(dist));
            BlockPos eyeBlock = BlockPos.ofFloored(sample);
            if (!eyeBlock.equals(goal) && isTunnelBreakable(world, eyeBlock) && !isBlockSkipped(eyeBlock) && !pendingVerifyBreaks.containsKey(eyeBlock)) {
                return eyeBlock;
            }
            if (goal.getY() >= player.getBlockY()) {
                BlockPos footBlock = BlockPos.ofFloored(sample.x, player.getY() + 0.2, sample.z);
                if (!footBlock.equals(goal) && isTunnelBreakable(world, footBlock) && !isBlockSkipped(footBlock) && !pendingVerifyBreaks.containsKey(footBlock)) {
                    return footBlock;
                }
            }
        }
        return null;
    }

    private static boolean hasExposedFace(ClientWorld world, BlockPos pos) {
        for (Direction d : Direction.values()) {
            BlockPos n = pos.offset(d);
            BlockState ns = world.getBlockState(n);
            if (ns.isAir() || ns.isReplaceable() || !ns.isOpaqueFullCube()) {
                return true;
            }
        }
        return false;
    }

    private static boolean isOreBlock(BlockState state) {
        String path = Registries.BLOCK.getId(state.getBlock()).getPath().toLowerCase(Locale.ROOT);
        if (path.endsWith("_ore") || path.contains("_ore")) return true;
        return path.equals("ancient_debris")
                || path.equals("gilded_blackstone")
                || path.equals("raw_iron_block")
                || path.equals("raw_copper_block")
                || path.equals("raw_gold_block")
                || path.equals("diamond_block")
                || path.equals("gold_block")
                || path.equals("iron_block")
                || path.equals("emerald_block")
                || path.equals("coal_block")
                || path.equals("redstone_block")
                || path.equals("lapis_block")
                || path.equals("copper_block")
                || path.equals("netherite_block")
                || path.equals("amethyst_block");
    }

    private static boolean isTouchingLava(ClientWorld world, BlockPos pos) {
        if (world.getBlockState(pos).isOf(Blocks.LAVA)) return true;
        for (Direction d : Direction.values()) {
            if (world.getBlockState(pos.offset(d)).isOf(Blocks.LAVA)) return true;
        }
        return false;
    }

    private static int[] getDyOrder(int height) {
        int[] res = new int[height];
        int idx = 0;
        if (height >= 2) res[idx++] = 1;
        if (height >= 1) res[idx++] = 0;
        for (int dy = 2; dy < height; dy++) {
            res[idx++] = dy;
        }
        return res;
    }

    private static int[] getSideOrder(int width) {
        int[] res = new int[width];
        int idx = 0;
        res[idx++] = 0;
        for (int offset = 1; idx < width; offset++) {
            if (idx < width) res[idx++] = -offset;
            if (idx < width) res[idx++] = offset;
        }
        return res;
    }

    private static List<BlockPos> getSliceBlocksToBreak(ClientWorld world, int step) {
        List<BlockPos> list = new ArrayList<>(tunnelWidth * tunnelHeight);
        int fx = tunnelDir.getOffsetX();
        int fz = tunnelDir.getOffsetZ();
        int rx = tunnelRight.getOffsetX();
        int rz = tunnelRight.getOffsetZ();

        int[] dyOrder = getDyOrder(tunnelHeight);
        int[] sideOrder = getSideOrder(tunnelWidth);

        for (int dy : dyOrder) {
            for (int side : sideOrder) {
                BlockPos p = new BlockPos(
                        tunnelOrigin.getX() + fx * step + rx * side,
                        tunnelOrigin.getY() + dy,
                        tunnelOrigin.getZ() + fz * step + rz * side
                );
                if (isBlockSkipped(p)) continue;
                if (!isPosInsideArea(p)) continue;
                if (isTunnelBreakable(world, p) && matchesBlockFilter(world.getBlockState(p))) {
                    list.add(p);
                }
            }
        }
        return list;
    }

    private static boolean matchesBlockFilter(BlockState state) {
        if ("ALL".equals(blockFilterMode)) {
            return true;
        }
        Identifier id = Registries.BLOCK.getId(state.getBlock());
        String path = id.getPath().toLowerCase(Locale.ROOT);
        boolean matched = false;
        for (String pattern : blockFilterList) {
            if (pattern.isEmpty()) continue;
            if (pattern.startsWith("*") && pattern.endsWith("*") && pattern.length() > 2) {
                if (path.contains(pattern.substring(1, pattern.length() - 1))) {
                    matched = true;
                    break;
                }
            } else if (pattern.startsWith("*")) {
                if (path.endsWith(pattern.substring(1))) {
                    matched = true;
                    break;
                }
            } else if (pattern.endsWith("*")) {
                if (path.startsWith(pattern.substring(0, pattern.length() - 1))) {
                    matched = true;
                    break;
                }
            } else if (path.equals(pattern)) {
                matched = true;
                break;
            }
        }
        if ("ONLY".equals(blockFilterMode)) {
            return matched;
        }
        return !matched;
    }

    private boolean hasLavaAhead(ClientWorld world, int step) {
        int fx = tunnelDir.getOffsetX();
        int fz = tunnelDir.getOffsetZ();
        int rx = tunnelRight.getOffsetX();
        int rz = tunnelRight.getOffsetZ();

        int[] sideOrder = getSideOrder(tunnelWidth);
        for (int dy = 0; dy < tunnelHeight; dy++) {
            for (int side : sideOrder) {
                BlockPos p = new BlockPos(
                        tunnelOrigin.getX() + fx * step + rx * side,
                        tunnelOrigin.getY() + dy,
                        tunnelOrigin.getZ() + fz * step + rz * side
                );
                if (world.getBlockState(p).isOf(Blocks.LAVA)) {
                    return true;
                }
            }
        }
        BlockPos floorAhead = new BlockPos(
                tunnelOrigin.getX() + fx * step,
                tunnelOrigin.getY() - 1,
                tunnelOrigin.getZ() + fz * step
        );
        return world.getBlockState(floorAhead).isOf(Blocks.LAVA);
    }

    private static boolean isTunnelBreakable(ClientWorld world, BlockPos pos) {
        BlockState state = world.getBlockState(pos);
        if (state.isAir() || state.isOf(Blocks.BEDROCK)) return false;
        if (state.isOf(Blocks.LAVA) || state.isOf(Blocks.WATER)) return false;
        if (state.getHardness(world, pos) < 0.0f) return false;
        return !state.getCollisionShape(world, pos).isEmpty() || !state.isReplaceable();
    }

    private Vec3d getSliceFloorCenter(int step) {
        return new Vec3d(
                tunnelOrigin.getX() + tunnelDir.getOffsetX() * step + 0.5,
                tunnelOrigin.getY(),
                tunnelOrigin.getZ() + tunnelDir.getOffsetZ() * step + 0.5
        );
    }

    private double getAlongProgress(Vec3d pos) {
        double dx = pos.x - (tunnelOrigin.getX() + 0.5);
        double dz = pos.z - (tunnelOrigin.getZ() + 0.5);
        return dx * tunnelDir.getOffsetX() + dz * tunnelDir.getOffsetZ();
    }

    private void walkStraightTo(MinecraftClient client, ClientPlayerEntity player, Vec3d target, boolean jump) {
        Vec3d eyes = player.getEyePos();
        double dx = target.x - eyes.x;
        double dz = target.z - eyes.z;
        float desiredYaw = (Math.hypot(dx, dz) > 0.2)
                ? (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0)
                : directionToYaw(tunnelDir);
        float deltaYaw = MathHelper.wrapDegrees(desiredYaw - player.getYaw());
        player.setYaw(player.getYaw() + MathHelper.clamp(deltaYaw, -45.0f, 45.0f));
        player.setPitch(MathHelper.clamp(player.getPitch() * 0.6f, -35.0f, 35.0f));

        float remainingYaw = Math.abs(MathHelper.wrapDegrees(desiredYaw - player.getYaw()));
        if (remainingYaw <= 60.0f) {
            client.options.forwardKey.setPressed(true);
            client.options.jumpKey.setPressed(jump);
            client.options.sprintKey.setPressed(false);
        } else {
            resetMovementKeys(client);
        }
    }

    private static float directionToYaw(Direction dir) {
        return switch (dir) {
            case SOUTH -> 0.0f;
            case WEST -> 90.0f;
            case NORTH -> 180.0f;
            case EAST -> -90.0f;
            default -> 0.0f;
        };
    }

    private boolean isTargetDropItem(ItemStack stack) {
        return stack.isOf(Items.DIAMOND) || stack.isOf(Items.DIAMOND_BLOCK) || stack.isOf(Items.DIAMOND_ORE) || stack.isOf(Items.DEEPSLATE_DIAMOND_ORE) || stack.isOf(Items.EMERALD) || stack.isOf(Items.EMERALD_BLOCK) || stack.isOf(Items.EMERALD_ORE) || stack.isOf(Items.DEEPSLATE_EMERALD_ORE) || stack.isOf(Items.RAW_GOLD) || stack.isOf(Items.GOLD_INGOT) || stack.isOf(Items.GOLD_NUGGET) || stack.isOf(Items.GOLD_BLOCK) || stack.isOf(Items.RAW_GOLD_BLOCK) || stack.isOf(Items.GOLD_ORE) || stack.isOf(Items.DEEPSLATE_GOLD_ORE) || stack.isOf(Items.NETHER_GOLD_ORE) || stack.isOf(Items.RAW_IRON) || stack.isOf(Items.IRON_INGOT) || stack.isOf(Items.IRON_BLOCK) || stack.isOf(Items.RAW_IRON_BLOCK) || stack.isOf(Items.IRON_ORE) || stack.isOf(Items.DEEPSLATE_IRON_ORE) || stack.isOf(Items.RAW_COPPER) || stack.isOf(Items.COPPER_INGOT) || stack.isOf(Items.COPPER_BLOCK) || stack.isOf(Items.RAW_COPPER_BLOCK) || stack.isOf(Items.COPPER_ORE) || stack.isOf(Items.DEEPSLATE_COPPER_ORE) || stack.isOf(Items.COAL) || stack.isOf(Items.COAL_BLOCK) || stack.isOf(Items.COAL_ORE) || stack.isOf(Items.DEEPSLATE_COAL_ORE) || stack.isOf(Items.REDSTONE) || stack.isOf(Items.REDSTONE_BLOCK) || stack.isOf(Items.REDSTONE_ORE) || stack.isOf(Items.DEEPSLATE_REDSTONE_ORE) || stack.isOf(Items.LAPIS_LAZULI) || stack.isOf(Items.LAPIS_BLOCK) || stack.isOf(Items.LAPIS_ORE) || stack.isOf(Items.DEEPSLATE_LAPIS_ORE) || stack.isOf(Items.NETHERITE_BLOCK) || stack.isOf(Items.ANCIENT_DEBRIS) || stack.isOf(Items.NETHERITE_SCRAP) || stack.isOf(Items.NETHERITE_INGOT) || stack.isOf(Items.QUARTZ) || stack.isOf(Items.QUARTZ_BLOCK) || stack.isOf(Items.NETHER_QUARTZ_ORE);
    }

    private boolean hasInventorySpace(ClientPlayerEntity player) {
        for (int i = 0; i < 36; i++) {
            ItemStack stack = player.getInventory().getStack(i);
            if (stack.isEmpty()) return true;
            if (isTargetDropItem(stack) && stack.getCount() < stack.getMaxCount()) {
                return true;
            }
        }
        return false;
    }

    private int equipBestPickaxe(MinecraftClient client) {
        ClientPlayerEntity player = client.player;
        if (player == null || client.interactionManager == null) return 0;

        int bestSlot = -1;
        int bestRank = Integer.MAX_VALUE;

        for (int i = 0; i < 36; i++) {
            ItemStack stack = player.getInventory().getStack(i);
            if (!stack.isIn(ItemTags.PICKAXES)) continue;

            int rank = pickaxeRank(stack.getItem());
            if (rank >= 99) continue;

            int remaining = stack.isDamageable() ? stack.getMaxDamage() - stack.getDamage() : Integer.MAX_VALUE;
            if (remaining <= MIN_PICKAXE_DURABILITY) continue;

            if (rank < bestRank) {
                bestRank = rank;
                bestSlot = i;
            }
        }

        if (bestSlot == -1) return 0;

        int currentSlot = player.getInventory().getSelectedSlot();
        if (bestSlot == currentSlot) {
            return 1;
        }

        if (bestSlot < 9) {
            player.getInventory().setSelectedSlot(bestSlot);
        } else {
            client.interactionManager.clickSlot(
                    player.playerScreenHandler.syncId,
                    bestSlot,
                    currentSlot,
                    SlotActionType.SWAP,
                    player
            );
        }
        return 2;
    }

    private static int pickaxeRank(Item item) {
        if (item == Items.NETHERITE_PICKAXE) return 1;
        if (item == Items.DIAMOND_PICKAXE) return 2;
        if (item == Items.IRON_PICKAXE) return 3;
        if (item == Items.STONE_PICKAXE) return 4;
        if (item == Items.GOLDEN_PICKAXE) return 5;
        if (item == Items.WOODEN_PICKAXE) return 6;
        return 99;
    }

    private static void holdAttackKey(MinecraftClient client) {
        if (client.currentScreen == null) {
            client.options.attackKey.setPressed(true);
        }
    }

    private static void releaseAttackKey(MinecraftClient client) {
        client.options.attackKey.setPressed(false);
    }

    private static Vec3d getBestFacePoint(ClientWorld world, ClientPlayerEntity player, BlockPos pos) {
        Direction face = getBestHitFace(world, player, pos);
        return Vec3d.ofCenter(pos).add(face.getOffsetX() * 0.45, face.getOffsetY() * 0.45, face.getOffsetZ() * 0.45);
    }

    private static void resetMovementKeys(MinecraftClient client) {
        client.options.forwardKey.setPressed(false);
        client.options.jumpKey.setPressed(false);
        client.options.sprintKey.setPressed(false);
    }

    private static Direction getBestHitFace(ClientWorld world, ClientPlayerEntity player, BlockPos pos) {
        Vec3d eyes = player.getEyePos();
        Vec3d center = Vec3d.ofCenter(pos);
        double dx = eyes.x - center.x;
        double dy = eyes.y - center.y;
        double dz = eyes.z - center.z;

        // Najpierw preferuj odsłoniętą ściankę zwróconą w stronę gracza (żeby serwer uznał uderzenie!)
        Direction bestDir = null;
        double bestDot = -Double.MAX_VALUE;
        if (world != null) {
            for (Direction d : Direction.values()) {
                BlockPos n = pos.offset(d);
                BlockState ns = world.getBlockState(n);
                if (ns.isOpaqueFullCube()) continue;
                double dot = dx * d.getOffsetX() + dy * d.getOffsetY() + dz * d.getOffsetZ();
                if (dot > bestDot) {
                    bestDot = dot;
                    bestDir = d;
                }
            }
        }
        if (bestDir != null) return bestDir;

        double adx = Math.abs(dx);
        double ady = Math.abs(dy);
        double adz = Math.abs(dz);
        if (ady >= adx && ady >= adz) {
            return dy > 0 ? Direction.UP : Direction.DOWN;
        }
        if (adx >= adz) {
            return dx > 0 ? Direction.EAST : Direction.WEST;
        }
        return dz > 0 ? Direction.SOUTH : Direction.NORTH;
    }

    private void smoothLookAt(ClientPlayerEntity player, Vec3d target, float maxYawStep, float maxPitchStep) {
        Vec3d eyes = player.getEyePos();
        double dx = target.x - eyes.x;
        double dy = target.y - eyes.y;
        double dz = target.z - eyes.z;
        double distXZ = Math.sqrt(dx * dx + dz * dz);

        float desiredYaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
        float desiredPitch = (float) -Math.toDegrees(Math.atan2(dy, distXZ));

        float deltaYaw = MathHelper.wrapDegrees(desiredYaw - player.getYaw());
        float deltaPitch = desiredPitch - player.getPitch();

        player.setYaw(player.getYaw() + MathHelper.clamp(deltaYaw, -maxYawStep, maxYawStep));
        player.setPitch(MathHelper.clamp(player.getPitch() + MathHelper.clamp(deltaPitch, -maxPitchStep, maxPitchStep), -90.0f, 90.0f));
    }

    private boolean isAimedAt(ClientPlayerEntity player, Vec3d target, float maxAngleDeg) {
        Vec3d eyes = player.getEyePos();
        double dx = target.x - eyes.x;
        double dy = target.y - eyes.y;
        double dz = target.z - eyes.z;
        double distXZ = Math.sqrt(dx * dx + dz * dz);

        float desiredYaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
        float desiredPitch = (float) -Math.toDegrees(Math.atan2(dy, distXZ));

        float deltaYaw = Math.abs(MathHelper.wrapDegrees(desiredYaw - player.getYaw()));
        float deltaPitch = Math.abs(desiredPitch - player.getPitch());
        return deltaYaw <= maxAngleDeg && deltaPitch <= maxAngleDeg;
    }

    private static void sendActionBar(MinecraftClient client, String message) {
        if (client.player != null) {
            client.player.sendMessage(Text.literal(message), true);
        }
    }

    // =========================================================================
    //  GUI W GRZE — DiamentConfigScreen (4 zakładki: Główne / Obszar / Bloki&Nicki / Bindy)
    // =========================================================================
    private static class DiamentConfigScreen extends Screen {
        private static final int PANEL_W = 356;
        private static final int PANEL_H = 244;

        private final Screen parent;
        private int activeTab = 0; // 0=Główne, 1=Obszar, 2=Bloki&Nicki, 3=Bindy
        private int listeningBind = -1;
        private int blockPage = 0;
        private int nickPage = 0;

        private TextFieldWidget blockField;
        private TextFieldWidget nickField;
        private String pendingBlockText = "";
        private String pendingNickText = "";

        protected DiamentConfigScreen(Screen parent) {
            super(Text.literal("DiamentBot v" + MOD_VERSION));
            this.parent = parent;
        }

        private int panelX() {
            return (this.width - PANEL_W) / 2;
        }

        private int panelY() {
            return Math.max(6, (this.height - PANEL_H) / 2);
        }

        @Override
        protected void init() {
            rebuildUi();
        }

        private void rebuildUi() {
            if (blockField != null) pendingBlockText = blockField.getText();
            if (nickField != null) pendingNickText = nickField.getText();
            blockField = null;
            nickField = null;
            this.clearChildren();

            int px = panelX();
            int py = panelY();

            // 4 Zakładki
            int tabW = 81;
            int tabY = py + 24;
            this.addDrawableChild(ButtonWidget.builder(Text.literal(activeTab == 0 ? "§aGłówne" : "Główne"), b -> {
                listeningBind = -1; activeTab = 0; rebuildUi();
            }).dimensions(px + 10, tabY, tabW, 18).build());
            this.addDrawableChild(ButtonWidget.builder(Text.literal(activeTab == 1 ? "§aObszar" : "Obszar"), b -> {
                listeningBind = -1; activeTab = 1; rebuildUi();
            }).dimensions(px + 95, tabY, tabW, 18).build());
            this.addDrawableChild(ButtonWidget.builder(Text.literal(activeTab == 2 ? "§aBloki/Nicki" : "Bloki/Nicki"), b -> {
                listeningBind = -1; activeTab = 2; rebuildUi();
            }).dimensions(px + 180, tabY, tabW, 18).build());
            this.addDrawableChild(ButtonWidget.builder(Text.literal(activeTab == 3 ? "§aBindy" : "Bindy"), b -> {
                listeningBind = -1; activeTab = 3; rebuildUi();
            }).dimensions(px + 265, tabY, tabW, 18).build());

            if (activeTab == 0) {
                buildMainTab(px, py + 48);
            } else if (activeTab == 1) {
                buildAreaTab(px, py + 48);
            } else if (activeTab == 2) {
                buildFiltersTab(px, py + 48);
            } else {
                buildBindsTab(px, py + 48);
            }

            // Dolny pasek przycisków
            this.addDrawableChild(ButtonWidget.builder(Text.literal("Zapisz"), b -> {
                saveConfig();
                if (this.client != null && this.client.player != null) {
                    this.client.player.sendMessage(Text.literal("§a[DiamentBot] §fZapisano ustawienia!"), false);
                }
            }).dimensions(px + 10, py + PANEL_H - 26, 100, 19).build());

            this.addDrawableChild(ButtonWidget.builder(Text.literal("Zamknij"), b -> close())
                    .dimensions(px + PANEL_W - 110, py + PANEL_H - 26, 100, 19).build());
        }

        private void buildMainTab(int px, int y0) {
            int leftX = px + 10;
            int rightX = px + 182;

            // Wiersz 1: Start/Stop oraz Tryb (RUDY / TUNEL / TURBO)
            this.addDrawableChild(ButtonWidget.builder(
                    Text.literal(diamondRunning ? "§cZATRZYMAJ BOTA" : "§aURUCHOM BOTA"),
                    b -> {
                        if (this.client != null && this.client.player != null) {
                            if (diamondRunning) {
                                stopDiamondBot(this.client, getModeDisplay() + " ZATRZYMANY (GUI). Wykopano (potw.): " + minedBlocksCount);
                            } else {
                                startBot(this.client, this.client.player);
                            }
                        }
                        rebuildUi();
                    }).dimensions(leftX, y0, 164, 20).build());

            this.addDrawableChild(ButtonWidget.builder(
                    Text.literal("Tryb: §e" + botMode),
                    b -> {
                        cycleBotMode();
                        rebuildUi();
                    }).dimensions(rightX, y0, 164, 19).build());

            // Wiersz 2: Wymiary tunelu (Szer x Wys)
            int y2 = y0 + 21;
            addMiniStepper(leftX, y2, 164, "Tunel szer.: " + tunnelWidth,
                    () -> { tunnelWidth = Math.max(1, tunnelWidth - 1); saveConfig(); rebuildUi(); },
                    () -> { tunnelWidth = Math.min(5, tunnelWidth + 1); saveConfig(); rebuildUi(); });
            addMiniStepper(rightX, y2, 164, "Tunel wys.: " + tunnelHeight,
                    () -> { tunnelHeight = Math.max(2, tunnelHeight - 1); saveConfig(); rebuildUi(); },
                    () -> { tunnelHeight = Math.min(5, tunnelHeight + 1); saveConfig(); rebuildUi(); });

            // Wiersz 3: Tempo kopania oraz Przerwa
            int y3 = y2 + 21;
            addMiniStepper(leftX, y3, 164, "Tempo: " + String.format(Locale.US, "%.2f", mineSpeedFactor) + "x",
                    () -> { mineSpeedFactor = Math.max(0.30f, Math.round((mineSpeedFactor - 0.10f) * 100f) / 100f); saveConfig(); rebuildUi(); },
                    () -> { mineSpeedFactor = Math.min(2.00f, Math.round((mineSpeedFactor + 0.10f) * 100f) / 100f); saveConfig(); rebuildUi(); });
            addMiniStepper(rightX, y3, 164, "Przerwa: " + breakCooldownTicks + "t",
                    () -> { breakCooldownTicks = Math.max(0, breakCooldownTicks - 1); saveConfig(); rebuildUi(); },
                    () -> { breakCooldownTicks = Math.min(20, breakCooldownTicks + 1); saveConfig(); rebuildUi(); });

            // Wiersz 4: Turbo równolegle oraz Zasięg skanowania rud/bloków
            int y4 = y3 + 21;
            addMiniStepper(leftX, y4, 164, "Turbo naraz: " + turboParallel,
                    () -> { turboParallel = Math.max(1, turboParallel - 1); saveConfig(); rebuildUi(); },
                    () -> { turboParallel = Math.min(6, turboParallel + 1); saveConfig(); rebuildUi(); });
            addMiniStepper(rightX, y4, 164, "Zasięg: " + scanRadius + "m",
                    () -> { scanRadius = Math.max(4, scanRadius - 1); saveConfig(); rebuildUi(); },
                    () -> { scanRadius = Math.min(32, scanRadius + 1); saveConfig(); rebuildUi(); });

            // Wiersz 5: AutoLog ON/OFF oraz Dystans AutoLog
            int y5 = y4 + 21;
            this.addDrawableChild(ButtonWidget.builder(
                    Text.literal("AutoLog: " + (autoLogoutEnabled ? "§aWŁ." : "§cWYŁ.")),
                    b -> {
                        autoLogoutEnabled = !autoLogoutEnabled;
                        saveConfig();
                        rebuildUi();
                    }).dimensions(leftX, y5, 164, 19).build());
            addMiniStepper(rightX, y5, 164, "AutoLog: ≤" + (int) autoLogoutRadius + "m",
                    () -> { autoLogoutRadius = Math.max(3.0, autoLogoutRadius - 1.0); saveConfig(); rebuildUi(); },
                    () -> { autoLogoutRadius = Math.min(50.0, autoLogoutRadius + 1.0); saveConfig(); rebuildUi(); });

            // Wiersz 6: Stop przed lawą oraz Rudy w tunelu
            int y6 = y5 + 21;
            this.addDrawableChild(ButtonWidget.builder(
                    Text.literal("Stop lawa: " + (avoidLava ? "§aTAK" : "§cNIE")),
                    b -> {
                        avoidLava = !avoidLava;
                        saveConfig();
                        rebuildUi();
                    }).dimensions(leftX, y6, 164, 19).build());
            this.addDrawableChild(ButtonWidget.builder(
                    Text.literal("Rudy obok (tunel): " + (mineNearbyOres ? "§aTAK" : "§cNIE")),
                    b -> {
                        mineNearbyOres = !mineNearbyOres;
                        saveConfig();
                        rebuildUi();
                    }).dimensions(rightX, y6, 164, 19).build());

            // Wiersz 7: Ciągłe trzymanie LPM + szybkie przeskoki kamery
            int y7 = y6 + 21;
            this.addDrawableChild(ButtonWidget.builder(
                    Text.literal("Trzymaj LPM + szybka kamera: " + (holdAttackMode ? "§aTAK" : "§cNIE")),
                    b -> {
                        holdAttackMode = !holdAttackMode;
                        saveConfig();
                        rebuildUi();
                    }).dimensions(leftX, y7, 336, 19).build());
        }

        private void buildAreaTab(int px, int y0) {
            int x = px + 10;

            this.addDrawableChild(ButtonWidget.builder(
                    Text.literal("Ograniczenie obszaru: " + (areaEnabled ? "§aWŁ." : "§cWYŁ.")),
                    b -> {
                        areaEnabled = !areaEnabled;
                        saveConfig();
                        rebuildUi();
                    }).dimensions(x, y0, 210, 18).build());

            this.addDrawableChild(ButtonWidget.builder(Text.literal("Wyczyść"), b -> {
                areaPos1 = null;
                areaPos2 = null;
                areaEnabled = false;
                saveConfig();
                rebuildUi();
            }).dimensions(x + 216, y0, 120, 18).build());

            this.addDrawableChild(ButtonWidget.builder(Text.literal("Ustaw Pos1 tutaj"), b -> {
                if (this.client != null && this.client.player != null) {
                    setAreaCorner(this.client.player, true);
                }
                rebuildUi();
            }).dimensions(x, y0 + 21, 164, 18).build());

            this.addDrawableChild(ButtonWidget.builder(Text.literal("Ustaw Pos2 tutaj"), b -> {
                if (this.client != null && this.client.player != null) {
                    setAreaCorner(this.client.player, false);
                }
                rebuildUi();
            }).dimensions(x + 172, y0 + 21, 164, 18).build());

            // Szybkie obszary wokół gracza
            this.addDrawableChild(ButtonWidget.builder(Text.literal("Obszar 21×21 tutaj"), b -> {
                if (this.client != null && this.client.player != null) {
                    BlockPos p = this.client.player.getBlockPos();
                    areaPos1 = p.add(-10, -10, -10);
                    areaPos2 = p.add(10, 10, 10);
                    areaEnabled = true;
                    saveConfig();
                }
                rebuildUi();
            }).dimensions(x, y0 + 42, 164, 18).build());

            this.addDrawableChild(ButtonWidget.builder(Text.literal("Obszar 51×51 tutaj"), b -> {
                if (this.client != null && this.client.player != null) {
                    BlockPos p = this.client.player.getBlockPos();
                    areaPos1 = p.add(-25, -16, -25);
                    areaPos2 = p.add(25, 16, 25);
                    areaEnabled = true;
                    saveConfig();
                }
                rebuildUi();
            }).dimensions(x + 172, y0 + 42, 164, 18).build());

            this.addDrawableChild(ButtonWidget.builder(
                    Text.literal("Ignoruj wysokość Y (Box PvP): " + (areaIgnoreY ? "§aTAK (całe Y)" : "§cNIE")),
                    b -> {
                        areaIgnoreY = !areaIgnoreY;
                        saveConfig();
                        rebuildUi();
                    }).dimensions(x, y0 + 63, 336, 18).build());
        }

        private void addMiniStepper(int x, int y, int totalW, String label, Runnable onMinus, Runnable onPlus) {
            int btnW = 22;
            this.addDrawableChild(ButtonWidget.builder(Text.literal("-"), b -> onMinus.run())
                    .dimensions(x, y, btnW, 19).build());
            ButtonWidget mid = ButtonWidget.builder(Text.literal(label), b -> {})
                    .dimensions(x + btnW + 2, y, totalW - btnW * 2 - 4, 19).build();
            mid.active = false;
            this.addDrawableChild(mid);
            this.addDrawableChild(ButtonWidget.builder(Text.literal("+"), b -> onPlus.run())
                    .dimensions(x + totalW - btnW, y, btnW, 19).build());
        }

        private void buildFiltersTab(int px, int y0) {
            int x = px + 10;

            String filterTxt = switch (blockFilterMode) {
                case "ONLY" -> "§bTylko z listy";
                case "EXCLUDE" -> "§eOprócz listy";
                default -> "§aWszystkie bloki";
            };
            this.addDrawableChild(ButtonWidget.builder(Text.literal("Bloki: " + filterTxt), b -> {
                blockFilterMode = switch (blockFilterMode) {
                    case "ALL" -> "ONLY";
                    case "ONLY" -> "EXCLUDE";
                    default -> "ALL";
                };
                saveConfig();
                rebuildUi();
            }).dimensions(x, y0, 152, 18).build());

            this.addDrawableChild(ButtonWidget.builder(Text.literal("Kamienie"), b -> {
                String[] stones = {"stone", "deepslate", "cobblestone", "andesite", "diorite", "granite", "tuff"};
                for (String s : stones) {
                    if (!blockFilterList.contains(s)) blockFilterList.add(s);
                }
                if ("ALL".equals(blockFilterMode)) blockFilterMode = "ONLY";
                saveConfig();
                rebuildUi();
            }).dimensions(x + 158, y0, 66, 18).build());

            this.addDrawableChild(ButtonWidget.builder(Text.literal("Rudy*"), b -> {
                if (!blockFilterList.contains("*_ore")) blockFilterList.add("*_ore");
                if ("ALL".equals(blockFilterMode)) blockFilterMode = "ONLY";
                saveConfig();
                rebuildUi();
            }).dimensions(x + 228, y0, 50, 18).build());

            this.addDrawableChild(ButtonWidget.builder(Text.literal("Czyść"), b -> {
                blockFilterList.clear();
                blockPage = 0;
                saveConfig();
                rebuildUi();
            }).dimensions(x + 282, y0, 54, 18).build());

            blockField = new TextFieldWidget(this.textRenderer, x, y0 + 22, 260, 17, Text.literal("Blok"));
            blockField.setMaxLength(48);
            blockField.setText(pendingBlockText);
            this.addDrawableChild(blockField);

            this.addDrawableChild(ButtonWidget.builder(Text.literal("Dodaj"), b -> {
                String norm = normalizeBlockName(blockField.getText());
                if (!norm.isEmpty() && !blockFilterList.contains(norm)) {
                    blockFilterList.add(norm);
                    if ("ALL".equals(blockFilterMode)) blockFilterMode = "ONLY";
                    saveConfig();
                }
                pendingBlockText = "";
                blockField.setText("");
                rebuildUi();
            }).dimensions(x + 266, y0 + 21, 70, 19).build());

            renderPagedChips(x, y0 + 44, blockFilterList, blockPage, true);

            int ny = y0 + 78;
            nickField = new TextFieldWidget(this.textRenderer, x, ny + 14, 260, 17, Text.literal("Nick"));
            nickField.setMaxLength(16);
            nickField.setText(pendingNickText);
            this.addDrawableChild(nickField);

            this.addDrawableChild(ButtonWidget.builder(Text.literal("Dodaj"), b -> {
                String nick = nickField.getText().trim();
                if (!nick.isEmpty() && !containsIgnoreCase(logoutWhitelist, nick)) {
                    logoutWhitelist.add(nick);
                    saveConfig();
                }
                pendingNickText = "";
                nickField.setText("");
                rebuildUi();
            }).dimensions(x + 266, ny + 13, 70, 19).build());

            renderPagedChips(x, ny + 36, logoutWhitelist, nickPage, false);
        }

        private void renderPagedChips(int x, int y, List<String> items, int page, boolean isBlock) {
            int perPage = 3;
            int totalPages = Math.max(1, (items.size() + perPage - 1) / perPage);
            int curPage = MathHelper.clamp(page, 0, totalPages - 1);
            if (isBlock) blockPage = curPage;
            else nickPage = curPage;

            if (items.isEmpty()) {
                ButtonWidget empty = ButtonWidget.builder(
                        Text.literal(isBlock ? "§7(lista bloków pusta)" : "§7(brak ignorowanych nicków)"), b -> {})
                        .dimensions(x, y, 286, 17).build();
                empty.active = false;
                this.addDrawableChild(empty);
            } else {
                int start = curPage * perPage;
                int chipW = 92;
                for (int i = 0; i < perPage && start + i < items.size(); i++) {
                    final String val = items.get(start + i);
                    String shortVal = val.length() > 11 ? val.substring(0, 10) + ".." : val;
                    this.addDrawableChild(ButtonWidget.builder(Text.literal(shortVal + " §c×"), b -> {
                        if (isBlock) {
                            blockFilterList.remove(val);
                        } else {
                            logoutWhitelist.removeIf(s -> s.equalsIgnoreCase(val));
                        }
                        saveConfig();
                        rebuildUi();
                    }).dimensions(x + i * (chipW + 4), y, chipW, 17).build());
                }
            }

            ButtonWidget prev = ButtonWidget.builder(Text.literal("<"), b -> {
                if (isBlock) blockPage = Math.max(0, blockPage - 1);
                else nickPage = Math.max(0, nickPage - 1);
                rebuildUi();
            }).dimensions(x + 292, y, 20, 17).build();
            prev.active = curPage > 0;
            this.addDrawableChild(prev);

            ButtonWidget next = ButtonWidget.builder(Text.literal(">"), b -> {
                if (isBlock) blockPage = Math.min(totalPages - 1, blockPage + 1);
                else nickPage = Math.min(totalPages - 1, nickPage + 1);
                rebuildUi();
            }).dimensions(x + 316, y, 20, 17).build();
            next.active = curPage < totalPages - 1;
            this.addDrawableChild(next);
        }

        private void buildBindsTab(int px, int y0) {
            int x = px + 10;
            addBindRow(x, y0 + 18, 0, "Start / Stop kopania", GLFW.GLFW_KEY_H);
            addBindRow(x, y0 + 50, 1, "Otwórz GUI DiamentBot", GLFW.GLFW_KEY_O);
            addBindRow(x, y0 + 82, 2, "Zmień tryb (RUDY/TUNEL/TURBO)", GLFW.GLFW_KEY_M);

            this.addDrawableChild(ButtonWidget.builder(Text.literal("Przywróć domyślne (H / O / M)"), b -> {
                listeningBind = -1;
                diamondToggleKey.setBoundKey(InputUtil.Type.KEYSYM.createFromCode(GLFW.GLFW_KEY_H));
                openGuiKey.setBoundKey(InputUtil.Type.KEYSYM.createFromCode(GLFW.GLFW_KEY_O));
                toggleModeKey.setBoundKey(InputUtil.Type.KEYSYM.createFromCode(GLFW.GLFW_KEY_M));
                KeyBinding.updateKeysByCode();
                if (this.client != null && this.client.options != null) {
                    this.client.options.write();
                }
                rebuildUi();
            }).dimensions(x, y0 + 118, 336, 20).build());
        }

        private void addBindRow(int x, int y, int bindIdx, String label, int defaultGlfwKey) {
            KeyBinding binding = getBindingByIndex(bindIdx);
            String keyLabel = binding != null ? binding.getBoundKeyLocalizedText().getString() : "?";
            String btnText = (listeningBind == bindIdx)
                    ? "§e> Naciśnij klawisz <"
                    : "Bind: §b" + keyLabel;

            this.addDrawableChild(ButtonWidget.builder(Text.literal(btnText), b -> onBindButtonClicked(bindIdx))
                    .dimensions(x + 158, y, 128, 20).build());

            this.addDrawableChild(ButtonWidget.builder(Text.literal("Reset"), b -> {
                listeningBind = -1;
                if (binding != null) {
                    binding.setBoundKey(InputUtil.Type.KEYSYM.createFromCode(defaultGlfwKey));
                    KeyBinding.updateKeysByCode();
                    if (this.client != null && this.client.options != null) {
                        this.client.options.write();
                    }
                }
                rebuildUi();
            }).dimensions(x + 290, y, 46, 20).build());
        }

        private KeyBinding getBindingByIndex(int bindIdx) {
            return switch (bindIdx) {
                case 0 -> diamondToggleKey;
                case 1 -> openGuiKey;
                case 2 -> toggleModeKey;
                default -> null;
            };
        }

        private void onBindButtonClicked(int bindIdx) {
            listeningBind = (listeningBind == bindIdx) ? -1 : bindIdx;
            rebuildUi();
        }

        @Override
        public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
            if (listeningBind != -1) {
                if (keyCode == GLFW.GLFW_KEY_ESCAPE) {
                    listeningBind = -1;
                    rebuildUi();
                    return true;
                }
                KeyBinding target = getBindingByIndex(listeningBind);
                if (target != null) {
                    if (keyCode == GLFW.GLFW_KEY_DELETE || keyCode == GLFW.GLFW_KEY_BACKSPACE) {
                        target.setBoundKey(InputUtil.UNKNOWN_KEY);
                    } else {
                        target.setBoundKey(InputUtil.Type.KEYSYM.createFromCode(keyCode));
                    }
                    KeyBinding.updateKeysByCode();
                    if (this.client != null && this.client.options != null) {
                        this.client.options.write();
                    }
                }
                listeningBind = -1;
                rebuildUi();
                return true;
            }
            return super.keyPressed(keyCode, scanCode, modifiers);
        }

        private void drawPanelBg(DrawContext context) {
            int px = panelX();
            int py = panelY();
            context.fill(px, py, px + PANEL_W, py + PANEL_H, 0xDF101613);
            context.fill(px, py, px + PANEL_W, py + 2, 0xFF3E9B63);
            context.fill(px, py + PANEL_H - 1, px + PANEL_W, py + PANEL_H, 0xFF28382E);
        }

        @Override
        public void renderBackground(DrawContext context, int mouseX, int mouseY, float delta) {
            super.renderBackground(context, mouseX, mouseY, delta);
            drawPanelBg(context);
        }

        @Override
        public void render(DrawContext context, int mouseX, int mouseY, float delta) {
            super.render(context, mouseX, mouseY, delta);
            int px = panelX();
            int py = panelY();

            String status = diamondRunning ? "§a[WŁ.]" : "§c[WYŁ.]";
            context.drawCenteredTextWithShadow(this.textRenderer,
                    Text.literal("§lDiamentBot v" + MOD_VERSION + " §r— " + getModeDisplay() + " " + status),
                    px + PANEL_W / 2, py + 9, 0xFFFFFFFF);

            if (activeTab == 0) {
                context.drawCenteredTextWithShadow(this.textRenderer,
                        Text.literal("§7Wykopano (potwierdzone): §a" + minedBlocksCount
                                + " §7| LPM: " + (holdAttackMode ? "§aCIĄGŁY" : "§ePAKIET")),
                        px + PANEL_W / 2, py + 48 + 150, 0xFF9AA89F);
            } else if (activeTab == 1) {
                int y0 = py + 48;
                context.drawTextWithShadow(this.textRenderer,
                        Text.literal("§fPos1: §b" + (areaPos1 != null ? formatBlockPos(areaPos1) : "(nie ustawiono)")),
                        px + 12, y0 + 88, 0xFFEDF1EE);
                context.drawTextWithShadow(this.textRenderer,
                        Text.literal("§fPos2: §b" + (areaPos2 != null ? formatBlockPos(areaPos2) : "(nie ustawiono)")),
                        px + 12, y0 + 102, 0xFFEDF1EE);
                context.drawTextWithShadow(this.textRenderer,
                        Text.literal("§fRozmiar: §a" + getAreaSummary() + (hasValidArea() ? " §7(bot nie wyjdzie poza strefę)" : "")),
                        px + 12, y0 + 118, 0xFFCBD5CE);
                context.drawTextWithShadow(this.textRenderer,
                        Text.literal("§8Komendy: /dpos1, /dpos2, /diament area on|off|ignorey|clear"),
                        px + 12, y0 + 136, 0xFF9AA89F);
            } else if (activeTab == 2) {
                context.drawTextWithShadow(this.textRenderer,
                        Text.literal("§7AutoLog — ignorowane nicki graczy (" + logoutWhitelist.size() + "):"),
                        px + 10, py + 48 + 80, 0xFFCBD5CE);
                context.drawTextWithShadow(this.textRenderer,
                        Text.literal("§8Wpisz np. stone, deepslate, *_ore i kliknij Dodaj"),
                        px + 10, py + 48 + 136, 0xFF9AA89F);
            } else if (activeTab == 3) {
                int y0 = py + 48;
                context.drawTextWithShadow(this.textRenderer, Text.literal("Start / Stop kopania:"), px + 12, y0 + 24, 0xFFEDF1EE);
                context.drawTextWithShadow(this.textRenderer, Text.literal("Otwórz GUI DiamentBot:"), px + 12, y0 + 56, 0xFFEDF1EE);
                context.drawTextWithShadow(this.textRenderer, Text.literal("Zmień tryb kopania:"), px + 12, y0 + 88, 0xFFEDF1EE);
                context.drawCenteredTextWithShadow(this.textRenderer, Text.literal("§7" + "Kliknij [Bind] i naciśnij klawisz (ESC anuluje, DEL czyści)."), px + PANEL_W / 2, y0 + 144, 0xFF9AA89F);
            }
        }

        @Override
        public boolean shouldPause() {
            return false;
        }

        @Override
        public void close() {
            listeningBind = -1;
            saveConfig();
            if (this.client != null) {
                this.client.setScreen(this.parent);
            }
        }
    }
}
