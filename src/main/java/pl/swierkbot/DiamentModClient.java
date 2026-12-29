package pl.swierkbot;

import com.mojang.brigadier.arguments.StringArgumentType;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.loader.api.FabricLoader;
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
import net.minecraft.entity.Entity;
import net.minecraft.entity.ItemEntity;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.network.packet.c2s.play.PlayerActionC2SPacket;
import net.minecraft.registry.Registries;
import net.minecraft.registry.tag.ItemTags;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.text.Text;
import net.minecraft.util.Hand;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import org.lwjgl.glfw.GLFW;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * DiamentBot v1.8.0 — GUI w Minecraft + tryby TUNEL (np. 3x3) i TURBO dla Minecraft Java 1.21.8
 *
 * Domyślne klawisze (do zmiany w GUI lub w Opcje -> Sterowanie):
 *   Start / Stop: F7
 *   Otwórz GUI:   O
 *   Zmień tryb:   M (TUNEL / TURBO)
 *
 * Komendy klienckie:
 *   /dgui                           — otwórz GUI DiamentBot
 *   /dstart / /dstop                — uruchom / zatrzymaj kopanie
 *   /dmode                          — przełącz tryb TUNEL / TURBO
 *   /dlogout                        — włącz / wyłącz AutoLog
 *   /diament whitelist add <nick>   — dodaj gracza ignorowanego przez AutoLog
 *   /diament whitelist remove <nick>— usuń gracza z whitelisty AutoLog
 *   /diament whitelist list         — pokaż listę ignorowanych nicków
 *   /diament info                   — pokaż ustawienia i statystyki
 */
public class DiamentModClient implements ClientModInitializer {

    private static final String MOD_VERSION = "1.8.0";
    private static final boolean DIAMOND_MINER_ENABLED = true;
    private static final boolean STOP_ON_FULL_INVENTORY = true;
    private static final int MIN_PICKAXE_DURABILITY = 10;
    private static final double MINE_REACH = 4.35;
    private static final int TARGET_TIMEOUT_TICKS = 300; // 15 sekund na jeden blok
    private static final int DROP_TIMEOUT_TICKS = 60; // 3 sekundy na podejście do dropu w tunelu
    private static final int DROP_SKIP_COOLDOWN_TICKS = 200;
    private static final String SELECTED_RESOURCES = "Diament, Szmaragd, Złoto, Żelazo, Miedź, Węgiel, Redstone, Lazuryt, Netheryt, Kwarc";

    private static final Path CONFIG_PATH = FabricLoader.getInstance().getConfigDir().resolve("diamentbot.properties");

    // --- Konfiguracja zapisywana w config/diamentbot.properties ---
    private static String botMode = "TUNEL"; // "TUNEL" lub "TURBO"
    private static float mineSpeedFactor = 0.75f; // 0.30 - 2.00
    private static int breakCooldownTicks = 6; // 0 - 20 ticków przerwy między blokami (w trybie TUNEL)
    private static int turboParallel = 2; // 1 - 6 bloków naraz (w trybie TURBO)
    private static int tunnelWidth = 3; // 1 - 5
    private static int tunnelHeight = 3; // 2 - 5
    private static boolean autoLogoutEnabled = true;
    private static double autoLogoutRadius = 15.0; // 3 - 50
    private static boolean avoidLava = true;
    private static boolean collectDrops = true;
    private static String blockFilterMode = "ALL"; // "ALL", "ONLY", "EXCLUDE"
    private static final List<String> blockFilterList = new ArrayList<>();
    private static final List<String> logoutWhitelist = new ArrayList<>();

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
    private static int minedBlocksCount = 0;

