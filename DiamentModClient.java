package pl.swierkbot;

import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.rendering.v1.HudRenderCallback;
import net.fabricmc.fabric.api.client.rendering.v1.WorldRenderEvents;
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
import net.minecraft.client.render.Camera;
import net.minecraft.client.render.RenderTickCounter;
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
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.RaycastContext;
import org.joml.Matrix4f;
import org.joml.Vector4f;
import org.lwjgl.glfw.GLFW;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * MineGUI (DiamentModClient) v2.1.0 — Nowoczesne GUI w Minecraft Java (1.21.8)
 * Podświetlanie wybranych bloków pod ziemią oraz graczy (na ziemi i pod ziemią) z wyborem kolorów
 * + automatyczne kopanie (normalna prędkość 1.0x), Obszar (Pos1/Pos2), Ochrona, Auto-Komenda i Statystyki.
 *
 * Domyślne klawisze (do zmiany w zakładce Staty lub Opcje -> Sterowanie):
 *   Otwórz GUI:     O
 *   Podświetlanie:  X (WŁ./WYŁ.)
 *   Start / Stop:   H
 *   Zmień tryb:     M (RUDY / TUNEL / KAMIEN)
 *
 * Komendy:
 *   /dgui                           — otwórz GUI (6 zakładek)
 *   /desp                           — przełącz podświetlanie bloków i graczy
 *   /dstart / /dstop                — uruchom / zatrzymaj kopanie
 *   /dmode                          — przełącz tryb (RUDY / TUNEL / KAMIEN)
 *   /dpos1 / /dpos2                 — zaznacz narożnik obszaru
 *   /diament area on|off|clear|ignorey|info
 *   /diament whitelist add|remove|list <nick>
 *   /diament info
 */
public class DiamentModClient implements ClientModInitializer {

    private static final String MOD_VERSION = "2.1.0";
    private static final int CONFIG_VERSION = 5;
    private static final double MINE_REACH = 4.35;
    private static final int TARGET_TIMEOUT_TICKS = 100;
    private static final int SKIP_COOLDOWN_TICKS = 600;
    private static final int SERVER_CONFIRM_TIMEOUT_TICKS = 22;
    private static final int MAX_ESP_BLOCKS = 180;
    private static final Path CONFIG_PATH = FabricLoader.getInstance().getConfigDir().resolve("diamentbot.properties");

    private static final int[] ESP_PALETTE = { 0x4ADE80, 0x22D3EE, 0x60A5FA, 0xFACC15, 0xFB923C, 0xF87171, 0xF472B6, 0xC084FC, 0xF1F5F9 };
    private static final String[] ESP_PALETTE_NAMES = { "Zielony", "Cyjan", "Niebieski", "Żółty", "Pomarańczowy", "Czerwony", "Różowy", "Fioletowy", "Biały" };

    // --- Konfiguracja zapisywana w config/diamentbot.properties ---
    private static String botMode = "TUNEL"; // "RUDY", "TUNEL", "KAMIEN"
    private static String cameraSpeed = "NORMAL"; // "SLOW", "NORMAL", "FAST"
    private static int tunnelWidth = 3;
    private static int tunnelHeight = 3;
    private static int scanRadius = 16;
    private static int breakCooldownTicks = 4;
    private static boolean mineNearbyOres = true;
    private static boolean showAreaParticles = true;
    private static boolean avoidLava = true;
    private static boolean autoSwapPickaxe = true;
    private static int minPickaxeDurability = 15;
    private static boolean autoLogoutOnLowPickaxe = true;
    private static boolean stopOnFullInventory = true;
    private static boolean autoLogoutEnabled = true;
    private static double autoLogoutRadius = 15.0;
    private static boolean autoCmdEnabled = false;
    private static String autoCmdText = "/sell all";
    private static int autoCmdIntervalSec = 60;
    private static boolean autoCmdOnFullInv = true;
    private static String blockFilterMode = "ALL"; // "ALL", "ONLY", "EXCLUDE"
    private static final List<String> blockFilterList = new ArrayList<>();
    private static final List<String> logoutWhitelist = new ArrayList<>();

    // --- Podświetlanie (ESP) ---
    private static boolean espBlocksEnabled = true;
    private static boolean espPlayersEnabled = true;
    private static boolean espBlocksOnlyUnderground = true;
    private static int espBlockRadius = 18;
    private static boolean espFillBoxes = true;
    private static boolean espPlayerLabels = true;
    private static int espBlockColor = 0x22D3EE;
    private static int espPlayerSurfaceColor = 0x4ADE80;
    private static int espPlayerUndergroundColor = 0xF87171;
    private static final List<String> espBlocksList = new ArrayList<>(Arrays.asList("diamond_ore", "deepslate_diamond_ore", "ancient_debris", "emerald_ore", "gold_ore", "chest", "spawner"));
    private static final List<BlockPos> espBlockTargets = new ArrayList<>();
    private static final int[] projBounds = new int[4];
    private static final Matrix4f lastWvpMatrix = new Matrix4f();
    private static Vec3d lastCamPos = Vec3d.ZERO;
    private static boolean hasRenderMatrices = false;

    // --- Obszar pracy (Pos1 / Pos2) ---
    private static boolean areaEnabled = false;
    private static boolean areaIgnoreY = true;
    private static BlockPos areaPos1 = null;
    private static BlockPos areaPos2 = null;

    private static KeyBinding diamondToggleKey;
    private static KeyBinding openGuiKey;
    private static KeyBinding toggleModeKey;
    private static KeyBinding espToggleKey;

    // --- Stan pracy i statystyki sesji ---
    private static boolean diamondRunning = false;
    private static boolean welcomed = false;
    private static int currentTick = 0;
    private static int sessionTicks = 0;
    private static int lastAutoCmdTick = 0;
    private static int minedBlocksCount = 0;
    private static int minedOresCount = 0;

    private static BlockPos tunnelOrigin = null;
    private static Direction tunnelDir = Direction.NORTH;
    private static Direction tunnelRight = Direction.EAST;
    private static int tunnelStep = 1;

    private static BlockPos activeTarget = null;
    private static Block activeTargetBlock = null;
    private static int targetAttemptTicks = 0;
    private static int aimHoldTicks = 0;
    private static int breakCooldown = 0;
    private static final Map<BlockPos, Integer> skippedCooldowns = new HashMap<>();
    private static final Map<BlockPos, Float> packetProgress = new HashMap<>();
    private static final Map<BlockPos, Integer> pendingVerifyBreaks = new HashMap<>();
    private static final Map<BlockPos, Block> pendingVerifyBlocks = new HashMap<>();
    private static final Map<BlockPos, Boolean> pendingVerifyWasOre = new HashMap<>();