    private static BlockPos lockedTarget = null;
    private static int targetAttemptTicks = 0;
    private static int breakCooldown = 0;
    private static UUID timedDropUuid = null;
    private static int dropAttemptTicks = 0;
    private static final Set<BlockPos> skippedTargets = new HashSet<>();
    private static final Map<UUID, Integer> skippedDrops = new HashMap<>();
    private static final Map<BlockPos, Float> packetProgress = new HashMap<>();
    private static final Map<BlockPos, Integer> packetStartTicks = new HashMap<>();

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
        // START_CLIENT_TICK uruchamia się PRZED KeyboardInput.tick() — dzięki temu W i kopanie działają natychmiast
        ClientTickEvents.START_CLIENT_TICK.register(this::onClientTick);
        System.out.println("[DiamentBot v" + MOD_VERSION + "] Zaladowano! GUI: O | Start/Stop: F7 | Tryb: M");
    }

    private static void loadConfig() {
        if (!Files.exists(CONFIG_PATH)) {
            return;
        }
        Properties props = new Properties();
        try (InputStream in = Files.newInputStream(CONFIG_PATH)) {
            props.load(in);
            String m = props.getProperty("botMode", botMode).toUpperCase(Locale.ROOT);
            botMode = "TURBO".equals(m) ? "TURBO" : "TUNEL";
            mineSpeedFactor = clampFloat(parseFloat(props.getProperty("mineSpeedFactor"), mineSpeedFactor), 0.30f, 2.00f);
            breakCooldownTicks = MathHelper.clamp(parseInt(props.getProperty("breakCooldownTicks"), breakCooldownTicks), 0, 20);
            turboParallel = MathHelper.clamp(parseInt(props.getProperty("turboParallel"), turboParallel), 1, 6);
            tunnelWidth = MathHelper.clamp(parseInt(props.getProperty("tunnelWidth"), tunnelWidth), 1, 5);
            tunnelHeight = MathHelper.clamp(parseInt(props.getProperty("tunnelHeight"), tunnelHeight), 2, 5);
            autoLogoutEnabled = Boolean.parseBoolean(props.getProperty("autoLogoutEnabled", String.valueOf(autoLogoutEnabled)));
            autoLogoutRadius = MathHelper.clamp(parseDouble(props.getProperty("autoLogoutRadius"), autoLogoutRadius), 3.0, 50.0);
            avoidLava = Boolean.parseBoolean(props.getProperty("avoidLava", String.valueOf(avoidLava)));
            collectDrops = Boolean.parseBoolean(props.getProperty("collectDrops", String.valueOf(collectDrops)));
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
        } catch (IOException e) {
            System.out.println("[DiamentBot] Blad odczytu config: " + e.getMessage());
        }
    }

    private static void saveConfig() {
        Properties props = new Properties();
        props.setProperty("botMode", botMode);
        props.setProperty("mineSpeedFactor", String.format(Locale.US, "%.2f", mineSpeedFactor));
        props.setProperty("breakCooldownTicks", String.valueOf(breakCooldownTicks));
        props.setProperty("turboParallel", String.valueOf(turboParallel));
        props.setProperty("tunnelWidth", String.valueOf(tunnelWidth));
        props.setProperty("tunnelHeight", String.valueOf(tunnelHeight));
        props.setProperty("autoLogoutEnabled", String.valueOf(autoLogoutEnabled));
        props.setProperty("autoLogoutRadius", String.format(Locale.US, "%.0f", autoLogoutRadius));
        props.setProperty("avoidLava", String.valueOf(avoidLava));
        props.setProperty("collectDrops", String.valueOf(collectDrops));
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

    private static String getTunnelLabel() {
        return tunnelWidth + "x" + tunnelHeight;
    }

    private static String getModeDisplay() {
        return "TURBO".equals(botMode) ? "TURBO " + getTunnelLabel() : "TUNEL " + getTunnelLabel();
    }

    private void registerCommands() {
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> {
            dispatcher.register(ClientCommandManager.literal("dgui")
                    .executes(ctx -> openGuiNextTick()));

            dispatcher.register(ClientCommandManager.literal("dstart")
                    .executes(ctx -> {
                        MinecraftClient mc = MinecraftClient.getInstance();
                        if (mc.player != null && !diamondRunning) {
                            startTunnel(mc, mc.player);
                        }
                        return 1;
                    }));

            dispatcher.register(ClientCommandManager.literal("dstop")
                    .executes(ctx -> {
                        MinecraftClient mc = MinecraftClient.getInstance();
                        if (diamondRunning) {
                            stopDiamondBot(mc, getModeDisplay() + " ZATRZYMANY (/dstop). Długość: "
                                    + Math.max(0, tunnelStep - 1) + " | Wykopano: " + minedBlocksCount);
                        }
                        return 1;
                    }));

            dispatcher.register(ClientCommandManager.literal("dmode")
                    .executes(ctx -> toggleBotMode(MinecraftClient.getInstance())));

            dispatcher.register(ClientCommandManager.literal("dlogout")
                    .executes(ctx -> toggleAutoLogout(ctx.getSource().getPlayer())));

            dispatcher.register(ClientCommandManager.literal("diament")
                    .then(ClientCommandManager.literal("gui")
                            .executes(ctx -> openGuiNextTick()))
                    .then(ClientCommandManager.literal("start")
                            .executes(ctx -> {
                                MinecraftClient mc = MinecraftClient.getInstance();
                                if (mc.player != null && !diamondRunning) {
                                    startTunnel(mc, mc.player);
                                }
                                return 1;
                            }))
                    .then(ClientCommandManager.literal("stop")
                            .executes(ctx -> {
                                MinecraftClient mc = MinecraftClient.getInstance();
                                if (diamondRunning) {
                                    stopDiamondBot(mc, getModeDisplay() + " ZATRZYMANY. Długość: "
                                            + Math.max(0, tunnelStep - 1) + " | Wykopano: " + minedBlocksCount);
                                }
                                return 1;
                            }))
                    .then(ClientCommandManager.literal("mode")
                            .executes(ctx -> toggleBotMode(MinecraftClient.getInstance())))
                    .then(ClientCommandManager.literal("logout")
                            .executes(ctx -> toggleAutoLogout(ctx.getSource().getPlayer())))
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

    private int openGuiNextTick() {
        MinecraftClient mc = MinecraftClient.getInstance();
        mc.execute(() -> mc.setScreen(new DiamentConfigScreen(null)));
        return 1;
    }

    private int toggleBotMode(MinecraftClient mc) {
        botMode = "TURBO".equals(botMode) ? "TUNEL" : "TURBO";
        saveConfig();
        String msg = "§b[DiamentBot v" + MOD_VERSION + "] §fTryb: §e" + getModeDisplay()
                + " §f| Tempo: §b" + String.format(Locale.US, "%.2f", mineSpeedFactor) + "x"
                + ("TURBO".equals(botMode) ? " §f| Równolegle: §b" + turboParallel : " §f| Przerwa: §b" + breakCooldownTicks + "t");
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
                + " §f| Tempo: §b" + String.format(Locale.US, "%.2f", mineSpeedFactor) + "x"
                + " §f| Bloki: §b" + filterLabel
                + " §f| Wykopano: §b" + minedBlocksCount
                + " §f| AutoLog: " + (autoLogoutEnabled ? "§a≤" + (int) autoLogoutRadius + "m (wl:" + logoutWhitelist.size() + ")" : "§cWYŁ.")), false);
        return 1;
    }

    private void onClientTick(MinecraftClient client) {
        if (client.player == null || client.world == null || client.interactionManager == null) {
            welcomed = false;
            return;
        }

        if (!welcomed) {
            welcomed = true;
            String toggleName = diamondToggleKey.getBoundKeyLocalizedText().getString();
            String guiName = openGuiKey.getBoundKeyLocalizedText().getString();
            String modeName = toggleModeKey.getBoundKeyLocalizedText().getString();
            client.player.sendMessage(Text.literal("§a§l========================================"), false);
            client.player.sendMessage(Text.literal("§a§l[DiamentBot v" + MOD_VERSION + " — " + getModeDisplay() + " + GUI AKTYWNE!]"), false);
            client.player.sendMessage(Text.literal("§fGUI: §b" + guiName + " §f(/dgui) | Start/Stop: §b" + toggleName + " §f(/dstart) | Tryb: §b" + modeName + " §f(/dmode)"), false);
            client.player.sendMessage(Text.literal("§a§l========================================"), false);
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
                startTunnel(client, client.player);
            } else {
                stopDiamondBot(client, getModeDisplay() + " ZATRZYMANY. Długość: "
                        + Math.max(0, tunnelStep - 1) + " | Wykopano: " + minedBlocksCount);
            }
        }

        if (!diamondRunning) return;

        tickTunnel(client, client.player, client.world);
    }

    private static void startTunnel(MinecraftClient client, ClientPlayerEntity player) {
        tunnelOrigin = player.getBlockPos();
        tunnelDir = player.getHorizontalFacing();
        tunnelRight = tunnelDir.rotateYClockwise();
        tunnelStep = 1;
        minedBlocksCount = 0;
        announcedFirstBreak = false;
        lockedTarget = null;
        targetAttemptTicks = 0;
        breakCooldown = 0;
        timedDropUuid = null;
        dropAttemptTicks = 0;
        skippedTargets.clear();
        skippedDrops.clear();
        packetProgress.clear();
        packetStartTicks.clear();
        diamondRunning = true;

        int firstSliceCount = client.world != null ? getSliceBlocksToBreak(client.world, tunnelStep).size() : 0;
        player.sendMessage(Text.literal("§a[DiamentBot v" + MOD_VERSION + "] §fSTART: §e" + getModeDisplay()
                + " §f| Kierunek: §b" + tunnelDir.name() + " §f| Y: §b" + tunnelOrigin.getY()
                + " §f| Bloków w ścianie: §b" + firstSliceCount
                + " §f| Tempo: §b" + String.format(Locale.US, "%.2f", mineSpeedFactor) + "x"), false);
        sendActionBar(client, "[v" + MOD_VERSION + "] START " + getModeDisplay() + " (" + tunnelDir.name() + ")");
    }

    private static void stopDiamondBot(MinecraftClient client, String message) {
        if (client.getNetworkHandler() != null && client.player != null && !packetProgress.isEmpty()) {
            for (BlockPos p : packetProgress.keySet()) {
                Direction face = getBestHitFace(client.player, p);
                client.getNetworkHandler().sendPacket(new PlayerActionC2SPacket(
                        PlayerActionC2SPacket.Action.ABORT_DESTROY_BLOCK, p, face));
            }
        }
        packetProgress.clear();
        packetStartTicks.clear();
        skippedTargets.clear();
        skippedDrops.clear();
        lockedTarget = null;
        targetAttemptTicks = 0;
        breakCooldown = 0;
        timedDropUuid = null;
        dropAttemptTicks = 0;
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

    private void tickTunnel(MinecraftClient client, ClientPlayerEntity player, ClientWorld world) {
        if (autoLogoutEnabled && checkPlayerAutoLogout(client, player, world)) {
            return;
        }

        if (STOP_ON_FULL_INVENTORY && !hasInventorySpace(player)) {
            stopDiamondBot(client, "Pełne EQ! Wpisano /spawn i wyłączono bota. Wykopano: " + minedBlocksCount);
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

        if (avoidLava && hasLavaAhead(world, tunnelStep)) {
            stopDiamondBot(client, "Wykryto LAWĘ w tunelu " + getTunnelLabel() + " — zatrzymano!");
            return;
        }

        List<BlockPos> sliceBlocks = getSliceBlocksToBreak(world, tunnelStep);

        if (sliceBlocks.isEmpty()) {
            releaseAttackKey(client);
            lockedTarget = null;
            targetAttemptTicks = 0;

            if (tryCollectTunnelDrop(client, player, world)) {
                return;
            }

            Vec3d sliceCenter = getSliceFloorCenter(tunnelStep);
            double along = getAlongProgress(player.getPos());
            if (along < tunnelStep - 0.15) {
                walkStraightTo(client, player, sliceCenter);
                if (player.age % 6 == 0) {
                    sendActionBar(client, "[v" + MOD_VERSION + "] " + getModeDisplay() + " | W=ON | Krok: "
                            + tunnelStep + " | Wykopano: " + minedBlocksCount);
                }
                return;
            }

            resetMovementKeys(client);
            tunnelStep++;
            if (tunnelStep % 5 == 0) {
                player.sendMessage(Text.literal("§b[DiamentBot v" + MOD_VERSION + "] §fWykopano §b" + (tunnelStep - 1)
                        + " §fkratek (" + getModeDisplay() + ", bloków: " + minedBlocksCount + ")"), false);
            }
            return;
        }

        if ("TURBO".equals(botMode)) {
            tickSliceTurbo(client, player, world, sliceBlocks, turboParallel);
            return;
        }

        tickSliceHold(client, player, world, sliceBlocks);
    }

    private void tickSliceHold(MinecraftClient client, ClientPlayerEntity player, ClientWorld world, List<BlockPos> sliceBlocks) {
        if (client.getNetworkHandler() == null) return;

        if (lockedTarget != null && (!isTunnelBreakable(world, lockedTarget) || !sliceBlocks.contains(lockedTarget))) {
            if (!isTunnelBreakable(world, lockedTarget)) {
                minedBlocksCount++;
                breakCooldown = breakCooldownTicks;
                if (!announcedFirstBreak) {
                    announcedFirstBreak = true;
                    player.sendMessage(Text.literal("§a[DiamentBot v" + MOD_VERSION + "] §fPierwszy blok wykopany! Kopię dalej " + getModeDisplay() + "..."), false);
                }
            }
            packetProgress.remove(lockedTarget);
            packetStartTicks.remove(lockedTarget);
            lockedTarget = null;
            targetAttemptTicks = 0;
        }

        if (breakCooldown > 0) {
            breakCooldown--;
            resetMovementKeys(client);
            return;
        }

        if (lockedTarget == null) {
            lockedTarget = sliceBlocks.get(0);
            targetAttemptTicks = 0;
        }

        targetAttemptTicks++;
        if (targetAttemptTicks >= TARGET_TIMEOUT_TICKS) {
            Direction face = getBestHitFace(player, lockedTarget);
            client.getNetworkHandler().sendPacket(new PlayerActionC2SPacket(
                    PlayerActionC2SPacket.Action.ABORT_DESTROY_BLOCK, lockedTarget, face));
            skippedTargets.add(lockedTarget);
            packetProgress.remove(lockedTarget);
            packetStartTicks.remove(lockedTarget);
            lockedTarget = null;
            targetAttemptTicks = 0;
            breakCooldown = breakCooldownTicks;
            sendActionBar(client, "[v" + MOD_VERSION + "] Pominięto blok po 15s!");
            return;
        }

        Vec3d aimPoint = Vec3d.ofCenter(lockedTarget);
        double dist = player.getEyePos().distanceTo(aimPoint);

        smoothLookAt(player, aimPoint, 28.0f, 22.0f);

        if (dist > MINE_REACH) {
            if (packetProgress.containsKey(lockedTarget)) {
                Direction face = getBestHitFace(player, lockedTarget);
                client.getNetworkHandler().sendPacket(new PlayerActionC2SPacket(
                        PlayerActionC2SPacket.Action.ABORT_DESTROY_BLOCK, lockedTarget, face));
                packetProgress.remove(lockedTarget);
                packetStartTicks.remove(lockedTarget);
            }
            walkStraightTo(client, player, getSliceFloorCenter(tunnelStep));
            if (player.age % 6 == 0) {
                sendActionBar(client, "[v" + MOD_VERSION + "] Podchodzę do ściany " + getTunnelLabel() + " | Krok: " + tunnelStep);
            }
            return;
        }

        resetMovementKeys(client);

        if (!packetProgress.containsKey(lockedTarget) && !isAimedAt(player, aimPoint, 22.0f)) {
            return;
        }

        Direction face = getBestHitFace(player, lockedTarget);
        if (!packetProgress.containsKey(lockedTarget)) {
            client.getNetworkHandler().sendPacket(new PlayerActionC2SPacket(
                    PlayerActionC2SPacket.Action.START_DESTROY_BLOCK, lockedTarget, face));
            packetProgress.put(lockedTarget, 0.0f);
            packetStartTicks.put(lockedTarget, player.age);
            player.swingHand(Hand.MAIN_HAND);
            return;
        }

        if (player.age % 4 == 0) {
            player.swingHand(Hand.MAIN_HAND);
        }

        BlockState state = world.getBlockState(lockedTarget);
        float delta = Math.max(0.0f, state.calcBlockBreakingDelta(player, world, lockedTarget)) * mineSpeedFactor;
        float nextProg = packetProgress.getOrDefault(lockedTarget, 0.0f) + delta;

        if (nextProg >= 1.0f) {
            client.getNetworkHandler().sendPacket(new PlayerActionC2SPacket(
                    PlayerActionC2SPacket.Action.STOP_DESTROY_BLOCK, lockedTarget, face));
            packetProgress.remove(lockedTarget);
            packetStartTicks.remove(lockedTarget);
            minedBlocksCount++;
            breakCooldown = breakCooldownTicks;
            if (!announcedFirstBreak) {
                announcedFirstBreak = true;
                player.sendMessage(Text.literal("§a[DiamentBot v" + MOD_VERSION + "] §fPierwszy blok wykopany! Kopię dalej " + getModeDisplay() + "..."), false);
            }
            lockedTarget = null;
            targetAttemptTicks = 0;
        } else {
            packetProgress.put(lockedTarget, nextProg);
        }

        if (player.age % 6 == 0) {
            int pct = Math.min(100, Math.round(nextProg * 100.0f));
            sendActionBar(client, "[v" + MOD_VERSION + "] " + getModeDisplay() + " (" + pct + "%, ściana: "
                    + sliceBlocks.size() + ") | Krok: " + tunnelStep + " | Wykopano: " + minedBlocksCount);
        }
    }

    private void tickSliceTurbo(MinecraftClient client, ClientPlayerEntity player, ClientWorld world, List<BlockPos> sliceBlocks, int maxParallel) {
        if (client.getNetworkHandler() == null) return;
        resetMovementKeys(client);

        Iterator<Map.Entry<BlockPos, Float>> it = packetProgress.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<BlockPos, Float> entry = it.next();
            BlockPos p = entry.getKey();
            int startTick = packetStartTicks.getOrDefault(p, player.age);
            if (!isTunnelBreakable(world, p)) {
                minedBlocksCount++;
                packetStartTicks.remove(p);
                it.remove();
            } else if (player.getEyePos().distanceTo(Vec3d.ofCenter(p)) > 4.6) {
                Direction face = getBestHitFace(player, p);
                client.getNetworkHandler().sendPacket(new PlayerActionC2SPacket(
                        PlayerActionC2SPacket.Action.ABORT_DESTROY_BLOCK, p, face));
                packetStartTicks.remove(p);
                it.remove();
            } else if (player.age - startTick >= TARGET_TIMEOUT_TICKS) {
                Direction face = getBestHitFace(player, p);
                client.getNetworkHandler().sendPacket(new PlayerActionC2SPacket(
                        PlayerActionC2SPacket.Action.ABORT_DESTROY_BLOCK, p, face));
                skippedTargets.add(p);
                packetStartTicks.remove(p);
                it.remove();
            }
        }

        boolean anyOutOfReach = true;
        for (BlockPos pos : sliceBlocks) {
            double d = player.getEyePos().distanceTo(Vec3d.ofCenter(pos));
            if (d <= 4.5) {
                anyOutOfReach = false;
                if (!packetProgress.containsKey(pos) && packetProgress.size() < maxParallel) {
                    Direction face = getBestHitFace(player, pos);
                    client.getNetworkHandler().sendPacket(new PlayerActionC2SPacket(
                            PlayerActionC2SPacket.Action.START_DESTROY_BLOCK, pos, face));
                    packetProgress.put(pos, 0.0f);
                    packetStartTicks.put(pos, player.age);
                }
            }
        }

        if (packetProgress.isEmpty() && anyOutOfReach) {
            walkStraightTo(client, player, getSliceFloorCenter(tunnelStep));
            return;
        }

        if (!packetProgress.isEmpty()) {
            BlockPos lookTarget = packetProgress.keySet().iterator().next();
            smoothLookAt(player, Vec3d.ofCenter(lookTarget), 55.0f, 45.0f);
            if (player.age % 2 == 0) {
                player.swingHand(Hand.MAIN_HAND);
            }

            List<BlockPos> finished = new ArrayList<>();
            for (Map.Entry<BlockPos, Float> entry : new ArrayList<>(packetProgress.entrySet())) {
                BlockPos pos = entry.getKey();
                BlockState state = world.getBlockState(pos);
                if (!isTunnelBreakable(world, pos)) {
                    finished.add(pos);
                    minedBlocksCount++;
                    continue;
                }
                float delta = Math.max(0.0f, state.calcBlockBreakingDelta(player, world, pos)) * mineSpeedFactor;
                float nextProg = entry.getValue() + delta;
                if (nextProg >= 1.0f) {
                    Direction face = getBestHitFace(player, pos);
                    client.getNetworkHandler().sendPacket(new PlayerActionC2SPacket(
                            PlayerActionC2SPacket.Action.STOP_DESTROY_BLOCK, pos, face));
                    finished.add(pos);
                    minedBlocksCount++;
                    if (!announcedFirstBreak) {
                        announcedFirstBreak = true;
                        player.sendMessage(Text.literal("§a[DiamentBot v" + MOD_VERSION + "] §fPierwszy blok wykopany! (" + getModeDisplay() + ")"), false);
                    }
                } else {
                    packetProgress.put(pos, nextProg);
                }
            }
            for (BlockPos done : finished) {
                packetProgress.remove(done);
                packetStartTicks.remove(done);
            }
            if (player.age % 6 == 0) {
                sendActionBar(client, "[v" + MOD_VERSION + "] " + getModeDisplay() + " (x" + maxParallel
                        + ") | Krok: " + tunnelStep + " | Wykopano: " + minedBlocksCount);
            }
        }
    }

    private static int[] getDyOrder(int height) {
        int[] res = new int[height];
        int idx = 0;
        if (height >= 2) res[idx++] = 1; // najpierw wysokość piersi/oczu
        if (height >= 1) res[idx++] = 0; // potem nogi
        for (int dy = 2; dy < height; dy++) {
            res[idx++] = dy; // potem głowa i wyższe warstwy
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
                if (skippedTargets.contains(p)) continue;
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
        return !matched; // EXCLUDE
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

    private double getSideOffset(Vec3d pos) {
        double dx = pos.x - (tunnelOrigin.getX() + 0.5);
        double dz = pos.z - (tunnelOrigin.getZ() + 0.5);
        return dx * tunnelRight.getOffsetX() + dz * tunnelRight.getOffsetZ();
    }

    private boolean tryCollectTunnelDrop(MinecraftClient client, ClientPlayerEntity player, ClientWorld world) {
        if (!collectDrops) return false;
        skippedDrops.entrySet().removeIf(e -> player.age >= e.getValue());

        double maxSide = Math.max(0.95, tunnelWidth * 0.55);
        Box searchBox = new Box(player.getBlockPos()).expand(Math.max(3.5, maxSide + 1.5), 2.5, Math.max(3.5, maxSide + 1.5));
        ItemEntity nearest = null;
        double bestDist = Double.MAX_VALUE;
        for (Entity entity : world.getOtherEntities(player, searchBox)) {
            if (!(entity instanceof ItemEntity itemEntity)) continue;
            if (skippedDrops.containsKey(itemEntity.getUuid())) continue;
            Vec3d pos = itemEntity.getPos();
            double along = getAlongProgress(pos);
            double side = getSideOffset(pos);
            if (along < tunnelStep - 2.0 || along > tunnelStep + 0.4 || Math.abs(side) > maxSide) continue;
            double d = player.squaredDistanceTo(itemEntity);
            if (d < bestDist) {
                bestDist = d;
                nearest = itemEntity;
            }
        }

        if (nearest == null) {
            timedDropUuid = null;
            dropAttemptTicks = 0;
            return false;
        }

        UUID dropId = nearest.getUuid();
        if (dropId.equals(timedDropUuid)) {
            dropAttemptTicks++;
            if (dropAttemptTicks >= DROP_TIMEOUT_TICKS) {
                skippedDrops.put(dropId, player.age + DROP_SKIP_COOLDOWN_TICKS);
                timedDropUuid = null;
                dropAttemptTicks = 0;
                return false;
            }
        } else {
            timedDropUuid = dropId;
            dropAttemptTicks = 0;
        }

        Vec3d dropPos = nearest.getPos();
        double distXZ = Math.hypot(dropPos.x - player.getX(), dropPos.z - player.getZ());
        if (distXZ <= 0.45) {
            resetMovementKeys(client);
        } else {
            walkStraightTo(client, player, dropPos);
        }
        return true;
    }

    private void walkStraightTo(MinecraftClient client, ClientPlayerEntity player, Vec3d target) {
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
            client.options.jumpKey.setPressed(false);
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

    private static void releaseAttackKey(MinecraftClient client) {
        client.options.attackKey.setPressed(false);
    }

    private static void resetMovementKeys(MinecraftClient client) {
        client.options.forwardKey.setPressed(false);
        client.options.jumpKey.setPressed(false);
        client.options.sprintKey.setPressed(false);
    }

    private static Direction getBestHitFace(ClientPlayerEntity player, BlockPos pos) {
        Vec3d eyes = player.getEyePos();
        Vec3d center = Vec3d.ofCenter(pos);
        double dx = eyes.x - center.x;
        double dy = eyes.y - center.y;
        double dz = eyes.z - center.z;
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
    //  GUI W GRZE — DiamentConfigScreen (3 zakładki: Główne / Bloki&Nicki / Bindy)
    // =========================================================================
    private static class DiamentConfigScreen extends Screen {
        private static final int PANEL_W = 356;
        private static final int PANEL_H = 232;

        private final Screen parent;
        private int activeTab = 0; // 0=Główne, 1=Bloki & Nicki, 2=Bindy
        private int listeningBind = -1; // -1=brak, 0=Start/Stop, 1=GUI, 2=Tryb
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

            // Zakładki
            int tabW = 108;
            int tabY = py + 24;
            ButtonWidget t0 = ButtonWidget.builder(Text.literal(activeTab == 0 ? "§aGłówne" : "Główne"), b -> {
                listeningBind = -1;
                activeTab = 0;
                rebuildUi();
            }).dimensions(px + 10, tabY, tabW, 18).build();
            ButtonWidget t1 = ButtonWidget.builder(Text.literal(activeTab == 1 ? "§aBloki i Nicki" : "Bloki i Nicki"), b -> {
                listeningBind = -1;
                activeTab = 1;
                rebuildUi();
            }).dimensions(px + 124, tabY, tabW, 18).build();
            ButtonWidget t2 = ButtonWidget.builder(Text.literal(activeTab == 2 ? "§aBindy" : "Bindy"), b -> {
                listeningBind = -1;
                activeTab = 2;
                rebuildUi();
            }).dimensions(px + 238, tabY, tabW, 18).build();
            this.addDrawableChild(t0);
            this.addDrawableChild(t1);
            this.addDrawableChild(t2);

            if (activeTab == 0) {
                buildMainTab(px, py + 48);
            } else if (activeTab == 1) {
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

            // Wiersz 1: Start/Stop oraz Tryb
            this.addDrawableChild(ButtonWidget.builder(
                    Text.literal(diamondRunning ? "§cZATRZYMAJ BOTA" : "§aURUCHOM BOTA"),
                    b -> {
                        if (this.client != null && this.client.player != null) {
                            if (diamondRunning) {
                                stopDiamondBot(this.client, getModeDisplay() + " ZATRZYMANY (GUI).");
                            } else {
                                startTunnel(this.client, this.client.player);
                            }
                        }
                        rebuildUi();
                    }).dimensions(leftX, y0, 164, 20).build());

            this.addDrawableChild(ButtonWidget.builder(
                    Text.literal("Tryb: §e" + ("TURBO".equals(botMode) ? "TURBO" : "TUNEL")),
                    b -> {
                        botMode = "TURBO".equals(botMode) ? "TUNEL" : "TURBO";
                        saveConfig();
                        rebuildUi();
                    }).dimensions(rightX, y0, 164, 20).build());

            // Wiersz 2: Wymiary tunelu (Szerokość x Wysokość)
            int y2 = y0 + 26;
            addMiniStepper(leftX, y2, 164, "Szer.: " + tunnelWidth,
                    () -> { tunnelWidth = Math.max(1, tunnelWidth - 1); saveConfig(); rebuildUi(); },
                    () -> { tunnelWidth = Math.min(5, tunnelWidth + 1); saveConfig(); rebuildUi(); });
            addMiniStepper(rightX, y2, 164, "Wys.: " + tunnelHeight,
                    () -> { tunnelHeight = Math.max(2, tunnelHeight - 1); saveConfig(); rebuildUi(); },
                    () -> { tunnelHeight = Math.min(5, tunnelHeight + 1); saveConfig(); rebuildUi(); });

            // Wiersz 3: Tempo kopania oraz Przerwa między blokami
            int y3 = y2 + 24;
            addMiniStepper(leftX, y3, 164, "Tempo: " + String.format(Locale.US, "%.2f", mineSpeedFactor) + "x",
                    () -> { mineSpeedFactor = Math.max(0.30f, Math.round((mineSpeedFactor - 0.10f) * 100f) / 100f); saveConfig(); rebuildUi(); },
                    () -> { mineSpeedFactor = Math.min(2.00f, Math.round((mineSpeedFactor + 0.10f) * 100f) / 100f); saveConfig(); rebuildUi(); });
            addMiniStepper(rightX, y3, 164, "Przerwa: " + breakCooldownTicks + "t",
                    () -> { breakCooldownTicks = Math.max(0, breakCooldownTicks - 1); saveConfig(); rebuildUi(); },
                    () -> { breakCooldownTicks = Math.min(20, breakCooldownTicks + 1); saveConfig(); rebuildUi(); });

            // Wiersz 4: Turbo równolegle oraz AutoLog ON/OFF
            int y4 = y3 + 24;
            addMiniStepper(leftX, y4, 164, "Turbo naraz: " + turboParallel,
                    () -> { turboParallel = Math.max(1, turboParallel - 1); saveConfig(); rebuildUi(); },
                    () -> { turboParallel = Math.min(6, turboParallel + 1); saveConfig(); rebuildUi(); });
            this.addDrawableChild(ButtonWidget.builder(
                    Text.literal("AutoLog: " + (autoLogoutEnabled ? "§aWŁ." : "§cWYŁ.")),
                    b -> {
                        autoLogoutEnabled = !autoLogoutEnabled;
                        saveConfig();
                        rebuildUi();
                    }).dimensions(rightX, y4, 164, 19).build());

            // Wiersz 5: Dystans AutoLog oraz Stop przed lawą
            int y5 = y4 + 24;
            addMiniStepper(leftX, y5, 164, "AutoLog: ≤" + (int) autoLogoutRadius + "m",
                    () -> { autoLogoutRadius = Math.max(3.0, autoLogoutRadius - 1.0); saveConfig(); rebuildUi(); },
                    () -> { autoLogoutRadius = Math.min(50.0, autoLogoutRadius + 1.0); saveConfig(); rebuildUi(); });
            this.addDrawableChild(ButtonWidget.builder(
                    Text.literal("Stop lawa: " + (avoidLava ? "§aTAK" : "§cNIE")),
                    b -> {
                        avoidLava = !avoidLava;
                        saveConfig();
                        rebuildUi();
                    }).dimensions(rightX, y5, 164, 19).build());

            // Wiersz 6: Zbieranie dropów
            int y6 = y5 + 24;
            this.addDrawableChild(ButtonWidget.builder(
                    Text.literal("Zbieraj dropy w tunelu: " + (collectDrops ? "§aTAK" : "§cNIE")),
                    b -> {
                        collectDrops = !collectDrops;
                        saveConfig();
                        rebuildUi();
                    }).dimensions(leftX, y6, 336, 19).build());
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

            // --- Sekcja 1: Jakie bloki kopać ---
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

            // Wyświetlanie listy bloków jako klikalne przyciski do usunięcia (max 3 na stronę)
            renderPagedChips(x, y0 + 44, blockFilterList, blockPage, true);

            // --- Sekcja 2: Nicki ignorowane przez AutoLog ---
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
            addBindRow(x, y0 + 82, 2, "Zmień tryb (TUNEL/TURBO)", GLFW.GLFW_KEY_M);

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

            if (activeTab == 1) {
                context.drawTextWithShadow(this.textRenderer,
                        Text.literal("§7AutoLog — ignorowane nicki graczy (" + logoutWhitelist.size() + "):"),
                        px + 10, py + 48 + 80, 0xFFCBD5CE);
                context.drawTextWithShadow(this.textRenderer,
                        Text.literal("§8Wpisz np. stone, deepslate, *_ore i kliknij Dodaj"),
                        px + 10, py + 48 + 136, 0xFF9AA89F);
            } else if (activeTab == 2) {
                int y0 = py + 48;
                context.drawTextWithShadow(this.textRenderer, Text.literal("Start / Stop kopania:"), px + 12, y0 + 24, 0xFFEDF1EE);
                context.drawTextWithShadow(this.textRenderer, Text.literal("Otwórz GUI DiamentBot:"), px + 12, y0 + 56, 0xFFEDF1EE);
                context.drawTextWithShadow(this.textRenderer, Text.literal("Zmień tryb (TUNEL/TURBO):"), px + 12, y0 + 88, 0xFFEDF1EE);
                context.drawCenteredTextWithShadow(this.textRenderer, Text.literal("§7" + "Kliknij [Bind] i naciśnij klawisz (ESC anuluje, DEL/BACKSPACE czyści)."), px + PANEL_W / 2, y0 + 144, 0xFF9AA89F);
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