    @Override
    public void onInitializeClient() {
        loadConfig();

        diamondToggleKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.diamentbot.toggle",
                InputUtil.Type.KEYSYM,
                GLFW.GLFW_KEY_H,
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
        espToggleKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.diamentbot.esp",
                InputUtil.Type.KEYSYM,
                GLFW.GLFW_KEY_X,
                "category.diamentbot"
        ));

        registerCommands();
        ClientTickEvents.START_CLIENT_TICK.register(this::onClientTick);
        WorldRenderEvents.LAST.register(context -> {
            if (context.camera() != null && context.positionMatrix() != null && context.projectionMatrix() != null) {
                lastCamPos = context.camera().getPos();
                lastWvpMatrix.set(context.projectionMatrix()).mul(context.positionMatrix());
                hasRenderMatrices = true;
            }
        });
        HudRenderCallback.EVENT.register((drawContext, tickCounter) -> renderEspOverlay(drawContext));
        System.out.println("[MineGUI v" + MOD_VERSION + "] Zaladowano! GUI: O | ESP: X | Start/Stop: H");
    }

    private static void loadConfig() {
        if (!Files.exists(CONFIG_PATH)) return;
        Properties props = new Properties();
        try (InputStream in = Files.newInputStream(CONFIG_PATH)) {
            props.load(in);
            int savedVer = parseInt(props.getProperty("configVersion"), 1);
            String m = props.getProperty("botMode", botMode).toUpperCase(Locale.ROOT);
            if ("RUDY".equals(m) || "TUNEL".equals(m) || "KAMIEN".equals(m)) {
                botMode = m;
            }
            String cs = props.getProperty("cameraSpeed", cameraSpeed).toUpperCase(Locale.ROOT);
            if ("SLOW".equals(cs) || "NORMAL".equals(cs) || "FAST".equals(cs)) {
                cameraSpeed = cs;
            }
            tunnelWidth = MathHelper.clamp(parseInt(props.getProperty("tunnelWidth"), tunnelWidth), 1, 5);
            tunnelHeight = MathHelper.clamp(parseInt(props.getProperty("tunnelHeight"), tunnelHeight), 2, 5);
            scanRadius = MathHelper.clamp(parseInt(props.getProperty("scanRadius"), scanRadius), 4, 32);
            breakCooldownTicks = MathHelper.clamp(parseInt(props.getProperty("breakCooldownTicks"), breakCooldownTicks), 0, 20);
            mineNearbyOres = Boolean.parseBoolean(props.getProperty("mineNearbyOres", String.valueOf(mineNearbyOres)));
            showAreaParticles = Boolean.parseBoolean(props.getProperty("showAreaParticles", String.valueOf(showAreaParticles)));
            avoidLava = Boolean.parseBoolean(props.getProperty("avoidLava", String.valueOf(avoidLava)));
            autoSwapPickaxe = Boolean.parseBoolean(props.getProperty("autoSwapPickaxe", String.valueOf(autoSwapPickaxe)));
            minPickaxeDurability = MathHelper.clamp(parseInt(props.getProperty("minPickaxeDurability"), minPickaxeDurability), 1, 60);
            autoLogoutOnLowPickaxe = Boolean.parseBoolean(props.getProperty("autoLogoutOnLowPickaxe", String.valueOf(autoLogoutOnLowPickaxe)));
            stopOnFullInventory = Boolean.parseBoolean(props.getProperty("stopOnFullInventory", String.valueOf(stopOnFullInventory)));
            autoLogoutEnabled = Boolean.parseBoolean(props.getProperty("autoLogoutEnabled", String.valueOf(autoLogoutEnabled)));
            autoLogoutRadius = MathHelper.clamp(parseDouble(props.getProperty("autoLogoutRadius"), autoLogoutRadius), 3.0, 50.0);
            autoCmdEnabled = Boolean.parseBoolean(props.getProperty("autoCmdEnabled", String.valueOf(autoCmdEnabled)));
            autoCmdText = props.getProperty("autoCmdText", autoCmdText).trim();
            autoCmdIntervalSec = MathHelper.clamp(parseInt(props.getProperty("autoCmdIntervalSec"), autoCmdIntervalSec), 15, 300);
            autoCmdOnFullInv = Boolean.parseBoolean(props.getProperty("autoCmdOnFullInv", String.valueOf(autoCmdOnFullInv)));
            areaEnabled = Boolean.parseBoolean(props.getProperty("areaEnabled", String.valueOf(areaEnabled)));
            areaIgnoreY = Boolean.parseBoolean(props.getProperty("areaIgnoreY", String.valueOf(areaIgnoreY)));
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

            // Podświetlanie (ESP)
            espBlocksEnabled = Boolean.parseBoolean(props.getProperty("espBlocksEnabled", String.valueOf(espBlocksEnabled)));
            espPlayersEnabled = Boolean.parseBoolean(props.getProperty("espPlayersEnabled", String.valueOf(espPlayersEnabled)));
            espBlocksOnlyUnderground = Boolean.parseBoolean(props.getProperty("espBlocksOnlyUnderground", String.valueOf(espBlocksOnlyUnderground)));
            espBlockRadius = MathHelper.clamp(parseInt(props.getProperty("espBlockRadius"), espBlockRadius), 8, 28);
            espFillBoxes = Boolean.parseBoolean(props.getProperty("espFillBoxes", String.valueOf(espFillBoxes)));
            espPlayerLabels = Boolean.parseBoolean(props.getProperty("espPlayerLabels", String.valueOf(espPlayerLabels)));
            espBlockColor = parseRgbHex(props.getProperty("espBlockColor"), espBlockColor);
            espPlayerSurfaceColor = parseRgbHex(props.getProperty("espPlayerSurfaceColor"), espPlayerSurfaceColor);
            espPlayerUndergroundColor = parseRgbHex(props.getProperty("espPlayerUndergroundColor"), espPlayerUndergroundColor);
            String rawEspBlocks = props.getProperty("espBlocksList", null);
            if (rawEspBlocks != null) {
                espBlocksList.clear();
                if (!rawEspBlocks.isBlank()) {
                    for (String s : rawEspBlocks.split(",")) {
                        String norm = normalizeBlockName(s);
                        if (!norm.isEmpty() && !espBlocksList.contains(norm)) {
                            espBlocksList.add(norm);
                        }
                    }
                }
            }

            if (savedVer < CONFIG_VERSION) {
                saveConfig();
            }
        } catch (IOException e) {
            System.out.println("[MineGUI] Blad odczytu config: " + e.getMessage());
        }
    }

    private static void saveConfig() {
        Properties props = new Properties();
        props.setProperty("configVersion", String.valueOf(CONFIG_VERSION));
        props.setProperty("botMode", botMode);
        props.setProperty("cameraSpeed", cameraSpeed);
        props.setProperty("tunnelWidth", String.valueOf(tunnelWidth));
        props.setProperty("tunnelHeight", String.valueOf(tunnelHeight));
        props.setProperty("scanRadius", String.valueOf(scanRadius));
        props.setProperty("breakCooldownTicks", String.valueOf(breakCooldownTicks));
        props.setProperty("mineNearbyOres", String.valueOf(mineNearbyOres));
        props.setProperty("showAreaParticles", String.valueOf(showAreaParticles));
        props.setProperty("avoidLava", String.valueOf(avoidLava));
        props.setProperty("autoSwapPickaxe", String.valueOf(autoSwapPickaxe));
        props.setProperty("minPickaxeDurability", String.valueOf(minPickaxeDurability));
        props.setProperty("autoLogoutOnLowPickaxe", String.valueOf(autoLogoutOnLowPickaxe));
        props.setProperty("stopOnFullInventory", String.valueOf(stopOnFullInventory));
        props.setProperty("autoLogoutEnabled", String.valueOf(autoLogoutEnabled));
        props.setProperty("autoLogoutRadius", String.format(Locale.US, "%.0f", autoLogoutRadius));
        props.setProperty("autoCmdEnabled", String.valueOf(autoCmdEnabled));
        props.setProperty("autoCmdText", autoCmdText);
        props.setProperty("autoCmdIntervalSec", String.valueOf(autoCmdIntervalSec));
        props.setProperty("autoCmdOnFullInv", String.valueOf(autoCmdOnFullInv));
        props.setProperty("areaEnabled", String.valueOf(areaEnabled));
        props.setProperty("areaIgnoreY", String.valueOf(areaIgnoreY));
        props.setProperty("areaPos1", areaPos1 != null ? formatBlockPos(areaPos1) : "");
        props.setProperty("areaPos2", areaPos2 != null ? formatBlockPos(areaPos2) : "");
        props.setProperty("blockFilterMode", blockFilterMode);
        props.setProperty("blockFilterList", String.join(",", blockFilterList));
        props.setProperty("logoutWhitelist", String.join(",", logoutWhitelist));
        props.setProperty("espBlocksEnabled", String.valueOf(espBlocksEnabled));
        props.setProperty("espPlayersEnabled", String.valueOf(espPlayersEnabled));
        props.setProperty("espBlocksOnlyUnderground", String.valueOf(espBlocksOnlyUnderground));
        props.setProperty("espBlockRadius", String.valueOf(espBlockRadius));
        props.setProperty("espFillBoxes", String.valueOf(espFillBoxes));
        props.setProperty("espPlayerLabels", String.valueOf(espPlayerLabels));
        props.setProperty("espBlockColor", String.format(Locale.ROOT, "%06X", espBlockColor & 0xFFFFFF));
        props.setProperty("espPlayerSurfaceColor", String.format(Locale.ROOT, "%06X", espPlayerSurfaceColor & 0xFFFFFF));
        props.setProperty("espPlayerUndergroundColor", String.format(Locale.ROOT, "%06X", espPlayerUndergroundColor & 0xFFFFFF));
        props.setProperty("espBlocksList", String.join(",", espBlocksList));
        try {
            Files.createDirectories(CONFIG_PATH.getParent());
            try (OutputStream out = Files.newOutputStream(CONFIG_PATH)) {
                props.store(out, "MineGUI v" + MOD_VERSION + " settings");
            }
        } catch (IOException e) {
            System.out.println("[MineGUI] Blad zapisu config: " + e.getMessage());
        }
    }

    private static int parseRgbHex(String raw, int fallback) {
        if (raw == null || raw.isBlank()) return fallback;
        String s = raw.trim();
        if (s.startsWith("#")) s = s.substring(1);
        try {
            return Integer.parseInt(s, 16) & 0xFFFFFF;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static String getColorName(int rgb) {
        int clean = rgb & 0xFFFFFF;
        for (int i = 0; i < ESP_PALETTE.length; i++) {
            if (ESP_PALETTE[i] == clean) return ESP_PALETTE_NAMES[i];
        }
        return String.format(Locale.ROOT, "#%06X", clean);
    }

    private static float getCameraStepDeg() {
        return switch (cameraSpeed) {
            case "SLOW" -> 18.0f;
            case "FAST" -> 75.0f;
            default -> 38.0f;
        };
    }

    private static String getCameraSpeedLabel() {
        return switch (cameraSpeed) {
            case "SLOW" -> "Wolna";
            case "FAST" -> "Szybka";
            default -> "Normalna";
        };
    }

    private static String getModeLabel() {
        return switch (botMode) {
            case "TUNEL" -> "TUNEL " + tunnelWidth + "x" + tunnelHeight;
            case "KAMIEN" -> "KAMIEN";
            default -> "RUDY";
        };
    }

    private static String formatDuration(int ticks) {
        int totalSec = Math.max(0, ticks / 20);
        int mins = totalSec / 60;
        int secs = totalSec % 60;
        return String.format(Locale.ROOT, "%02d:%02d", mins, secs);
    }

    private static int getBlocksPerHour() {
        if (sessionTicks < 40) return 0;
        double hours = sessionTicks / 72000.0;
        return (int) Math.round(minedBlocksCount / hours);
    }

    private static String formatBlockPos(BlockPos p) {
        return p.getX() + ", " + p.getY() + ", " + p.getZ();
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

    private void registerCommands() {
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> {
            dispatcher.register(ClientCommandManager.literal("dgui").executes(ctx -> openGuiNextTick()));
            dispatcher.register(ClientCommandManager.literal("desp").executes(ctx -> toggleEspAll(MinecraftClient.getInstance())));
            dispatcher.register(ClientCommandManager.literal("dstart").executes(ctx -> {
                MinecraftClient mc = MinecraftClient.getInstance();
                if (mc.player != null && !diamondRunning) startBot(mc, mc.player);
                return 1;
            }));
            dispatcher.register(ClientCommandManager.literal("dstop").executes(ctx -> {
                MinecraftClient mc = MinecraftClient.getInstance();
                if (diamondRunning) stopBot(mc, "Zatrzymano (/dstop). Wykopano: " + minedBlocksCount);
                return 1;
            }));
            dispatcher.register(ClientCommandManager.literal("dmode").executes(ctx -> toggleMode(MinecraftClient.getInstance())));
            dispatcher.register(ClientCommandManager.literal("dpos1").executes(ctx -> setAreaCorner(ctx.getSource().getPlayer(), true)));
            dispatcher.register(ClientCommandManager.literal("dpos2").executes(ctx -> setAreaCorner(ctx.getSource().getPlayer(), false)));

            dispatcher.register(ClientCommandManager.literal("diament")
                    .then(ClientCommandManager.literal("gui").executes(ctx -> openGuiNextTick()))
                    .then(ClientCommandManager.literal("start").executes(ctx -> {
                        MinecraftClient mc = MinecraftClient.getInstance();
                        if (mc.player != null && !diamondRunning) startBot(mc, mc.player);
                        return 1;
                    }))
                    .then(ClientCommandManager.literal("stop").executes(ctx -> {
                        MinecraftClient mc = MinecraftClient.getInstance();
                        if (diamondRunning) stopBot(mc, "Zatrzymano. Wykopano: " + minedBlocksCount);
                        return 1;
                    }))
                    .then(ClientCommandManager.literal("mode").executes(ctx -> toggleMode(MinecraftClient.getInstance())))
                    .then(ClientCommandManager.literal("pos1").executes(ctx -> setAreaCorner(ctx.getSource().getPlayer(), true)))
                    .then(ClientCommandManager.literal("pos2").executes(ctx -> setAreaCorner(ctx.getSource().getPlayer(), false)))
                    .then(ClientCommandManager.literal("area")
                            .then(ClientCommandManager.literal("on").executes(ctx -> {
                                areaEnabled = true; saveConfig();
                                ClientPlayerEntity p = ctx.getSource().getPlayer();
                                if (p != null) p.sendMessage(Text.literal("§a[MineGUI] §fObszar: §aWŁ. §7(" + getAreaSummary() + ")"), false);
                                return 1;
                            }))
                            .then(ClientCommandManager.literal("off").executes(ctx -> {
                                areaEnabled = false; saveConfig();
                                ClientPlayerEntity p = ctx.getSource().getPlayer();
                                if (p != null) p.sendMessage(Text.literal("§a[MineGUI] §fObszar: §cWYŁ."), false);
                                return 1;
                            }))
                            .then(ClientCommandManager.literal("clear").executes(ctx -> {
                                areaPos1 = null; areaPos2 = null; areaEnabled = false; saveConfig();
                                ClientPlayerEntity p = ctx.getSource().getPlayer();
                                if (p != null) p.sendMessage(Text.literal("§a[MineGUI] §fWyczyszczono obszar."), false);
                                return 1;
                            }))
                            .then(ClientCommandManager.literal("ignorey").executes(ctx -> {
                                areaIgnoreY = !areaIgnoreY; saveConfig();
                                ClientPlayerEntity p = ctx.getSource().getPlayer();
                                if (p != null) p.sendMessage(Text.literal("§a[MineGUI] §fIgnoruj Y: " + (areaIgnoreY ? "§aTAK" : "§cNIE")), false);
                                return 1;
                            }))
                            .then(ClientCommandManager.literal("info").executes(ctx -> {
                                ClientPlayerEntity p = ctx.getSource().getPlayer();
                                if (p != null) p.sendMessage(Text.literal("§a[MineGUI] §fObszar: " + (hasValidArea() ? "§aWŁ." : "§cWYŁ.")
                                        + " §7| " + getAreaSummary()), false);
                                return 1;
                            })))
                    .then(ClientCommandManager.literal("whitelist")
                            .then(ClientCommandManager.literal("add")
                                    .then(ClientCommandManager.argument("nick", StringArgumentType.word()).executes(ctx -> {
                                        String nick = StringArgumentType.getString(ctx, "nick").trim();
                                        if (!nick.isEmpty() && !containsIgnoreCase(logoutWhitelist, nick)) {
                                            logoutWhitelist.add(nick); saveConfig();
                                        }
                                        ClientPlayerEntity p = ctx.getSource().getPlayer();
                                        if (p != null) p.sendMessage(Text.literal("§a[MineGUI] §fDodano do whitelisty: §b" + nick), false);
                                        return 1;
                                    })))
                            .then(ClientCommandManager.literal("remove")
                                    .then(ClientCommandManager.argument("nick", StringArgumentType.word()).executes(ctx -> {
                                        String nick = StringArgumentType.getString(ctx, "nick").trim();
                                        logoutWhitelist.removeIf(s -> s.equalsIgnoreCase(nick)); saveConfig();
                                        ClientPlayerEntity p = ctx.getSource().getPlayer();
                                        if (p != null) p.sendMessage(Text.literal("§a[MineGUI] §fUsunięto: §e" + nick), false);
                                        return 1;
                                    })))
                            .then(ClientCommandManager.literal("list").executes(ctx -> {
                                ClientPlayerEntity p = ctx.getSource().getPlayer();
                                if (p != null) p.sendMessage(Text.literal("§a[MineGUI] §fWhitelist: "
                                        + (logoutWhitelist.isEmpty() ? "(pusta)" : String.join(", ", logoutWhitelist))), false);
                                return 1;
                            })))
                    .then(ClientCommandManager.literal("info").executes(ctx -> {
                        ClientPlayerEntity p = ctx.getSource().getPlayer();
                        if (p != null) {
                            p.sendMessage(Text.literal("§a[MineGUI v" + MOD_VERSION + "] §fTryb: §b" + getModeLabel()
                                    + " §7| Wykopano: §a" + minedBlocksCount
                                    + " §7| Rudy: §b" + minedOresCount
                                    + " §7| Tempo: §e" + getBlocksPerHour() + "/h"), false);
                        }
                        return 1;
                    })));
        });
    }

    private int openGuiNextTick() {
        MinecraftClient mc = MinecraftClient.getInstance();
        mc.execute(() -> mc.setScreen(new MineGuiScreen(null)));
        return 1;
    }

    private static int setAreaCorner(ClientPlayerEntity player, boolean first) {
        if (player == null) return 0;
        BlockPos pos = player.getBlockPos();
        if (first) areaPos1 = pos;
        else areaPos2 = pos;
        if (areaPos1 != null && areaPos2 != null) areaEnabled = true;
        saveConfig();
        player.sendMessage(Text.literal("§a[MineGUI] §f" + (first ? "Pos1" : "Pos2") + " = §b" + formatBlockPos(pos)
                + (hasValidArea() ? " §7(" + getAreaSummary() + ")" : "")), false);
        return 1;
    }

    private static void cycleMode() {
        botMode = switch (botMode) {
            case "RUDY" -> "TUNEL";
            case "TUNEL" -> "KAMIEN";
            default -> "RUDY";
        };
        activeTarget = null;
        activeTargetBlock = null;
        targetAttemptTicks = 0;
        aimHoldTicks = 0;
        saveConfig();
    }

    private int toggleMode(MinecraftClient mc) {
        cycleMode();
        sendActionBar(mc, "MineGUI · Tryb: " + getModeLabel());
        if (mc.player != null) {
            mc.player.sendMessage(Text.literal("§a[MineGUI] §fTryb: §b" + getModeLabel()), false);
        }
        return 1;
    }

    private static int toggleEspAll(MinecraftClient mc) {
        boolean next = !(espBlocksEnabled || espPlayersEnabled);
        espBlocksEnabled = next;
        espPlayersEnabled = next;
        if (!next) espBlockTargets.clear();
        saveConfig();
        String msg = "MineGUI · Podświetlanie: " + (next ? "§aWŁ." : "§cWYŁ.");
        sendActionBar(mc, msg);
        if (mc.player != null) {
            mc.player.sendMessage(Text.literal("§a[MineGUI] §fPodświetlanie (ESP): " + (next ? "§aWŁ." : "§cWYŁ.")), false);
        }
        return 1;
    }

    private void onClientTick(MinecraftClient client) {
        if (client.player == null || client.world == null || client.interactionManager == null) {
            welcomed = false;
            espBlockTargets.clear();
            return;
        }
        currentTick++;

        if (!welcomed) {
            welcomed = true;
            String tKey = diamondToggleKey.getBoundKeyLocalizedText().getString();
            String gKey = openGuiKey.getBoundKeyLocalizedText().getString();
            String eKey = espToggleKey.getBoundKeyLocalizedText().getString();
            client.player.sendMessage(Text.literal("§a[MineGUI v" + MOD_VERSION + "] §fGUI: §b" + gKey
                    + " §7(/dgui) §f| ESP: §b" + eKey + " §f| Kopanie: §b" + tKey), false);
        }

        if (showAreaParticles && hasValidArea() && currentTick % 12 == 0) {
            spawnAreaOutlineParticles(client.world, client.player);
        }

        if (espBlocksEnabled && !espBlocksList.isEmpty()) {
            if (currentTick % 10 == 0) {
                scanEspBlocks(client.world, client.player);
            }
        } else if (!espBlockTargets.isEmpty()) {
            espBlockTargets.clear();
        }

        while (openGuiKey.wasPressed()) {
            client.setScreen(new MineGuiScreen(client.currentScreen));
        }

        while (toggleModeKey.wasPressed()) {
            toggleMode(client);
        }

        while (espToggleKey.wasPressed()) {
            toggleEspAll(client);
        }

        while (diamondToggleKey.wasPressed()) {
            if (!diamondRunning) {
                startBot(client, client.player);
            } else {
                stopBot(client, "Zatrzymano. Wykopano: " + minedBlocksCount + " (" + getBlocksPerHour() + "/h)");
            }
        }

        if (currentTick % 20 == 0 && !skippedCooldowns.isEmpty()) {
            skippedCooldowns.entrySet().removeIf(e -> currentTick >= e.getValue());
        }
        verifyPendingBreaks(client.world, client.player);

        if (!diamondRunning) return;

        sessionTicks++;
        tickBot(client, client.player, client.world);
    }

    private static void startBot(MinecraftClient client, ClientPlayerEntity player) {
        tunnelOrigin = player.getBlockPos();
        tunnelDir = player.getHorizontalFacing();
        tunnelRight = tunnelDir.rotateYClockwise();
        tunnelStep = 1;
        lastAutoCmdTick = currentTick;
        activeTarget = null;
        activeTargetBlock = null;
        targetAttemptTicks = 0;
        aimHoldTicks = 0;
        breakCooldown = 0;
        skippedCooldowns.clear();
        packetProgress.clear();
        pendingVerifyBreaks.clear();
        pendingVerifyBlocks.clear();
        pendingVerifyWasOre.clear();
        diamondRunning = true;

        String info = "START: " + getModeLabel() + (hasValidArea() ? " | Strefa " + getAreaSummary() : "");
        player.sendMessage(Text.literal("§a[MineGUI v" + MOD_VERSION + "] §f" + info), false);
        sendActionBar(client, info);
    }

    private static void stopBot(MinecraftClient client, String message) {
        abortActiveBreak(client, client.world, client.player);
        skippedCooldowns.clear();
        pendingVerifyBreaks.clear();
        pendingVerifyBlocks.clear();
        pendingVerifyWasOre.clear();
        breakCooldown = 0;
        diamondRunning = false;
        if (client.interactionManager != null) {
            client.interactionManager.cancelBlockBreaking();
        }
        client.options.attackKey.setPressed(false);
        resetMovementKeys(client);
        if (client.player != null) {
            client.player.sendMessage(Text.literal("§e[MineGUI] §f" + message), false);
        }
        sendActionBar(client, message);
    }

    private static void abortActiveBreak(MinecraftClient client, ClientWorld world, ClientPlayerEntity player) {
        if (client.getNetworkHandler() != null && player != null && !packetProgress.isEmpty()) {
            for (BlockPos p : packetProgress.keySet()) {
                client.getNetworkHandler().sendPacket(new PlayerActionC2SPacket(
                        PlayerActionC2SPacket.Action.ABORT_DESTROY_BLOCK, p, getBestHitFace(world, player, p)));
            }
        }
        packetProgress.clear();
        activeTarget = null;
        activeTargetBlock = null;
        targetAttemptTicks = 0;
        aimHoldTicks = 0;
    }

    private static void resetStats() {
        minedBlocksCount = 0;
        minedOresCount = 0;
        sessionTicks = 0;
    }

    private static void runUserCommand(MinecraftClient client, String raw) {
        if (client.getNetworkHandler() == null || raw == null) return;
        String cmd = raw.trim();
        if (cmd.startsWith("/")) cmd = cmd.substring(1).trim();
        if (cmd.isEmpty()) return;
        client.getNetworkHandler().sendChatCommand(cmd);
    }

    private void tickBot(MinecraftClient client, ClientPlayerEntity player, ClientWorld world) {
        // AutoLog przed innymi graczami
        if (autoLogoutEnabled && checkPlayerAutoLogout(client, player, world)) {
            return;
        }

        // Ochrona pełnego ekwipunku
        if (stopOnFullInventory && !hasInventorySpace(player)) {
            if (autoCmdEnabled && autoCmdOnFullInv && !autoCmdText.isBlank()) {
                runUserCommand(client, autoCmdText);
                stopBot(client, "Pełne EQ — wykonano /" + cleanCmd(autoCmdText) + " i zatrzymano.");
            } else {
                stopBot(client, "Pełne EQ — zatrzymano kopanie.");
            }
            return;
        }

        // Cykliczna Auto-Komenda (np. /sell all co 60s)
        if (autoCmdEnabled && !autoCmdText.isBlank() && currentTick - lastAutoCmdTick >= autoCmdIntervalSec * 20) {
            lastAutoCmdTick = currentTick;
            runUserCommand(client, autoCmdText);
            sendActionBar(client, "Auto-Komenda: /" + cleanCmd(autoCmdText));
        }

        // Auto-zmiana i ochrona kilofa
        int pickStatus = ensurePickaxe(client);
        if (pickStatus == 0) {
            String reason = "Niska wytrzymałość kilofa (<= " + minPickaxeDurability + " użyć).";
            stopBot(client, reason);
            if (autoLogoutOnLowPickaxe && client.getNetworkHandler() != null && client.getNetworkHandler().getConnection() != null) {
                client.getNetworkHandler().getConnection().disconnect(Text.literal(reason));
            }
            return;
        }
        if (pickStatus == 2) {
            client.options.attackKey.setPressed(false);
            resetMovementKeys(client);
            return;
        }

        // Trzymanie się wyznaczonej strefy Pos1-Pos2
        if (hasValidArea() && !isPlayerInsideArea(player.getPos())) {
            abortActiveBreak(client, world, player);
            walkStraightTo(client, player, getAreaCenter(), false);
            if (player.age % 8 == 0) {
                sendActionBar(client, "Wracam do strefy " + getAreaSummary());
            }
            return;
        }

        if (breakCooldown > 0) {
            breakCooldown--;
            resetMovementKeys(client);
            return;
        }

        if ("TUNEL".equals(botMode)) {
            tickTunnel(client, player, world);
        } else if ("KAMIEN".equals(botMode)) {
            tickStoneClear(client, player, world);
        } else {
            tickOreHunter(client, player, world);
        }
    }

    private static String cleanCmd(String raw) {
        String c = raw == null ? "" : raw.trim();
        return c.startsWith("/") ? c.substring(1).trim() : c;
    }

    private boolean checkPlayerAutoLogout(MinecraftClient client, ClientPlayerEntity player, ClientWorld world) {
        for (AbstractClientPlayerEntity other : world.getPlayers()) {
            if (other == player || other.isSpectator()) continue;
            String otherName = other.getName().getString();
            if (containsIgnoreCase(logoutWhitelist, otherName)) continue;
            double dist = player.distanceTo(other);
            if (dist <= autoLogoutRadius) {
                String reason = "AutoLog: gracz " + otherName + " (" + String.format(Locale.US, "%.1f", dist) + "m)";
                stopBot(client, reason);
                if (client.getNetworkHandler() != null && client.getNetworkHandler().getConnection() != null) {
                    client.getNetworkHandler().getConnection().disconnect(Text.literal(reason));
                }
                return true;
            }
        }
        return false;
    }

    private void tickOreHunter(MinecraftClient client, ClientPlayerEntity player, ClientWorld world) {
        if (hasActiveBreak(world, player)) {
            mineBlockStandard(client, player, world, activeTarget, "RUDY");
            return;
        }

        BlockPos reachableOre = findNearestOre(world, player, MINE_REACH);
        if (reachableOre != null) {
            if (avoidLava && isTouchingLava(world, reachableOre)) {
                skipBlockTemporarily(reachableOre);
                return;
            }
            mineBlockStandard(client, player, world, reachableOre, "RUDY");
            return;
        }

        BlockPos nearbyOre = findNearestOre(world, player, scanRadius);
        if (nearbyOre == null) {
            resetMovementKeys(client);
            if (player.age % 12 == 0) {
                sendActionBar(client, "RUDY · brak w zasięgu " + scanRadius + "m · " + minedBlocksCount + " (" + getBlocksPerHour() + "/h)");
            }
            return;
        }
        if (avoidLava && isTouchingLava(world, nearbyOre)) {
            skipBlockTemporarily(nearbyOre);
            return;
        }

        BlockPos blocker = findPathBlockerToward(world, player, nearbyOre);
        if (blocker != null && isPosInsideArea(blocker)) {
            if (avoidLava && isTouchingLava(world, blocker)) {
                skipBlockTemporarily(nearbyOre);
                return;
            }
            mineBlockStandard(client, player, world, blocker, "Przekop");
            return;
        }

        Vec3d goal = Vec3d.ofCenter(nearbyOre);
        boolean jump = nearbyOre.getY() > player.getBlockY() && Math.hypot(goal.x - player.getX(), goal.z - player.getZ()) > 0.85;
        walkStraightTo(client, player, goal, jump);
        if (player.age % 8 == 0) {
            sendActionBar(client, String.format(Locale.US, "Idę do rudy (%.1fm) · %d (%d/h)",
                    player.getEyePos().distanceTo(goal), minedBlocksCount, getBlocksPerHour()));
        }
    }

    private void tickStoneClear(MinecraftClient client, ClientPlayerEntity player, ClientWorld world) {
        if (hasActiveBreak(world, player)) {
            mineBlockStandard(client, player, world, activeTarget, "KAMIEN");
            return;
        }

        BlockPos target = findNearestBreakableBlock(world, player, MINE_REACH);
        if (target == null) {
            target = findNearestBreakableBlock(world, player, scanRadius);
        }
        if (target == null) {
            resetMovementKeys(client);
            if (player.age % 12 == 0) {
                sendActionBar(client, "KAMIEN · brak bloków · " + minedBlocksCount + " (" + getBlocksPerHour() + "/h)");
            }
            return;
        }
        if (avoidLava && isTouchingLava(world, target)) {
            skipBlockTemporarily(target);
            return;
        }
        mineBlockStandard(client, player, world, target, "KAMIEN");
    }

    private void tickTunnel(MinecraftClient client, ClientPlayerEntity player, ClientWorld world) {
        if (hasActiveBreak(world, player)) {
            mineBlockStandard(client, player, world, activeTarget, "TUNEL");
            return;
        }

        if (mineNearbyOres) {
            BlockPos sideOre = findNearestOre(world, player, MINE_REACH);
            if (sideOre != null && hasExposedFace(world, sideOre) && isPosInsideArea(sideOre) && !(avoidLava && isTouchingLava(world, sideOre))) {
                mineBlockStandard(client, player, world, sideOre, "Ruda obok");
                return;
            }
        }

        if (avoidLava && hasLavaAhead(world, tunnelStep)) {
            stopBot(client, "Wykryto lawę przed tunelem — zatrzymano.");
            return;
        }

        List<BlockPos> slice = getSliceBlocksToBreak(world, tunnelStep);
        if (slice.isEmpty()) {
            abortActiveBreak(client, world, player);
            Vec3d floorCenter = getSliceFloorCenter(tunnelStep);
            if (hasValidArea() && !isPlayerInsideArea(floorCenter)) {
                stopBot(client, "Osiągnięto krawędź strefy. Wykopano: " + minedBlocksCount);
                return;
            }
            if (getAlongProgress(player.getPos()) < tunnelStep - 0.15) {
                walkStraightTo(client, player, floorCenter, false);
                return;
            }
            resetMovementKeys(client);
            tunnelStep++;
            return;
        }

        BlockPos next = null;
        for (BlockPos p : slice) {
            if (!pendingVerifyBreaks.containsKey(p)) {
                next = p;
                break;
            }
        }
        if (next == null) {
            resetMovementKeys(client);
            return;
        }
        mineBlockStandard(client, player, world, next, "TUNEL " + tunnelWidth + "x" + tunnelHeight);
    }

    private static boolean hasActiveBreak(ClientWorld world, ClientPlayerEntity player) {
        return activeTarget != null
                && packetProgress.containsKey(activeTarget)
                && !pendingVerifyBreaks.containsKey(activeTarget)
                && isTunnelBreakable(world, activeTarget)
                && !isBlockSkipped(activeTarget)
                && isPosInsideArea(activeTarget)
                && player.getEyePos().distanceTo(Vec3d.ofCenter(activeTarget)) <= MINE_REACH + 0.35;
    }

    private void mineBlockStandard(MinecraftClient client, ClientPlayerEntity player, ClientWorld world, BlockPos target, String label) {
        if (client.getNetworkHandler() == null) return;
        client.options.attackKey.setPressed(false);

        if (isBlockSkipped(target) || pendingVerifyBreaks.containsKey(target)) return;

        BlockState state = world.getBlockState(target);
        if (!isTunnelBreakable(world, target) || state.calcBlockBreakingDelta(player, world, target) <= 0.0f) {
            skipBlockTemporarily(target);
            abortActiveBreak(client, world, player);
            return;
        }

        Vec3d targetCenter = Vec3d.ofCenter(target);
        if (player.getEyePos().distanceTo(targetCenter) > MINE_REACH + 0.2) {
            abortActiveBreak(client, world, player);
            smoothLookAt(player, targetCenter, getCameraStepDeg());
            walkStraightTo(client, player, targetCenter, target.getY() > player.getBlockY());
            return;
        }

        resetMovementKeys(client);

        BlockHitResult exactHit = findVisibleHit(world, player, target);
        BlockPos minePos = target;
        Direction mineFace = getBestHitFace(world, player, target);
        Vec3d aimPoint = Vec3d.ofCenter(target).add(mineFace.getOffsetX() * 0.45, mineFace.getOffsetY() * 0.45, mineFace.getOffsetZ() * 0.45);
        if (exactHit != null && exactHit.getType() == HitResult.Type.BLOCK) {
            BlockPos hitPos = exactHit.getBlockPos();
            if (hitPos.equals(target) || (isTunnelBreakable(world, hitPos)
                    && !isBlockSkipped(hitPos)
                    && !pendingVerifyBreaks.containsKey(hitPos)
                    && isPosInsideArea(hitPos)
                    && player.getEyePos().distanceTo(exactHit.getPos()) <= MINE_REACH + 0.2
                    && !(avoidLava && isTouchingLava(world, hitPos)))) {
                minePos = hitPos;
                mineFace = exactHit.getSide();
                aimPoint = exactHit.getPos();
            }
        }

        if (activeTarget != null && (!activeTarget.equals(minePos)
                || (activeTargetBlock != null && world.getBlockState(activeTarget).getBlock() != activeTargetBlock))) {
            abortActiveBreak(client, world, player);
        }

        BlockState mineState = world.getBlockState(minePos);
        if (!isTunnelBreakable(world, minePos) || mineState.calcBlockBreakingDelta(player, world, minePos) <= 0.0f) {
            skipBlockTemporarily(minePos);
            abortActiveBreak(client, world, player);
            return;
        }

        if (!minePos.equals(activeTarget)) {
            activeTarget = minePos;
            activeTargetBlock = mineState.getBlock();
            targetAttemptTicks = 0;
            aimHoldTicks = 0;
        }

        targetAttemptTicks++;
        if (targetAttemptTicks >= TARGET_TIMEOUT_TICKS) {
            abortActiveBreak(client, world, player);
            skipBlockTemporarily(minePos);
            sendActionBar(client, "Pominięto blok po 5s.");
            return;
        }

        smoothLookAt(player, aimPoint, getCameraStepDeg());

        if (!packetProgress.containsKey(minePos)) {
            if (!isAimedAt(player, aimPoint, 22.0f)) {
                aimHoldTicks = 0;
                return;
            }
            if (aimHoldTicks < 1) {
                aimHoldTicks++;
                return;
            }
            client.getNetworkHandler().sendPacket(new PlayerActionC2SPacket(
                    PlayerActionC2SPacket.Action.START_DESTROY_BLOCK, minePos, mineFace));
            packetProgress.put(minePos, 0.0f);
            aimHoldTicks = 0;
            player.swingHand(Hand.MAIN_HAND);

            float instantDelta = Math.max(0.0f, mineState.calcBlockBreakingDelta(player, world, minePos));
            if (instantDelta >= 1.0f) {
                markPendingVerify(minePos, mineState);
                packetProgress.remove(minePos);
                activeTarget = null;
                activeTargetBlock = null;
                targetAttemptTicks = 0;
                breakCooldown = breakCooldownTicks;
            }
            return;
        }

        if (player.age % 3 == 0) {
            player.swingHand(Hand.MAIN_HAND);
        }

        // Standardowa prędkość vanilla (1.0x)
        float delta = Math.max(0.0f, mineState.calcBlockBreakingDelta(player, world, minePos));
        float nextProg = packetProgress.getOrDefault(minePos, 0.0f) + delta;

        if (nextProg >= 1.0f) {
            client.getNetworkHandler().sendPacket(new PlayerActionC2SPacket(
                    PlayerActionC2SPacket.Action.STOP_DESTROY_BLOCK, minePos, mineFace));
            markPendingVerify(minePos, mineState);
            packetProgress.remove(minePos);
            activeTarget = null;
            activeTargetBlock = null;
            targetAttemptTicks = 0;
            aimHoldTicks = 0;
            breakCooldown = breakCooldownTicks;
        } else {
            packetProgress.put(minePos, nextProg);
        }

        if (player.age % 6 == 0) {
            int pct = Math.min(100, Math.round(nextProg * 100.0f));
            sendActionBar(client, label + " " + pct + "% · Wykopano: " + minedBlocksCount + " · " + getBlocksPerHour() + "/h");
        }
    }

    private static void markPendingVerify(BlockPos pos, BlockState state) {
        pendingVerifyBreaks.put(pos, currentTick);
        pendingVerifyBlocks.put(pos, state.getBlock());
        pendingVerifyWasOre.put(pos, isOreBlock(state));
    }

    private static void verifyPendingBreaks(ClientWorld world, ClientPlayerEntity player) {
        if (pendingVerifyBreaks.isEmpty()) return;
        Iterator<Map.Entry<BlockPos, Integer>> it = pendingVerifyBreaks.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<BlockPos, Integer> entry = it.next();
            BlockPos pos = entry.getKey();
            int sentAt = entry.getValue();
            Block orig = pendingVerifyBlocks.get(pos);
            Block cur = world.getBlockState(pos).getBlock();
            boolean changedType = orig != null && cur != orig;
            if (!isTunnelBreakable(world, pos) || changedType) {
                minedBlocksCount++;
                if (Boolean.TRUE.equals(pendingVerifyWasOre.get(pos))) {
                    minedOresCount++;
                }
                pendingVerifyBlocks.remove(pos);
                pendingVerifyWasOre.remove(pos);
                it.remove();
            } else if (currentTick - sentAt >= SERVER_CONFIRM_TIMEOUT_TICKS) {
                skipBlockTemporarily(pos);
                pendingVerifyBlocks.remove(pos);
                pendingVerifyWasOre.remove(pos);
                it.remove();
            }
        }
    }

    private static void skipBlockTemporarily(BlockPos pos) {
        if (pos != null) skippedCooldowns.put(pos, currentTick + SKIP_COOLDOWN_TICKS);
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
        BlockHitResult fallback = null;
        for (Vec3d pt : probes) {
            if (eyes.distanceTo(pt) > MINE_REACH + 0.35) continue;
            BlockHitResult hit = world.raycast(new RaycastContext(
                    eyes, pt, RaycastContext.ShapeType.COLLIDER, RaycastContext.FluidHandling.NONE, player));
            if (hit.getType() == HitResult.Type.BLOCK) {
                if (hit.getBlockPos().equals(target)) return hit;
                if (fallback == null) fallback = hit;
            }
        }
        return fallback;
    }

    private BlockPos findNearestOre(ClientWorld world, ClientPlayerEntity player, double maxRange) {
        Vec3d eyes = player.getEyePos();
        int px = player.getBlockX(), py = player.getBlockY(), pz = player.getBlockZ();
        int r = (int) Math.ceil(maxRange);
        int ry = Math.min(r, 12);
        double maxRangeSq = maxRange * maxRange;
        BlockPos bestExposed = null, bestAny = null;
        double bestExposedSq = Double.MAX_VALUE, bestAnySq = Double.MAX_VALUE;

        for (int dx = -r; dx <= r; dx++) {
            for (int dy = -ry; dy <= ry; dy++) {
                for (int dz = -r; dz <= r; dz++) {
                    BlockPos pos = new BlockPos(px + dx, py + dy, pz + dz);
                    if (isBlockSkipped(pos) || pendingVerifyBreaks.containsKey(pos) || !isPosInsideArea(pos)) continue;
                    double dSq = eyes.squaredDistanceTo(Vec3d.ofCenter(pos));
                    if (dSq > maxRangeSq) continue;
                    BlockState state = world.getBlockState(pos);
                    if (!isTunnelBreakable(world, pos) || !isOreBlock(state)) continue;
                    if ("EXCLUDE".equals(blockFilterMode) && !matchesBlockFilter(state)) continue;
                    if (hasExposedFace(world, pos)) {
                        if (dSq < bestExposedSq) { bestExposedSq = dSq; bestExposed = pos; }
                    } else if (dSq < bestAnySq) {
                        bestAnySq = dSq; bestAny = pos;
                    }
                }
            }
        }
        return bestExposed != null ? bestExposed : bestAny;
    }

    private BlockPos findNearestBreakableBlock(ClientWorld world, ClientPlayerEntity player, double maxRange) {
        Vec3d eyes = player.getEyePos();
        int px = player.getBlockX(), py = player.getBlockY(), pz = player.getBlockZ();
        int r = Math.min((int) Math.ceil(maxRange), 16);
        int ry = Math.min(r, 6);
        double maxRangeSq = maxRange * maxRange;
        BlockPos bestExposed = null, bestAny = null;
        double bestExposedSq = Double.MAX_VALUE, bestAnySq = Double.MAX_VALUE;

        for (int dx = -r; dx <= r; dx++) {
            for (int dy = -1; dy <= ry; dy++) {
                for (int dz = -r; dz <= r; dz++) {
                    if (dx == 0 && dz == 0 && dy < 0) continue;
                    BlockPos pos = new BlockPos(px + dx, py + dy, pz + dz);
                    if (isBlockSkipped(pos) || pendingVerifyBreaks.containsKey(pos) || !isPosInsideArea(pos)) continue;
                    double dSq = eyes.squaredDistanceTo(Vec3d.ofCenter(pos));
                    if (dSq > maxRangeSq) continue;
                    BlockState state = world.getBlockState(pos);
                    if (!isTunnelBreakable(world, pos) || !matchesBlockFilter(state)) continue;
                    if (avoidLava && isTouchingLava(world, pos)) continue;
                    if (hasExposedFace(world, pos)) {
                        if (dSq < bestExposedSq) { bestExposedSq = dSq; bestExposed = pos; }
                    } else if (dSq < bestAnySq) {
                        bestAnySq = dSq; bestAny = pos;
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

    private static List<BlockPos> getSliceBlocksToBreak(ClientWorld world, int step) {
        List<BlockPos> list = new ArrayList<>(tunnelWidth * tunnelHeight);
        int fx = tunnelDir.getOffsetX(), fz = tunnelDir.getOffsetZ();
        int rx = tunnelRight.getOffsetX(), rz = tunnelRight.getOffsetZ();
        int[] dyOrder = getDyOrder(tunnelHeight);
        int[] sideOrder = getSideOrder(tunnelWidth);
        for (int dy : dyOrder) {
            for (int side : sideOrder) {
                BlockPos p = new BlockPos(tunnelOrigin.getX() + fx * step + rx * side, tunnelOrigin.getY() + dy, tunnelOrigin.getZ() + fz * step + rz * side);
                if (isBlockSkipped(p) || !isPosInsideArea(p)) continue;
                if (isTunnelBreakable(world, p) && matchesBlockFilter(world.getBlockState(p))) {
                    list.add(p);
                }
            }
        }
        return list;
    }

    private static int[] getDyOrder(int height) {
        int[] res = new int[height];
        int idx = 0;
        if (height >= 2) res[idx++] = 1;
        if (height >= 1) res[idx++] = 0;
        for (int dy = 2; dy < height; dy++) res[idx++] = dy;
        return res;
    }

    private static int[] getSideOrder(int width) {
        int[] res = new int[width];
        int idx = 0;
        res[idx++] = 0;
        for (int off = 1; idx < width; off++) {
            if (idx < width) res[idx++] = -off;
            if (idx < width) res[idx++] = off;
        }
        return res;
    }

    private boolean hasLavaAhead(ClientWorld world, int step) {
        int fx = tunnelDir.getOffsetX(), fz = tunnelDir.getOffsetZ();
        int rx = tunnelRight.getOffsetX(), rz = tunnelRight.getOffsetZ();
        for (int dy = 0; dy < tunnelHeight; dy++) {
            for (int side : getSideOrder(tunnelWidth)) {
                BlockPos p = new BlockPos(tunnelOrigin.getX() + fx * step + rx * side, tunnelOrigin.getY() + dy, tunnelOrigin.getZ() + fz * step + rz * side);
                if (world.getBlockState(p).isOf(Blocks.LAVA)) return true;
            }
        }
        return world.getBlockState(new BlockPos(tunnelOrigin.getX() + fx * step, tunnelOrigin.getY() - 1, tunnelOrigin.getZ() + fz * step)).isOf(Blocks.LAVA);
    }

    private static boolean hasExposedFace(ClientWorld world, BlockPos pos) {
        for (Direction d : Direction.values()) {
            BlockPos n = pos.offset(d);
            BlockState ns = world.getBlockState(n);
            if (ns.isAir() || ns.isReplaceable() || !ns.isOpaqueFullCube()) return true;
        }
        return false;
    }

    private static boolean isOreBlock(BlockState state) {
        String path = Registries.BLOCK.getId(state.getBlock()).getPath().toLowerCase(Locale.ROOT);
        if (path.contains("_ore")) return true;
        return path.equals("ancient_debris") || path.equals("gilded_blackstone")
                || path.equals("raw_iron_block") || path.equals("raw_copper_block") || path.equals("raw_gold_block")
                || path.equals("diamond_block") || path.equals("gold_block") || path.equals("iron_block")
                || path.equals("emerald_block") || path.equals("coal_block") || path.equals("redstone_block")
                || path.equals("lapis_block") || path.equals("copper_block") || path.equals("netherite_block")
                || path.equals("amethyst_block");
    }

    private static boolean isTouchingLava(ClientWorld world, BlockPos pos) {
        if (world.getBlockState(pos).isOf(Blocks.LAVA)) return true;
        for (Direction d : Direction.values()) {
            if (world.getBlockState(pos.offset(d)).isOf(Blocks.LAVA)) return true;
        }
        return false;
    }

    private static boolean isTunnelBreakable(ClientWorld world, BlockPos pos) {
        BlockState state = world.getBlockState(pos);
        if (state.isAir() || state.isOf(Blocks.BEDROCK) || state.isOf(Blocks.LAVA) || state.isOf(Blocks.WATER)) return false;
        if (state.getHardness(world, pos) < 0.0f) return false;
        return !state.getCollisionShape(world, pos).isEmpty() || !state.isReplaceable();
    }

    private static boolean matchesBlockFilter(BlockState state) {
        if ("ALL".equals(blockFilterMode)) return true;
        String path = Registries.BLOCK.getId(state.getBlock()).getPath().toLowerCase(Locale.ROOT);
        boolean matched = false;
        for (String pattern : blockFilterList) {
            if (pattern.isEmpty()) continue;
            if (pattern.startsWith("*") && pattern.endsWith("*") && pattern.length() > 2) {
                if (path.contains(pattern.substring(1, pattern.length() - 1))) { matched = true; break; }
            } else if (pattern.startsWith("*")) {
                if (path.endsWith(pattern.substring(1))) { matched = true; break; }
            } else if (pattern.endsWith("*")) {
                if (path.startsWith(pattern.substring(0, pattern.length() - 1))) { matched = true; break; }
            } else if (path.equals(pattern)) {
                matched = true; break;
            }
        }
        return "ONLY".equals(blockFilterMode) == matched;
    }

    private static void spawnAreaOutlineParticles(ClientWorld world, ClientPlayerEntity player) {
        int minX = getAreaMinX(), maxX = getAreaMaxX() + 1;
        int minZ = getAreaMinZ(), maxZ = getAreaMaxZ() + 1;
        double minY = areaIgnoreY ? Math.floor(player.getY()) : getAreaMinY();
        double maxY = areaIgnoreY ? Math.floor(player.getY()) + 3.0 : getAreaMaxY() + 1;
        double py = areaIgnoreY ? (player.getY() + 0.4) : MathHelper.clamp(player.getY() + 0.4, minY, maxY);
        int step = Math.max(1, Math.max(maxX - minX, maxZ - minZ) / 6);
        for (int x = minX; x <= maxX; x += step) {
            if (player.squaredDistanceTo(x, py, minZ) <= 1024) world.addParticleClient(ParticleTypes.HAPPY_VILLAGER, x, py, minZ, 0, 0, 0);
            if (player.squaredDistanceTo(x, py, maxZ) <= 1024) world.addParticleClient(ParticleTypes.HAPPY_VILLAGER, x, py, maxZ, 0, 0, 0);
        }
        for (int z = minZ; z <= maxZ; z += step) {
            if (player.squaredDistanceTo(minX, py, z) <= 1024) world.addParticleClient(ParticleTypes.HAPPY_VILLAGER, minX, py, z, 0, 0, 0);
            if (player.squaredDistanceTo(maxX, py, z) <= 1024) world.addParticleClient(ParticleTypes.HAPPY_VILLAGER, maxX, py, z, 0, 0, 0);
        }
        double[] ys = {minY, maxY};
        for (double y : ys) {
            if (player.squaredDistanceTo(minX, y, minZ) <= 1600) world.addParticleClient(ParticleTypes.HAPPY_VILLAGER, minX, y, minZ, 0, 0, 0);
            if (player.squaredDistanceTo(maxX, y, minZ) <= 1600) world.addParticleClient(ParticleTypes.HAPPY_VILLAGER, maxX, y, minZ, 0, 0, 0);
            if (player.squaredDistanceTo(minX, y, maxZ) <= 1600) world.addParticleClient(ParticleTypes.HAPPY_VILLAGER, minX, y, maxZ, 0, 0, 0);
            if (player.squaredDistanceTo(maxX, y, maxZ) <= 1600) world.addParticleClient(ParticleTypes.HAPPY_VILLAGER, maxX, y, maxZ, 0, 0, 0);
        }
    }

    private Vec3d getSliceFloorCenter(int step) {
        return new Vec3d(tunnelOrigin.getX() + tunnelDir.getOffsetX() * step + 0.5, tunnelOrigin.getY(), tunnelOrigin.getZ() + tunnelDir.getOffsetZ() * step + 0.5);
    }

    private double getAlongProgress(Vec3d pos) {
        return (pos.x - (tunnelOrigin.getX() + 0.5)) * tunnelDir.getOffsetX() + (pos.z - (tunnelOrigin.getZ() + 0.5)) * tunnelDir.getOffsetZ();
    }

    private void walkStraightTo(MinecraftClient client, ClientPlayerEntity player, Vec3d target, boolean jump) {
        Vec3d eyes = player.getEyePos();
        double dx = target.x - eyes.x, dz = target.z - eyes.z;
        float desiredYaw = Math.hypot(dx, dz) > 0.2 ? (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0) : directionToYaw(tunnelDir);
        float deltaYaw = MathHelper.wrapDegrees(desiredYaw - player.getYaw());
        player.setYaw(player.getYaw() + MathHelper.clamp(deltaYaw, -35.0f, 35.0f));
        player.setPitch(MathHelper.clamp(player.getPitch() * 0.7f, -30.0f, 30.0f));
        if (Math.abs(MathHelper.wrapDegrees(desiredYaw - player.getYaw())) <= 60.0f) {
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

    private static boolean hasInventorySpace(ClientPlayerEntity player) {
        for (int i = 0; i < 36; i++) {
            if (player.getInventory().getStack(i).isEmpty()) return true;
        }
        return false;
    }

    private int ensurePickaxe(MinecraftClient client) {
        ClientPlayerEntity player = client.player;
        if (player == null || client.interactionManager == null) return 0;
        if (!autoSwapPickaxe) {
            ItemStack main = player.getMainHandStack();
            if (!main.isIn(ItemTags.PICKAXES)) return 1;
            int rem = main.isDamageable() ? main.getMaxDamage() - main.getDamage() : Integer.MAX_VALUE;
            return rem <= minPickaxeDurability ? 0 : 1;
        }
        int bestSlot = -1, bestRank = Integer.MAX_VALUE, bestRem = -1;
        for (int i = 0; i < 36; i++) {
            ItemStack stack = player.getInventory().getStack(i);
            if (!stack.isIn(ItemTags.PICKAXES)) continue;
            int rank = pickaxeRank(stack.getItem());
            int rem = stack.isDamageable() ? stack.getMaxDamage() - stack.getDamage() : Integer.MAX_VALUE;
            if (rem <= minPickaxeDurability) continue;
            if (rank < bestRank || (rank == bestRank && rem > bestRem)) {
                bestRank = rank;
                bestRem = rem;
                bestSlot = i;
            }
        }
        if (bestSlot == -1) return 0;
        int currentSlot = player.getInventory().getSelectedSlot();
        if (bestSlot == currentSlot) return 1;
        if (bestSlot < 9) {
            player.getInventory().setSelectedSlot(bestSlot);
        } else {
            client.interactionManager.clickSlot(player.playerScreenHandler.syncId, bestSlot, currentSlot, SlotActionType.SWAP, player);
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

    private static String getHeldPickaxeSummary(ClientPlayerEntity player) {
        if (player == null) return "-";
        ItemStack stack = player.getMainHandStack();
        if (stack.isEmpty() || !stack.isIn(ItemTags.PICKAXES)) return "brak w ręce";
        int rem = stack.isDamageable() ? (stack.getMaxDamage() - stack.getDamage()) : 0;
        return stack.getName().getString() + " (" + rem + " / " + stack.getMaxDamage() + ")";
    }

    private static void resetMovementKeys(MinecraftClient client) {
        client.options.forwardKey.setPressed(false);
        client.options.jumpKey.setPressed(false);
        client.options.sprintKey.setPressed(false);
    }

    private static Direction getBestHitFace(ClientWorld world, ClientPlayerEntity player, BlockPos pos) {
        Vec3d eyes = player.getEyePos();
        Vec3d center = Vec3d.ofCenter(pos);
        double dx = eyes.x - center.x, dy = eyes.y - center.y, dz = eyes.z - center.z;
        Direction bestDir = null;
        double bestDot = -Double.MAX_VALUE;
        if (world != null) {
            for (Direction d : Direction.values()) {
                BlockState ns = world.getBlockState(pos.offset(d));
                if (ns.isOpaqueFullCube()) continue;
                double dot = dx * d.getOffsetX() + dy * d.getOffsetY() + dz * d.getOffsetZ();
                if (dot > bestDot) { bestDot = dot; bestDir = d; }
            }
        }
        if (bestDir != null) return bestDir;
        double adx = Math.abs(dx), ady = Math.abs(dy), adz = Math.abs(dz);
        if (ady >= adx && ady >= adz) return dy > 0 ? Direction.UP : Direction.DOWN;
        return adx >= adz ? (dx > 0 ? Direction.EAST : Direction.WEST) : (dz > 0 ? Direction.SOUTH : Direction.NORTH);
    }

    private void smoothLookAt(ClientPlayerEntity player, Vec3d target, float maxStepDeg) {
        Vec3d eyes = player.getEyePos();
        double dx = target.x - eyes.x, dy = target.y - eyes.y, dz = target.z - eyes.z;
        float desiredYaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
        float desiredPitch = (float) -Math.toDegrees(Math.atan2(dy, Math.sqrt(dx * dx + dz * dz)));
        float dYaw = MathHelper.wrapDegrees(desiredYaw - player.getYaw());
        float dPitch = desiredPitch - player.getPitch();
        player.setYaw(player.getYaw() + MathHelper.clamp(dYaw, -maxStepDeg, maxStepDeg));
        player.setPitch(MathHelper.clamp(player.getPitch() + MathHelper.clamp(dPitch, -maxStepDeg, maxStepDeg), -90.0f, 90.0f));
    }

    private boolean isAimedAt(ClientPlayerEntity player, Vec3d target, float maxAngleDeg) {
        Vec3d eyes = player.getEyePos();
        double dx = target.x - eyes.x, dy = target.y - eyes.y, dz = target.z - eyes.z;
        float desiredYaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
        float desiredPitch = (float) -Math.toDegrees(Math.atan2(dy, Math.sqrt(dx * dx + dz * dz)));
        return Math.abs(MathHelper.wrapDegrees(desiredYaw - player.getYaw())) <= maxAngleDeg
                && Math.abs(desiredPitch - player.getPitch()) <= maxAngleDeg;
    }

    private static void sendActionBar(MinecraftClient client, String message) {
        if (client.player != null) client.player.sendMessage(Text.literal(message), true);
    }

    // =========================================================================
    //  PODŚWIETLANIE (ESP): wybrane bloki pod ziemią + gracze na ziemi i pod ziemią
    // =========================================================================
    private static boolean matchesPatternList(String path, List<String> patterns) {
        for (String pattern : patterns) {
            if (pattern.isEmpty()) continue;
            if (pattern.startsWith("*") && pattern.endsWith("*") && pattern.length() > 2) {
                if (path.contains(pattern.substring(1, pattern.length() - 1))) return true;
            } else if (pattern.startsWith("*")) {
                if (path.endsWith(pattern.substring(1))) return true;
            } else if (pattern.endsWith("*")) {
                if (path.startsWith(pattern.substring(0, pattern.length() - 1))) return true;
            } else if (path.equals(pattern)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isPosUnderground(ClientWorld world, BlockPos pos) {
        return !world.isSkyVisible(pos.up());
    }

    private static void scanEspBlocks(ClientWorld world, ClientPlayerEntity player) {
        espBlockTargets.clear();
        if (espBlocksList.isEmpty()) return;

        int px = player.getBlockX();
        int py = player.getBlockY();
        int pz = player.getBlockZ();
        int r = MathHelper.clamp(espBlockRadius, 8, 28);
        int ry = Math.min(r, 14);
        double maxDistSq = (double) r * r;

        List<BlockPos> found = new ArrayList<>();
        BlockPos.Mutable mpos = new BlockPos.Mutable();
        for (int dx = -r; dx <= r; dx++) {
            for (int dy = -ry; dy <= ry; dy++) {
                int y = py + dy;
                if (y < world.getBottomY() || y > world.getTopYInclusive()) continue;
                for (int dz = -r; dz <= r; dz++) {
                    if (dx * dx + dy * dy + dz * dz > maxDistSq) continue;
                    mpos.set(px + dx, y, pz + dz);
                    BlockState state = world.getBlockState(mpos);
                    if (state.isAir()) continue;
                    String path = Registries.BLOCK.getId(state.getBlock()).getPath().toLowerCase(Locale.ROOT);
                    if (!matchesPatternList(path, espBlocksList)) continue;
                    if (espBlocksOnlyUnderground && !isPosUnderground(world, mpos)) continue;
                    found.add(mpos.toImmutable());
                }
            }
        }

        if (found.size() > MAX_ESP_BLOCKS) {
            Vec3d eye = player.getEyePos();
            found.sort(Comparator.comparingDouble(p -> eye.squaredDistanceTo(p.getX() + 0.5, p.getY() + 0.5, p.getZ() + 0.5)));
            espBlockTargets.addAll(found.subList(0, MAX_ESP_BLOCKS));
        } else {
            espBlockTargets.addAll(found);
        }
    }

    private static boolean projectBoxToScreen(MinecraftClient mc, double minX, double minY, double minZ,
                                              double maxX, double maxY, double maxZ, int sw, int sh) {
        double sMinX = Double.MAX_VALUE, sMinY = Double.MAX_VALUE;
        double sMaxX = -Double.MAX_VALUE, sMaxY = -Double.MAX_VALUE;
        boolean anyVisible = false;

        if (hasRenderMatrices) {
            Vector4f tmp = new Vector4f();
            for (int i = 0; i < 8; i++) {
                double cx = (i & 1) == 0 ? minX : maxX;
                double cy = (i & 2) == 0 ? minY : maxY;
                double cz = (i & 4) == 0 ? minZ : maxZ;
                tmp.set((float) (cx - lastCamPos.x), (float) (cy - lastCamPos.y), (float) (cz - lastCamPos.z), 1.0f);
                lastWvpMatrix.transform(tmp);
                if (tmp.w <= 0.05f) continue;
                double ndcX = MathHelper.clamp(tmp.x / tmp.w, -1.6, 1.6);
                double ndcY = MathHelper.clamp(tmp.y / tmp.w, -1.6, 1.6);
                double sx = (ndcX + 1.0) * 0.5 * sw;
                double sy = (1.0 - (ndcY + 1.0) * 0.5) * sh;
                if (sx < sMinX) sMinX = sx;
                if (sy < sMinY) sMinY = sy;
                if (sx > sMaxX) sMaxX = sx;
                if (sy > sMaxY) sMaxY = sy;
                anyVisible = true;
            }
        } else {
            Camera cam = mc.gameRenderer != null ? mc.gameRenderer.getCamera() : null;
            if (cam == null) return false;
            Vec3d camPos = cam.getPos();
            float yawRad = (float) Math.toRadians(cam.getYaw());
            float pitchRad = (float) Math.toRadians(cam.getPitch());
            double fwdX = -Math.sin(yawRad) * Math.cos(pitchRad);
            double fwdY = -Math.sin(pitchRad);
            double fwdZ = Math.cos(yawRad) * Math.cos(pitchRad);
            double rightX = -Math.cos(yawRad);
            double rightZ = -Math.sin(yawRad);
            double upX = -rightZ * fwdY;
            double upY = rightZ * fwdX - rightX * fwdZ;
            double upZ = rightX * fwdY;
            double fovDeg = mc.options != null && mc.options.getFov() != null
                    ? MathHelper.clamp(mc.options.getFov().getValue(), 30, 110)
                    : 70.0;
            double tanHalfFov = Math.tan(Math.toRadians(fovDeg) * 0.5);
            double aspect = (double) sw / Math.max(1.0, sh);
            for (int i = 0; i < 8; i++) {
                double cx = (i & 1) == 0 ? minX : maxX;
                double cy = (i & 2) == 0 ? minY : maxY;
                double cz = (i & 4) == 0 ? minZ : maxZ;
                double dx = cx - camPos.x;
                double dy = cy - camPos.y;
                double dz = cz - camPos.z;
                double vz = dx * fwdX + dy * fwdY + dz * fwdZ;
                if (vz <= 0.05) continue;
                double vx = dx * rightX + dz * rightZ;
                double vy = dx * upX + dy * upY + dz * upZ;
                double ndcX = vx / (vz * tanHalfFov * aspect);
                double ndcY = vy / (vz * tanHalfFov);
                double sx = (ndcX + 1.0) * 0.5 * sw;
                double sy = (1.0 - (ndcY + 1.0) * 0.5) * sh;
                if (sx < sMinX) sMinX = sx;
                if (sy < sMinY) sMinY = sy;
                if (sx > sMaxX) sMaxX = sx;
                if (sy > sMaxY) sMaxY = sy;
                anyVisible = true;
            }
        }

        if (!anyVisible) return false;
        if (sMaxX < 0 || sMinX > sw || sMaxY < 0 || sMinY > sh) return false;
        projBounds[0] = (int) MathHelper.clamp(sMinX, 0, sw);
        projBounds[1] = (int) MathHelper.clamp(sMinY, 0, sh);
        projBounds[2] = (int) MathHelper.clamp(sMaxX, 0, sw);
        projBounds[3] = (int) MathHelper.clamp(sMaxY, 0, sh);
        return (projBounds[2] - projBounds[0] >= 2) && (projBounds[3] - projBounds[1] >= 2);
    }

    private static void drawEspBox(DrawContext ctx, int x1, int y1, int x2, int y2, int rgb, boolean filled) {
        int border = 0xE6000000 | (rgb & 0xFFFFFF);
        if (filled) {
            int fill = 0x33000000 | (rgb & 0xFFFFFF);
            ctx.fill(x1 + 1, y1 + 1, x2 - 1, y2 - 1, fill);
        }
        ctx.fill(x1, y1, x2, y1 + 1, border);
        ctx.fill(x1, y2 - 1, x2, y2, border);
        ctx.fill(x1, y1, x1 + 1, y2, border);
        ctx.fill(x2 - 1, y1, x2, y2, border);
    }

    private static void renderEspOverlay(DrawContext context) {
        MinecraftClient mc = MinecraftClient.getInstance();
        if (mc == null || mc.player == null || mc.world == null || mc.getWindow() == null) return;
        if (!espBlocksEnabled && !espPlayersEnabled) return;
        if (mc.currentScreen != null) return;

        int sw = mc.getWindow().getScaledWidth();
        int sh = mc.getWindow().getScaledHeight();

        // 1) Wybrane bloki pod ziemią (widoczne przez ściany)
        if (espBlocksEnabled && !espBlockTargets.isEmpty()) {
            for (BlockPos pos : espBlockTargets) {
                if (!projectBoxToScreen(mc, pos.getX(), pos.getY(), pos.getZ(),
                        pos.getX() + 1.0, pos.getY() + 1.0, pos.getZ() + 1.0, sw, sh)) {
                    continue;
                }
                drawEspBox(context, projBounds[0], projBounds[1], projBounds[2], projBounds[3], espBlockColor, espFillBoxes);
            }
        }

        // 2) Gracze na ziemi i pod ziemią (widoczni przez ściany, osobne kolory)
        if (espPlayersEnabled) {
            for (AbstractClientPlayerEntity other : mc.world.getPlayers()) {
                if (other == mc.player || other.isSpectator()) continue;
                Box box = other.getBoundingBox();
                if (!projectBoxToScreen(mc, box.minX, box.minY, box.minZ, box.maxX, box.maxY, box.maxZ, sw, sh)) {
                    continue;
                }
                boolean underground = isPosUnderground(mc.world, other.getBlockPos());
                int color = underground ? espPlayerUndergroundColor : espPlayerSurfaceColor;
                int x1 = projBounds[0], y1 = projBounds[1], x2 = projBounds[2], y2 = projBounds[3];
                drawEspBox(context, x1, y1, x2, y2, color, espFillBoxes);

                if (espPlayerLabels && mc.textRenderer != null) {
                    int dist = (int) Math.round(mc.player.distanceTo(other));
                    String label = other.getName().getString() + " " + dist + "m" + (underground ? " (pod z.)" : "");
                    int tw = mc.textRenderer.getWidth(label);
                    int lx = MathHelper.clamp((x1 + x2 - tw) / 2, 2, Math.max(2, sw - tw - 2));
                    int ly = Math.max(2, y1 - 11);
                    context.fill(lx - 2, ly - 1, lx + tw + 2, ly + 9, 0xAA0C110F);
                    context.drawTextWithShadow(mc.textRenderer, Text.literal(label), lx, ly, 0xFF000000 | (color & 0xFFFFFF));
                }
            }
        }
    }

    // =========================================================================
    //  NOWOCZESNE GUI W GRZE — 6 zakładek: ESP / Kopanie / Obszar / Ochrona / Filtry / Staty
    // =========================================================================
    private static class MineGuiScreen extends Screen {
        private static final int PANEL_W = 420;
        private static final int PANEL_H = 278;
        private static final int PAD = 12;

        private final Screen parent;
        private int activeTab = 0; // 0=ESP, 1=Kopanie, 2=Obszar, 3=Ochrona, 4=Filtry, 5=Staty
        private int filterSubTab = 0; // 0=Bloki ESP, 1=Kopanie, 2=Whitelist
        private int listeningBind = -1;
        private int espPage = 0;
        private int blockPage = 0;
        private int nickPage = 0;

        private TextFieldWidget espBlockField;
        private TextFieldWidget blockField;
        private TextFieldWidget nickField;
        private TextFieldWidget cmdField;
        private String pendingEspBlockText = "";
        private String pendingBlockText = "";
        private String pendingNickText = "";
        private String pendingCmdText = autoCmdText;

        protected MineGuiScreen(Screen parent) {
            super(Text.literal("MineGUI v" + MOD_VERSION));
            this.parent = parent;
        }

        private int panelX() { return (this.width - PANEL_W) / 2; }
        private int panelY() { return Math.max(4, (this.height - PANEL_H) / 2); }

        @Override
        protected void init() { rebuildUi(); }

        private void syncFields() {
            if (espBlockField != null) pendingEspBlockText = espBlockField.getText();
            if (blockField != null) pendingBlockText = blockField.getText();
            if (nickField != null) pendingNickText = nickField.getText();
            if (cmdField != null) {
                pendingCmdText = cmdField.getText();
                autoCmdText = pendingCmdText.trim();
            }
        }

        private void rebuildUi() {
            syncFields();
            espBlockField = null;
            blockField = null;
            nickField = null;
            cmdField = null;
            this.clearChildren();

            int px = panelX();
            int py = panelY();

            // 6 zakładek
            String[] tabs = {"ESP", "Kopanie", "Obszar", "Ochrona", "Filtry", "Staty"};
            int tabW = 63;
            int tabGap = 3;
            for (int i = 0; i < tabs.length; i++) {
                final int idx = i;
                String label = (activeTab == i ? "§a" : "§7") + tabs[i];
                this.addDrawableChild(ButtonWidget.builder(Text.literal(label), b -> {
                    listeningBind = -1;
                    activeTab = idx;
                    rebuildUi();
                }).dimensions(px + PAD + i * (tabW + tabGap), py + 31, tabW, 18).build());
            }

            int y0 = py + 58;
            switch (activeTab) {
                case 0 -> buildEspTab(px, y0);
                case 1 -> buildMiningTab(px, y0);
                case 2 -> buildAreaTab(px, y0);
                case 3 -> buildSafetyTab(px, y0);
                case 4 -> buildFiltersTab(px, y0);
                default -> buildStatsTab(px, y0);
            }

            // Dolny pasek
            this.addDrawableChild(ButtonWidget.builder(Text.literal("Zapisz"), b -> {
                syncFields();
                saveConfig();
                if (this.client != null && this.client.player != null) {
                    this.client.player.sendMessage(Text.literal("§a[MineGUI] §fZapisano ustawienia."), false);
                }
            }).dimensions(px + PAD, py + PANEL_H - 25, 86, 18).build());

            this.addDrawableChild(ButtonWidget.builder(Text.literal("Zamknij"), b -> close())
                    .dimensions(px + PANEL_W - PAD - 86, py + PANEL_H - 25, 86, 18).build());
        }

        private void addColorSwatchRow(int startX, int y, int targetIdx) {
            int sw = 22;
            int sh = 16;
            int gap = 3;
            for (int i = 0; i < ESP_PALETTE.length; i++) {
                final int chosen = ESP_PALETTE[i];
                this.addDrawableChild(ButtonWidget.builder(Text.literal(""), b -> {
                    if (targetIdx == 0) espBlockColor = chosen;
                    else if (targetIdx == 1) espPlayerSurfaceColor = chosen;
                    else espPlayerUndergroundColor = chosen;
                    saveConfig();
                }).dimensions(startX + i * (sw + gap), y, sw, sh).build());
            }
        }

        private void buildEspTab(int px, int y0) {
            int lx = px + PAD;
            int rx = px + PAD + 202;
            int w = 194;

            this.addDrawableChild(ButtonWidget.builder(
                    Text.literal("Bloki ESP: " + (espBlocksEnabled ? "§aWŁ." : "§cWYŁ.")), b -> {
                        espBlocksEnabled = !espBlocksEnabled;
                        if (!espBlocksEnabled) espBlockTargets.clear();
                        saveConfig(); rebuildUi();
                    }).dimensions(lx, y0, w, 20).build());

            this.addDrawableChild(ButtonWidget.builder(
                    Text.literal("Gracze ESP: " + (espPlayersEnabled ? "§aWŁ." : "§cWYŁ.")), b -> {
                        espPlayersEnabled = !espPlayersEnabled;
                        saveConfig(); rebuildUi();
                    }).dimensions(rx, y0, w, 20).build());

            this.addDrawableChild(ButtonWidget.builder(
                    Text.literal("Bloki tylko pod ziemią: " + (espBlocksOnlyUnderground ? "§aTAK" : "§cNIE")), b -> {
                        espBlocksOnlyUnderground = !espBlocksOnlyUnderground;
                        saveConfig(); rebuildUi();
                    }).dimensions(lx, y0 + 23, w, 20).build());

            addStepper(rx, y0 + 23, w, "Zasięg ESP: " + espBlockRadius + "m",
                    () -> { espBlockRadius = Math.max(8, espBlockRadius - 2); saveConfig(); rebuildUi(); },
                    () -> { espBlockRadius = Math.min(28, espBlockRadius + 2); saveConfig(); rebuildUi(); });

            this.addDrawableChild(ButtonWidget.builder(
                    Text.literal("Wypełnienie ramek: " + (espFillBoxes ? "§aTAK" : "§cNIE")), b -> {
                        espFillBoxes = !espFillBoxes;
                        saveConfig(); rebuildUi();
                    }).dimensions(lx, y0 + 46, w, 20).build());

            this.addDrawableChild(ButtonWidget.builder(
                    Text.literal("Nick i dystans: " + (espPlayerLabels ? "§aTAK" : "§cNIE")), b -> {
                        espPlayerLabels = !espPlayerLabels;
                        saveConfig(); rebuildUi();
                    }).dimensions(rx, y0 + 46, w, 20).build());

            int swatchX = lx + 174;
            addColorSwatchRow(swatchX, y0 + 75, 0);
            addColorSwatchRow(swatchX, y0 + 96, 1);
            addColorSwatchRow(swatchX, y0 + 117, 2);

            // Szybkie zestawy bloków do podświetlania
            int pw = 96;
            this.addDrawableChild(ButtonWidget.builder(Text.literal("Rudy*"), b -> {
                espBlocksList.clear();
                espBlocksList.add("*_ore");
                espBlocksList.add("ancient_debris");
                espBlocksEnabled = true;
                saveConfig(); rebuildUi();
            }).dimensions(lx, y0 + 141, pw, 18).build());

            this.addDrawableChild(ButtonWidget.builder(Text.literal("Diament"), b -> {
                espBlocksList.clear();
                espBlocksList.add("diamond_ore");
                espBlocksList.add("deepslate_diamond_ore");
                espBlocksList.add("diamond_block");
                espBlocksEnabled = true;
                saveConfig(); rebuildUi();
            }).dimensions(lx + pw + 4, y0 + 141, pw, 18).build());

            this.addDrawableChild(ButtonWidget.builder(Text.literal("Netheryt"), b -> {
                espBlocksList.clear();
                espBlocksList.add("ancient_debris");
                espBlocksList.add("netherite_block");
                espBlocksEnabled = true;
                saveConfig(); rebuildUi();
            }).dimensions(lx + (pw + 4) * 2, y0 + 141, pw, 18).build());

            this.addDrawableChild(ButtonWidget.builder(Text.literal("Skrzynie"), b -> {
                espBlocksList.clear();
                espBlocksList.add("chest");
                espBlocksList.add("trapped_chest");
                espBlocksList.add("barrel");
                espBlocksList.add("spawner");
                espBlocksList.add("shulker_box");
                espBlocksEnabled = true;
                saveConfig(); rebuildUi();
            }).dimensions(lx + (pw + 4) * 3, y0 + 141, pw, 18).build());
        }

        private void buildMiningTab(int px, int y0) {
            int lx = px + PAD;
            int rx = px + PAD + 202;
            int w = 194;

            this.addDrawableChild(ButtonWidget.builder(
                    Text.literal(diamondRunning ? "§cZATRZYMAJ" : "§aSTART KOPANIA"), b -> {
                        if (this.client != null && this.client.player != null) {
                            if (diamondRunning) stopBot(this.client, "Zatrzymano (GUI). Wykopano: " + minedBlocksCount);
                            else startBot(this.client, this.client.player);
                        }
                        rebuildUi();
                    }).dimensions(lx, y0, w, 20).build());

            this.addDrawableChild(ButtonWidget.builder(
                    Text.literal("Tryb: §b" + getModeLabel()), b -> {
                        cycleMode();
                        rebuildUi();
                    }).dimensions(rx, y0, w, 20).build());

            addStepper(lx, y0 + 24, w, "Tunel szer.: " + tunnelWidth,
                    () -> { tunnelWidth = Math.max(1, tunnelWidth - 1); saveConfig(); rebuildUi(); },
                    () -> { tunnelWidth = Math.min(5, tunnelWidth + 1); saveConfig(); rebuildUi(); });
            addStepper(rx, y0 + 24, w, "Tunel wys.: " + tunnelHeight,
                    () -> { tunnelHeight = Math.max(2, tunnelHeight - 1); saveConfig(); rebuildUi(); },
                    () -> { tunnelHeight = Math.min(5, tunnelHeight + 1); saveConfig(); rebuildUi(); });

            addStepper(lx, y0 + 48, w, "Zasięg: " + scanRadius + "m",
                    () -> { scanRadius = Math.max(4, scanRadius - 1); saveConfig(); rebuildUi(); },
                    () -> { scanRadius = Math.min(32, scanRadius + 1); saveConfig(); rebuildUi(); });
            addStepper(rx, y0 + 48, w, "Przerwa: " + breakCooldownTicks + "t",
                    () -> { breakCooldownTicks = Math.max(0, breakCooldownTicks - 1); saveConfig(); rebuildUi(); },
                    () -> { breakCooldownTicks = Math.min(20, breakCooldownTicks + 1); saveConfig(); rebuildUi(); });

            this.addDrawableChild(ButtonWidget.builder(
                    Text.literal("Kamera: §f" + getCameraSpeedLabel()), b -> {
                        cameraSpeed = switch (cameraSpeed) {
                            case "SLOW" -> "NORMAL";
                            case "NORMAL" -> "FAST";
                            default -> "SLOW";
                        };
                        saveConfig();
                        rebuildUi();
                    }).dimensions(lx, y0 + 72, w, 20).build());

            this.addDrawableChild(ButtonWidget.builder(
                    Text.literal("Rudy obok (tunel): " + (mineNearbyOres ? "§aTAK" : "§cNIE")), b -> {
                        mineNearbyOres = !mineNearbyOres;
                        saveConfig();
                        rebuildUi();
                    }).dimensions(rx, y0 + 72, w, 20).build());

            this.addDrawableChild(ButtonWidget.builder(
                    Text.literal("Cząsteczki strefy: " + (showAreaParticles ? "§aTAK" : "§cNIE")), b -> {
                        showAreaParticles = !showAreaParticles;
                        saveConfig();
                        rebuildUi();
                    }).dimensions(lx, y0 + 96, w, 20).build());

            this.addDrawableChild(ButtonWidget.builder(
                    Text.literal("Stop pełne EQ: " + (stopOnFullInventory ? "§aTAK" : "§cNIE")), b -> {
                        stopOnFullInventory = !stopOnFullInventory;
                        saveConfig();
                        rebuildUi();
                    }).dimensions(rx, y0 + 96, w, 20).build());
        }

        private void buildAreaTab(int px, int y0) {
            int lx = px + PAD;
            int rx = px + PAD + 202;
            int w = 194;

            this.addDrawableChild(ButtonWidget.builder(
                    Text.literal("Ograniczenie strefy: " + (areaEnabled ? "§aWŁ." : "§cWYŁ.")), b -> {
                        areaEnabled = !areaEnabled; saveConfig(); rebuildUi();
                    }).dimensions(lx, y0, 264, 20).build());

            this.addDrawableChild(ButtonWidget.builder(Text.literal("Wyczyść"), b -> {
                areaPos1 = null; areaPos2 = null; areaEnabled = false; saveConfig(); rebuildUi();
            }).dimensions(lx + 270, y0, 126, 20).build());

            this.addDrawableChild(ButtonWidget.builder(Text.literal("Ustaw Pos1 tutaj"), b -> {
                if (this.client != null && this.client.player != null) setAreaCorner(this.client.player, true);
                rebuildUi();
            }).dimensions(lx, y0 + 24, w, 20).build());

            this.addDrawableChild(ButtonWidget.builder(Text.literal("Ustaw Pos2 tutaj"), b -> {
                if (this.client != null && this.client.player != null) setAreaCorner(this.client.player, false);
                rebuildUi();
            }).dimensions(rx, y0 + 24, w, 20).build());

            this.addDrawableChild(ButtonWidget.builder(Text.literal("Strefa 21×21 tutaj"), b -> {
                if (this.client != null && this.client.player != null) {
                    BlockPos p = this.client.player.getBlockPos();
                    areaPos1 = p.add(-10, -10, -10);
                    areaPos2 = p.add(10, 10, 10);
                    areaEnabled = true;
                    saveConfig();
                }
                rebuildUi();
            }).dimensions(lx, y0 + 48, w, 20).build());

            this.addDrawableChild(ButtonWidget.builder(Text.literal("Strefa 51×51 tutaj"), b -> {
                if (this.client != null && this.client.player != null) {
                    BlockPos p = this.client.player.getBlockPos();
                    areaPos1 = p.add(-25, -16, -25);
                    areaPos2 = p.add(25, 16, 25);
                    areaEnabled = true;
                    saveConfig();
                }
                rebuildUi();
            }).dimensions(rx, y0 + 48, w, 20).build());

            this.addDrawableChild(ButtonWidget.builder(
                    Text.literal("Ignoruj Y: " + (areaIgnoreY ? "§aTAK" : "§cNIE")), b -> {
                        areaIgnoreY = !areaIgnoreY; saveConfig(); rebuildUi();
                    }).dimensions(lx, y0 + 72, w, 20).build());

            this.addDrawableChild(ButtonWidget.builder(
                    Text.literal("Podgląd cząsteczkami: " + (showAreaParticles ? "§aTAK" : "§cNIE")), b -> {
                        showAreaParticles = !showAreaParticles; saveConfig(); rebuildUi();
                    }).dimensions(rx, y0 + 72, w, 20).build());
        }

        private void buildSafetyTab(int px, int y0) {
            int lx = px + PAD;
            int rx = px + PAD + 202;
            int w = 194;

            this.addDrawableChild(ButtonWidget.builder(
                    Text.literal("Stop przed lawą: " + (avoidLava ? "§aTAK" : "§cNIE")), b -> {
                        avoidLava = !avoidLava; saveConfig(); rebuildUi();
                    }).dimensions(lx, y0, w, 20).build());

            this.addDrawableChild(ButtonWidget.builder(
                    Text.literal("Auto-zmiana kilofa: " + (autoSwapPickaxe ? "§aTAK" : "§cNIE")), b -> {
                        autoSwapPickaxe = !autoSwapPickaxe; saveConfig(); rebuildUi();
                    }).dimensions(rx, y0, w, 20).build());

            addStepper(lx, y0 + 24, w, "Min. wyr.: " + minPickaxeDurability,
                    () -> { minPickaxeDurability = Math.max(1, minPickaxeDurability - 5); saveConfig(); rebuildUi(); },
                    () -> { minPickaxeDurability = Math.min(60, minPickaxeDurability + 5); saveConfig(); rebuildUi(); });

            this.addDrawableChild(ButtonWidget.builder(
                    Text.literal("Log niski kilof: " + (autoLogoutOnLowPickaxe ? "§aTAK" : "§cNIE")), b -> {
                        autoLogoutOnLowPickaxe = !autoLogoutOnLowPickaxe; saveConfig(); rebuildUi();
                    }).dimensions(rx, y0 + 24, w, 20).build());

            this.addDrawableChild(ButtonWidget.builder(
                    Text.literal("AutoLog gracz: " + (autoLogoutEnabled ? "§aWŁ." : "§cWYŁ.")), b -> {
                        autoLogoutEnabled = !autoLogoutEnabled; saveConfig(); rebuildUi();
                    }).dimensions(lx, y0 + 48, w, 20).build());

            addStepper(rx, y0 + 48, w, "Dystans: ≤" + (int) autoLogoutRadius + "m",
                    () -> { autoLogoutRadius = Math.max(3.0, autoLogoutRadius - 1.0); saveConfig(); rebuildUi(); },
                    () -> { autoLogoutRadius = Math.min(50.0, autoLogoutRadius + 1.0); saveConfig(); rebuildUi(); });

            this.addDrawableChild(ButtonWidget.builder(
                    Text.literal("Auto-Komenda: " + (autoCmdEnabled ? "§aWŁ." : "§cWYŁ.")), b -> {
                        autoCmdEnabled = !autoCmdEnabled; saveConfig(); rebuildUi();
                    }).dimensions(lx, y0 + 78, w, 20).build());

            addStepper(rx, y0 + 78, w, "Interwał: " + autoCmdIntervalSec + "s",
                    () -> { autoCmdIntervalSec = Math.max(15, autoCmdIntervalSec - 15); saveConfig(); rebuildUi(); },
                    () -> { autoCmdIntervalSec = Math.min(300, autoCmdIntervalSec + 15); saveConfig(); rebuildUi(); });

            cmdField = new TextFieldWidget(this.textRenderer, lx, y0 + 103, 256, 18, Text.literal("Komenda"));
            cmdField.setMaxLength(64);
            cmdField.setText(pendingCmdText);
            this.addDrawableChild(cmdField);

            this.addDrawableChild(ButtonWidget.builder(
                    Text.literal("Przy pełnym EQ: " + (autoCmdOnFullInv ? "§aTAK" : "§cNIE")), b -> {
                        autoCmdOnFullInv = !autoCmdOnFullInv; saveConfig(); rebuildUi();
                    }).dimensions(lx + 264, y0 + 102, 132, 20).build());
        }

        private void buildFiltersTab(int px, int y0) {
            int lx = px + PAD;
            String[] subLabels = {"Bloki ESP (" + espBlocksList.size() + ")", "Kopanie (" + blockFilterList.size() + ")", "Whitelist (" + logoutWhitelist.size() + ")"};
            int sw = 129;
            for (int i = 0; i < subLabels.length; i++) {
                final int idx = i;
                this.addDrawableChild(ButtonWidget.builder(
                        Text.literal((filterSubTab == i ? "§a" : "§7") + subLabels[i]), b -> {
                            filterSubTab = idx;
                            rebuildUi();
                        }).dimensions(lx + i * (sw + 4), y0, sw, 18).build());
            }

            int sy = y0 + 25;
            if (filterSubTab == 0) {
                // Lista bloków do podświetlania (ESP)
                int pw = 76;
                this.addDrawableChild(ButtonWidget.builder(Text.literal("Rudy*"), b -> {
                    if (!espBlocksList.contains("*_ore")) espBlocksList.add("*_ore");
                    saveConfig(); rebuildUi();
                }).dimensions(lx, sy, pw, 18).build());
                this.addDrawableChild(ButtonWidget.builder(Text.literal("Diamenty"), b -> {
                    for (String s : new String[]{"diamond_ore", "deepslate_diamond_ore", "diamond_block"}) {
                        if (!espBlocksList.contains(s)) espBlocksList.add(s);
                    }
                    saveConfig(); rebuildUi();
                }).dimensions(lx + pw + 4, sy, pw, 18).build());
                this.addDrawableChild(ButtonWidget.builder(Text.literal("Netheryt"), b -> {
                    if (!espBlocksList.contains("ancient_debris")) espBlocksList.add("ancient_debris");
                    saveConfig(); rebuildUi();
                }).dimensions(lx + (pw + 4) * 2, sy, pw, 18).build());
                this.addDrawableChild(ButtonWidget.builder(Text.literal("Skrzynie"), b -> {
                    for (String s : new String[]{"chest", "trapped_chest", "barrel", "spawner"}) {
                        if (!espBlocksList.contains(s)) espBlocksList.add(s);
                    }
                    saveConfig(); rebuildUi();
                }).dimensions(lx + (pw + 4) * 3, sy, pw, 18).build());
                this.addDrawableChild(ButtonWidget.builder(Text.literal("Czyść"), b -> {
                    espBlocksList.clear(); espBlockTargets.clear(); espPage = 0; saveConfig(); rebuildUi();
                }).dimensions(lx + (pw + 4) * 4, sy, 76, 18).build());

                espBlockField = new TextFieldWidget(this.textRenderer, lx, sy + 24, 312, 18, Text.literal("Blok ESP"));
                espBlockField.setMaxLength(48);
                espBlockField.setText(pendingEspBlockText);
                this.addDrawableChild(espBlockField);

                this.addDrawableChild(ButtonWidget.builder(Text.literal("Dodaj"), b -> {
                    String norm = normalizeBlockName(espBlockField.getText());
                    if (!norm.isEmpty() && !espBlocksList.contains(norm)) {
                        espBlocksList.add(norm);
                        saveConfig();
                    }
                    pendingEspBlockText = "";
                    espBlockField.setText("");
                    rebuildUi();
                }).dimensions(lx + 318, sy + 24, 78, 18).build());

                renderPagedChips6(lx, sy + 48, espBlocksList, espPage, 0);
            } else if (filterSubTab == 1) {
                // Filtr kopania
                String filterTxt = switch (blockFilterMode) {
                    case "ONLY" -> "§bTylko z listy";
                    case "EXCLUDE" -> "§eOprócz listy";
                    default -> "§aWszystkie";
                };
                this.addDrawableChild(ButtonWidget.builder(Text.literal("Tryb: " + filterTxt), b -> {
                    blockFilterMode = switch (blockFilterMode) {
                        case "ALL" -> "ONLY";
                        case "ONLY" -> "EXCLUDE";
                        default -> "ALL";
                    };
                    saveConfig(); rebuildUi();
                }).dimensions(lx, sy, 178, 18).build());

                this.addDrawableChild(ButtonWidget.builder(Text.literal("Kamień"), b -> {
                    for (String s : new String[]{"stone", "deepslate", "cobblestone", "andesite", "diorite", "granite", "tuff"}) {
                        if (!blockFilterList.contains(s)) blockFilterList.add(s);
                    }
                    if ("ALL".equals(blockFilterMode)) blockFilterMode = "ONLY";
                    saveConfig(); rebuildUi();
                }).dimensions(lx + 184, sy, 68, 18).build());

                this.addDrawableChild(ButtonWidget.builder(Text.literal("Rudy*"), b -> {
                    if (!blockFilterList.contains("*_ore")) blockFilterList.add("*_ore");
                    if ("ALL".equals(blockFilterMode)) blockFilterMode = "ONLY";
                    saveConfig(); rebuildUi();
                }).dimensions(lx + 256, sy, 64, 18).build());

                this.addDrawableChild(ButtonWidget.builder(Text.literal("Czyść"), b -> {
                    blockFilterList.clear(); blockPage = 0; saveConfig(); rebuildUi();
                }).dimensions(lx + 324, sy, 72, 18).build());

                blockField = new TextFieldWidget(this.textRenderer, lx, sy + 24, 312, 18, Text.literal("Blok"));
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
                }).dimensions(lx + 318, sy + 24, 78, 18).build());

                renderPagedChips6(lx, sy + 48, blockFilterList, blockPage, 1);
            } else {
                // Whitelist AutoLog
                nickField = new TextFieldWidget(this.textRenderer, lx, sy + 18, 312, 18, Text.literal("Nick"));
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
                }).dimensions(lx + 318, sy + 18, 78, 18).build());

                renderPagedChips6(lx, sy + 44, logoutWhitelist, nickPage, 2);
            }
        }

        private void buildStatsTab(int px, int y0) {
            int lx = px + PAD;
            int rx = px + PAD + 202;
            int w = 194;

            this.addDrawableChild(ButtonWidget.builder(Text.literal("Resetuj statystyki"), b -> {
                resetStats();
                rebuildUi();
            }).dimensions(lx, y0 + 66, w, 18).build());

            this.addDrawableChild(ButtonWidget.builder(Text.literal("Resetuj bindy (H/O/M/X)"), b -> {
                listeningBind = -1;
                diamondToggleKey.setBoundKey(InputUtil.Type.KEYSYM.createFromCode(GLFW.GLFW_KEY_H));
                openGuiKey.setBoundKey(InputUtil.Type.KEYSYM.createFromCode(GLFW.GLFW_KEY_O));
                toggleModeKey.setBoundKey(InputUtil.Type.KEYSYM.createFromCode(GLFW.GLFW_KEY_M));
                espToggleKey.setBoundKey(InputUtil.Type.KEYSYM.createFromCode(GLFW.GLFW_KEY_X));
                KeyBinding.updateKeysByCode();
                if (this.client != null && this.client.options != null) this.client.options.write();
                rebuildUi();
            }).dimensions(rx, y0 + 66, w, 18).build());

            addBindRow(lx, y0 + 88, 0, GLFW.GLFW_KEY_H);
            addBindRow(lx, y0 + 109, 1, GLFW.GLFW_KEY_O);
            addBindRow(lx, y0 + 130, 2, GLFW.GLFW_KEY_M);
            addBindRow(lx, y0 + 151, 3, GLFW.GLFW_KEY_X);
        }

        private void addBindRow(int x, int y, int bindIdx, int defaultGlfwKey) {
            KeyBinding binding = getBindingByIndex(bindIdx);
            String keyLabel = binding != null ? binding.getBoundKeyLocalizedText().getString() : "?";
            String btnText = (listeningBind == bindIdx) ? "§e> Naciśnij <" : "Bind: §b" + keyLabel;

            this.addDrawableChild(ButtonWidget.builder(Text.literal(btnText), b -> onBindButtonClicked(bindIdx))
                    .dimensions(x + 202, y, 134, 18).build());
            this.addDrawableChild(ButtonWidget.builder(Text.literal("Reset"), b -> {
                listeningBind = -1;
                if (binding != null) {
                    binding.setBoundKey(InputUtil.Type.KEYSYM.createFromCode(defaultGlfwKey));
                    KeyBinding.updateKeysByCode();
                    if (this.client != null && this.client.options != null) this.client.options.write();
                }
                rebuildUi();
            }).dimensions(x + 342, y, 54, 18).build());
        }

        private void addStepper(int x, int y, int totalW, String label, Runnable onMinus, Runnable onPlus) {
            int btnW = 24;
            this.addDrawableChild(ButtonWidget.builder(Text.literal("-"), b -> onMinus.run())
                    .dimensions(x, y, btnW, 20).build());
            ButtonWidget mid = ButtonWidget.builder(Text.literal(label), b -> {})
                    .dimensions(x + btnW + 2, y, totalW - btnW * 2 - 4, 20).build();
            mid.active = false;
            this.addDrawableChild(mid);
            this.addDrawableChild(ButtonWidget.builder(Text.literal("+"), b -> onPlus.run())
                    .dimensions(x + totalW - btnW, y, btnW, 20).build());
        }

        private void renderPagedChips6(int x, int y, List<String> items, int page, int kind) {
            int perPage = 6;
            int totalPages = Math.max(1, (items.size() + perPage - 1) / perPage);
            int curPage = MathHelper.clamp(page, 0, totalPages - 1);
            if (kind == 0) espPage = curPage;
            else if (kind == 1) blockPage = curPage;
            else nickPage = curPage;

            if (items.isEmpty()) {
                String emptyLabel = switch (kind) {
                    case 0 -> "§7(lista bloków ESP jest pusta)";
                    case 1 -> "§7(lista bloków kopania jest pusta)";
                    default -> "§7(brak ignorowanych nicków)";
                };
                ButtonWidget empty = ButtonWidget.builder(Text.literal(emptyLabel), b -> {})
                        .dimensions(x, y, 396, 20).build();
                empty.active = false;
                this.addDrawableChild(empty);
            } else {
                int start = curPage * perPage;
                int chipW = 129;
                for (int i = 0; i < perPage && start + i < items.size(); i++) {
                    final String val = items.get(start + i);
                    int col = i % 3;
                    int row = i / 3;
                    String shortVal = val.length() > 16 ? val.substring(0, 15) + ".." : val;
                    this.addDrawableChild(ButtonWidget.builder(Text.literal(shortVal + " §c×"), b -> {
                        if (kind == 0) espBlocksList.remove(val);
                        else if (kind == 1) blockFilterList.remove(val);
                        else logoutWhitelist.removeIf(s -> s.equalsIgnoreCase(val));
                        saveConfig(); rebuildUi();
                    }).dimensions(x + col * (chipW + 4), y + row * 22, chipW, 18).build());
                }
            }

            ButtonWidget prev = ButtonWidget.builder(Text.literal("< Poprz."), b -> {
                if (kind == 0) espPage = Math.max(0, espPage - 1);
                else if (kind == 1) blockPage = Math.max(0, blockPage - 1);
                else nickPage = Math.max(0, nickPage - 1);
                rebuildUi();
            }).dimensions(x, y + 52, 86, 18).build();
            prev.active = curPage > 0;
            this.addDrawableChild(prev);

            ButtonWidget next = ButtonWidget.builder(Text.literal("Nast. >"), b -> {
                if (kind == 0) espPage = Math.min(totalPages - 1, espPage + 1);
                else if (kind == 1) blockPage = Math.min(totalPages - 1, blockPage + 1);
                else nickPage = Math.min(totalPages - 1, nickPage + 1);
                rebuildUi();
            }).dimensions(x + 310, y + 52, 86, 18).build();
            next.active = curPage < totalPages - 1;
            this.addDrawableChild(next);
        }

        private KeyBinding getBindingByIndex(int bindIdx) {
            return switch (bindIdx) {
                case 0 -> diamondToggleKey;
                case 1 -> openGuiKey;
                case 2 -> toggleModeKey;
                case 3 -> espToggleKey;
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

        private static void drawCard(DrawContext ctx, int x, int y, int w, int h) {
            ctx.fill(x, y, x + w, y + h, 0xFF171F1B);
            ctx.fill(x, y, x + w, y + 1, 0xFF26332C);
            ctx.fill(x, y + h - 1, x + w, y + h, 0xFF202B25);
            ctx.fill(x, y, x + 1, y + h, 0xFF232F28);
            ctx.fill(x + w - 1, y, x + w, y + h, 0xFF232F28);
        }

        private void drawPanelBg(DrawContext context) {
            int px = panelX();
            int py = panelY();

            // Główny panel (obsidian slate)
            context.fill(px - 1, py - 1, px + PANEL_W + 1, py + PANEL_H + 1, 0xFF27352D);
            context.fill(px, py, px + PANEL_W, py + PANEL_H, 0xEE101613);

            // Nagłówek
            context.fill(px, py, px + PANEL_W, py + 26, 0xFF0B100E);
            context.fill(px, py + 26, px + PANEL_W, py + 27, 0xFF233029);

            // Aktywna zakładka — szmaragdowa linia pod zakładką
            int tabW = 63;
            int tabX = px + PAD + activeTab * (tabW + 3);
            context.fill(tabX, py + 50, tabX + tabW, py + 52, 0xFF3E9B63);
            context.fill(px + PAD, py + 52, px + PANEL_W - PAD, py + 53, 0xFF1E2923);

            // Karty informacyjne wewnątrz zakładek
            int y0 = py + 58;
            if (activeTab == 0) {
                drawCard(context, px + PAD, y0 + 70, 396, 68);
            } else if (activeTab == 1) {
                drawCard(context, px + PAD, y0 + 123, 396, 39);
            } else if (activeTab == 2) {
                drawCard(context, px + PAD, y0 + 98, 396, 62);
            } else if (activeTab == 3) {
                drawCard(context, px + PAD, y0 + 127, 396, 34);
            } else if (activeTab == 5) {
                int cw = 96;
                for (int i = 0; i < 4; i++) {
                    drawCard(context, px + PAD + i * (cw + 4), y0, cw, 38);
                }
                drawCard(context, px + PAD, y0 + 42, 396, 20);
            }

            // Stopka
            context.fill(px, py + PANEL_H - 30, px + PANEL_W, py + PANEL_H - 29, 0xFF202B25);
            context.fill(px, py + PANEL_H - 29, px + PANEL_W, py + PANEL_H, 0xFF0C110F);
        }

        @Override
        public void renderBackground(DrawContext context, int mouseX, int mouseY, float delta) {
            super.renderBackground(context, mouseX, mouseY, delta);
            drawPanelBg(context);
        }

        private void drawColorSwatches(DrawContext context, int startX, int y, int selectedRgb, int mouseX, int mouseY) {
            int sw = 22;
            int sh = 16;
            int gap = 3;
            int cleanSel = selectedRgb & 0xFFFFFF;
            for (int i = 0; i < ESP_PALETTE.length; i++) {
                int sx = startX + i * (sw + gap);
                int rgb = ESP_PALETTE[i];
                boolean selected = (rgb == cleanSel);
                boolean hovered = mouseX >= sx && mouseX < sx + sw && mouseY >= y && mouseY < y + sh;
                int borderColor = selected ? 0xFFFFFFFF : (hovered ? 0xFFB8C7BE : 0xFF26332C);
                context.fill(sx, y, sx + sw, y + sh, borderColor);
                context.fill(sx + 1, y + 1, sx + sw - 1, y + sh - 1, 0xFF101613);
                context.fill(sx + 2, y + 2, sx + sw - 2, y + sh - 2, 0xFF000000 | rgb);
            }
        }

        @Override
        public void render(DrawContext context, int mouseX, int mouseY, float delta) {
            super.render(context, mouseX, mouseY, delta);
            int px = panelX();
            int py = panelY();
            int y0 = py + 58;

            // Nagłówek
            context.drawTextWithShadow(this.textRenderer,
                    Text.literal("§f§lMineGUI §7v" + MOD_VERSION),
                    px + PAD, py + 9, 0xFFEDF1EE);

            String espBadge = (espBlocksEnabled || espPlayersEnabled) ? "§aESP WŁ." : "§7ESP WYŁ.";
            String statusStr = diamondRunning ? "§aKOPANIE" : espBadge;
            String plainHeaderRight = getModeLabel() + "  ·  " + (diamondRunning ? "KOPANIE" : ((espBlocksEnabled || espPlayersEnabled) ? "ESP WŁ." : "ESP WYŁ."));
            context.drawTextWithShadow(this.textRenderer,
                    Text.literal(getModeLabel() + "  ·  " + statusStr),
                    px + PANEL_W - PAD - this.textRenderer.getWidth(plainHeaderRight),
                    py + 9, 0xFFEDF1EE);

            // Stopka — szybkie podsumowanie
            String footStats = "Bloki ESP: " + espBlockTargets.size() + "  ·  " + formatDuration(sessionTicks) + "  ·  " + minedBlocksCount + " wykop.";
            context.drawCenteredTextWithShadow(this.textRenderer, Text.literal("§7" + footStats),
                    px + PANEL_W / 2, py + PANEL_H - 20, 0xFF93A198);

            if (activeTab == 0) {
                int lx = px + PAD;
                context.drawTextWithShadow(this.textRenderer, Text.literal("§7Bloki ESP: §f" + getColorName(espBlockColor)), lx + 8, y0 + 79, 0xFFEDF1EE);
                context.drawTextWithShadow(this.textRenderer, Text.literal("§7Na ziemi: §f" + getColorName(espPlayerSurfaceColor)), lx + 8, y0 + 100, 0xFFEDF1EE);
                context.drawTextWithShadow(this.textRenderer, Text.literal("§7Pod ziemią: §f" + getColorName(espPlayerUndergroundColor)), lx + 8, y0 + 121, 0xFFEDF1EE);

                int swatchX = lx + 174;
                drawColorSwatches(context, swatchX, y0 + 75, espBlockColor, mouseX, mouseY);
                drawColorSwatches(context, swatchX, y0 + 96, espPlayerSurfaceColor, mouseX, mouseY);
                drawColorSwatches(context, swatchX, y0 + 117, espPlayerUndergroundColor, mouseX, mouseY);

                String espKeyName = espToggleKey != null ? espToggleKey.getBoundKeyLocalizedText().getString() : "X";
                context.drawTextWithShadow(this.textRenderer,
                        Text.literal("§8Bloki (" + espBlocksList.size() + ") edytujesz w zakładce Filtry · Szybki skrót: " + espKeyName + " lub /desp"),
                        lx, y0 + 167, 0xFF88968D);
            } else if (activeTab == 1) {
                String modeDesc = switch (botMode) {
                    case "TUNEL" -> "Kopie równy tunel " + tunnelWidth + "x" + tunnelHeight + " przed siebie i zatrzymuje się przed lawą.";
                    case "KAMIEN" -> "Czyści pobliskie bloki w strefie (zgodne z filtrem bloków).";
                    default -> "Szuka i kopie widoczne rudy w zasięgu " + scanRadius + " m.";
                };
                context.drawTextWithShadow(this.textRenderer, Text.literal("§a" + getModeLabel() + " §7· Normalna prędkość (1.0x), płynna kamera (" + getCameraSpeedLabel() + ")"),
                        px + PAD + 8, y0 + 131, 0xFFEDF1EE);
                context.drawTextWithShadow(this.textRenderer, Text.literal("§7" + modeDesc),
                        px + PAD + 8, y0 + 145, 0xFF93A198);
            } else if (activeTab == 2) {
                context.drawTextWithShadow(this.textRenderer,
                        Text.literal("§7Pos1: §f" + (areaPos1 != null ? formatBlockPos(areaPos1) : "brak")
                                + "     §7Pos2: §f" + (areaPos2 != null ? formatBlockPos(areaPos2) : "brak")),
                        px + PAD + 8, y0 + 107, 0xFFEDF1EE);
                context.drawTextWithShadow(this.textRenderer,
                        Text.literal("§7Rozmiar: §a" + getAreaSummary() + " §7· Ignoruj Y: " + (areaIgnoreY ? "§aTAK" : "§cNIE")),
                        px + PAD + 8, y0 + 122, 0xFFCBD5CE);
                context.drawTextWithShadow(this.textRenderer,
                        Text.literal("§8Komendy: /dpos1, /dpos2, /diament area on|off|clear|ignorey"),
                        px + PAD + 8, y0 + 140, 0xFF88968D);
            } else if (activeTab == 3) {
                context.drawTextWithShadow(this.textRenderer,
                        Text.literal("§7Auto-Komenda uruchamia się co §f" + autoCmdIntervalSec + "s§7 lub po zapełnieniu EQ."),
                        px + PAD + 8, y0 + 135, 0xFF93A198);
                context.drawTextWithShadow(this.textRenderer,
                        Text.literal("§8Wpisz np. /sell all lub /spawn w polu powyżej i zapisz."),
                        px + PAD + 8, y0 + 147, 0xFF7B8A80);
            } else if (activeTab == 4) {
                String hint = switch (filterSubTab) {
                    case 0 -> "Wpisz ID bloku (np. diamond_ore, chest, *_ore) do podświetlania pod ziemią.";
                    case 1 -> "Wpisz ID bloku dla filtra kopania (obsługuje *, np. *_ore, deepslate*).";
                    default -> "Nicki graczy ignorowanych przez AutoLog (podświetlanie nadal ich pokaże).";
                };
                context.drawTextWithShadow(this.textRenderer, Text.literal("§8" + hint),
                        px + PAD, y0 + 158, 0xFF88968D);
            } else if (activeTab == 5) {
                int cw = 96;
                String[] labels = {"Czas sesji", "Bloki", "Rudy", "Na godzinę"};
                String[] values = {
                        formatDuration(sessionTicks),
                        String.valueOf(minedBlocksCount),
                        String.valueOf(minedOresCount),
                        String.valueOf(getBlocksPerHour())
                };
                for (int i = 0; i < 4; i++) {
                    int cx = px + PAD + i * (cw + 4) + cw / 2;
                    context.drawCenteredTextWithShadow(this.textRenderer, Text.literal("§7" + labels[i]), cx, y0 + 7, 0xFF93A198);
                    context.drawCenteredTextWithShadow(this.textRenderer, Text.literal("§a§l" + values[i]), cx, y0 + 21, 0xFFEDF1EE);
                }
                String pick = getHeldPickaxeSummary(this.client != null ? this.client.player : null);
                context.drawTextWithShadow(this.textRenderer, Text.literal("§7Kilof: §f" + pick), px + PAD + 8, y0 + 48, 0xFFCBD5CE);

                context.drawTextWithShadow(this.textRenderer, Text.literal("Start / Stop kopania"), px + PAD, y0 + 93, 0xFFEDF1EE);
                context.drawTextWithShadow(this.textRenderer, Text.literal("Otwórz GUI MineGUI"), px + PAD, y0 + 114, 0xFFEDF1EE);
                context.drawTextWithShadow(this.textRenderer, Text.literal("Przełącz tryb kopania"), px + PAD, y0 + 135, 0xFFEDF1EE);
                context.drawTextWithShadow(this.textRenderer, Text.literal("Podświetlanie (ESP)"), px + PAD, y0 + 156, 0xFFEDF1EE);
                context.drawTextWithShadow(this.textRenderer, Text.literal("§8" + "Kliknij [Bind] i naciśnij klawisz (ESC anuluje)."), px + PAD, y0 + 175, 0xFF7B8A80);
            }
        }

        @Override
        public boolean shouldPause() { return false; }

        @Override
        public void close() {
            syncFields();
            listeningBind = -1;
            saveConfig();
            if (this.client != null) this.client.setScreen(this.parent);
        }
    }
}
