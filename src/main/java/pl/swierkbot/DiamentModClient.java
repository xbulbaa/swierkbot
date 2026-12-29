package pl.swierkbot;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandManager;
import net.fabricmc.fabric.api.client.command.v2.ClientCommandRegistrationCallback;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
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
import net.minecraft.registry.tag.ItemTags;
import net.minecraft.screen.slot.SlotActionType;
import net.minecraft.text.Text;
import net.minecraft.util.Hand;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import org.lwjgl.glfw.GLFW;

import java.util.*;

/**
 * DiamentBot v1.4.0 — Automatyczne kopanie tunelu 3x3 dla Minecraft Java 1.21.8
 *
 * Klawisz Start / Stop: F7
 * Tryb kopania: hold (domyślnie "hold" = trzyma LPM)
 * Auto-wylogowanie (gdy gracz w promieniu <= 15 m): WŁ.
 *
 * Komendy klienckie:
 *   /dlogout (lub /diament logout) — włącz/wyłącz auto-wylogowanie przy graczu
 *   /diament info                  — pokaż wersję, kierunek tunelu i ile wykopano
 */
public class DiamentModClient implements ClientModInitializer {

    private static final String MOD_VERSION = "1.6.0";
    private static final boolean DIAMOND_MINER_ENABLED = true;
    private static final boolean DIAMOND_AVOID_LAVA = true;
    private static final String DIAMOND_SPEED_MODE = "hold";
    private static final int DIAMOND_PARALLEL_LIMIT = 2;
    private static final boolean COLLECT_DROPS = true;
    private static final boolean STOP_ON_FULL_INVENTORY = true;
    private static final int MIN_PICKAXE_DURABILITY = 10;
    private static final double AUTO_LOGOUT_RADIUS = 15.0;
    private static final double MINE_REACH = 4.35;
    private static final int TARGET_TIMEOUT_TICKS = 300; // 15 sekund na jeden blok
    private static final int DROP_TIMEOUT_TICKS = 60; // 3 sekundy na podejście do dropu w tunelu
    private static final int DROP_SKIP_COOLDOWN_TICKS = 200;
    private static final String SELECTED_RESOURCES = "Diament, Szmaragd, Złoto, Żelazo, Miedź, Węgiel, Redstone, Lazuryt, Netheryt, Kwarc";

    // Kolejność kopania w przekroju 3x3: najpierw środek (pierś, nogi, głowa), potem lewo, potem prawo
    private static final int[] SLICE_DY_ORDER = {1, 0, 2};
    private static final int[] SLICE_SIDE_ORDER = {0, -1, 1};

    private static KeyBinding diamondToggleKey;
    private static boolean diamondRunning = false;
    private static boolean autoLogoutEnabled = true;
    private static boolean welcomed = false;
    private static boolean announcedFirstBreak = false;

    private static BlockPos tunnelOrigin = null;
    private static Direction tunnelDir = Direction.NORTH;
    private static Direction tunnelRight = Direction.EAST;
    private static int tunnelStep = 1;
    private static int minedBlocksCount = 0;

    private static BlockPos lockedTarget = null;
    private static int targetAttemptTicks = 0;
    private static UUID timedDropUuid = null;
    private static int dropAttemptTicks = 0;
    private static final Set<BlockPos> skippedTargets = new HashSet<>();
    private static final Map<UUID, Integer> skippedDrops = new HashMap<>();
    private static final Map<BlockPos, Float> packetProgress = new HashMap<>();
    private static final Map<BlockPos, Integer> packetStartTicks = new HashMap<>();

    @Override
    public void onInitializeClient() {
        diamondToggleKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.diamentbot.toggle",
                InputUtil.Type.KEYSYM,
                GLFW.GLFW_KEY_F7,
                "category.diamentbot"
        ));

        registerCommands();
        // START_CLIENT_TICK uruchamia się PRZED KeyboardInput.tick() — dzięki temu W i LPM działają natychmiast
        ClientTickEvents.START_CLIENT_TICK.register(this::onClientTick);
        System.out.println("[DiamentBot v" + MOD_VERSION + "] TUNEL 3x3 zaladowany! Klawisz: F7");
    }

    private void registerCommands() {
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> {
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
                            stopDiamondBot(mc, "Tunel 3x3 ZATRZYMANY (/dstop). Długość: " + Math.max(0, tunnelStep - 1) + " | Wykopano: " + minedBlocksCount);
                        }
                        return 1;
                    }));

            dispatcher.register(ClientCommandManager.literal("dlogout")
                    .executes(ctx -> toggleAutoLogout(ctx.getSource().getPlayer())));

            dispatcher.register(ClientCommandManager.literal("diament")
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
                                    stopDiamondBot(mc, "Tunel 3x3 ZATRZYMANY. Długość: " + Math.max(0, tunnelStep - 1) + " | Wykopano: " + minedBlocksCount);
                                }
                                return 1;
                            }))
                    .then(ClientCommandManager.literal("logout")
                            .executes(ctx -> toggleAutoLogout(ctx.getSource().getPlayer())))
                    .then(ClientCommandManager.literal("info")
                            .executes(ctx -> showInfo(ctx.getSource().getPlayer()))));
        });
    }

    private int toggleAutoLogout(ClientPlayerEntity player) {
        if (player == null) return 0;
        autoLogoutEnabled = !autoLogoutEnabled;
        player.sendMessage(Text.literal("§b[DiamentBot v" + MOD_VERSION + "] §fAuto-wylogowanie (≤ " + (int) AUTO_LOGOUT_RADIUS + " m): "
                + (autoLogoutEnabled ? "§aWŁ." : "§cWYŁ.")), false);
        return 1;
    }

    private int showInfo(ClientPlayerEntity player) {
        if (player == null) return 0;
        player.sendMessage(Text.literal("§b[DiamentBot v" + MOD_VERSION + "] §fTUNEL 3x3 | Stan: " + (diamondRunning ? "§aWŁ." : "§cWYŁ.")
                + " §f| Kierunek: §b" + tunnelDir.name()
                + " §f| Krok: §b" + tunnelStep
                + " §f| Wykopano: §b" + minedBlocksCount
                + " §f| AutoLog: " + (autoLogoutEnabled ? "§a≤" + (int) AUTO_LOGOUT_RADIUS + "m" : "§cWYŁ.")), false);
        return 1;
    }

    private void onClientTick(MinecraftClient client) {
        if (client.player == null || client.world == null || client.interactionManager == null) {
            welcomed = false;
            return;
        }

        if (!welcomed) {
            welcomed = true;
            client.player.sendMessage(Text.literal("§a§l========================================"), false);
            client.player.sendMessage(Text.literal("§a§l[DiamentBot v" + MOD_VERSION + " — TUNEL 3x3 AKTYWNY!]"), false);
            client.player.sendMessage(Text.literal("§fStań twarzą do ściany i wciśnij §bF7 §flub wpisz §b/dstart §f(stop: §b/dstop§f, auto-log: §b/dlogout§f)"), false);
            client.player.sendMessage(Text.literal("§a§l========================================"), false);
        }

        while (diamondToggleKey.wasPressed()) {
            if (!DIAMOND_MINER_ENABLED) {
                sendActionBar(client, "DiamentBot jest wyłączony w konfiguracji.");
            } else if (!diamondRunning) {
                startTunnel(client, client.player);
            } else {
                stopDiamondBot(client, "Tunel 3x3 ZATRZYMANY. Długość: " + Math.max(0, tunnelStep - 1) + " | Wykopano: " + minedBlocksCount);
            }
        }

        if (!diamondRunning) return;

        tickTunnel(client, client.player, client.world);
    }

    private void startTunnel(MinecraftClient client, ClientPlayerEntity player) {
        tunnelOrigin = player.getBlockPos();
        tunnelDir = player.getHorizontalFacing();
        tunnelRight = tunnelDir.rotateYClockwise();
        tunnelStep = 1;
        minedBlocksCount = 0;
        announcedFirstBreak = false;
        lockedTarget = null;
        targetAttemptTicks = 0;
        timedDropUuid = null;
        dropAttemptTicks = 0;
        skippedTargets.clear();
        skippedDrops.clear();
        packetProgress.clear();
        packetStartTicks.clear();
        diamondRunning = true;

        int firstSliceCount = client.world != null ? getSliceBlocksToBreak(client.world, tunnelStep).size() : 0;
        player.sendMessage(Text.literal("§a[DiamentBot v" + MOD_VERSION + "] §fSTART tunelu 3x3! Kierunek: §b"
                + tunnelDir.name() + " §f| Poziom Y: §b" + tunnelOrigin.getY()
                + " §f| Bloków w ścianie: §b" + firstSliceCount
                + " §f| Tryb: §b" + DIAMOND_SPEED_MODE), false);
        sendActionBar(client, "[v" + MOD_VERSION + "] START tunelu 3x3 (" + tunnelDir.name() + ")");
    }

    private void stopDiamondBot(MinecraftClient client, String message) {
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
            double dist = player.distanceTo(other);
            if (dist <= AUTO_LOGOUT_RADIUS) {
                String otherName = other.getName().getString();
                String reason = "AutoLog: gracz " + otherName + " (" + String.format("%.1f", dist) + " m)";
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

        // Wykryj lawę w przekroju przed nami lub w podłodze przed nami
        if (DIAMOND_AVOID_LAVA && hasLavaAhead(world, tunnelStep)) {
            stopDiamondBot(client, "Wykryto LAWĘ w tunelu 3x3 — zatrzymano dla bezpieczeństwa!");
            return;
        }

        List<BlockPos> sliceBlocks = getSliceBlocksToBreak(world, tunnelStep);

        if (sliceBlocks.isEmpty()) {
            // Przekrój 3x3 przed nami jest czysty — najpierw zbierz leżące itemy w tunelu, potem idź W do przodu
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
                    sendActionBar(client, "[v" + MOD_VERSION + "] Idę w tunelu 3x3 | W=ON | Krok: " + tunnelStep + " | Wykopano: " + minedBlocksCount);
                }
                return;
            }

            resetMovementKeys(client);
            tunnelStep++;
            if (tunnelStep % 5 == 0) {
                player.sendMessage(Text.literal("§b[DiamentBot v" + MOD_VERSION + "] §fWykopano §b" + (tunnelStep - 1)
                        + " §fkratek tunelu 3x3 (bloków: " + minedBlocksCount + ")"), false);
            }
            return;
        }

        if (DIAMOND_SPEED_MODE.equals("packet") || DIAMOND_SPEED_MODE.equals("turbo")) {
            int maxParallel = DIAMOND_SPEED_MODE.equals("packet") ? DIAMOND_PARALLEL_LIMIT : 1;
            tickSlicePackets(client, player, world, sliceBlocks, maxParallel);
            return;
        }

        tickSliceHold(client, player, world, sliceBlocks);
    }

    private void tickSliceHold(MinecraftClient client, ClientPlayerEntity player, ClientWorld world, List<BlockPos> sliceBlocks) {
        if (client.getNetworkHandler() == null) return;

        // Jeśli obecny blok zniknął lub wypadł ze ściany — wyczyść i policz wykopany blok
        if (lockedTarget != null && (!isTunnelBreakable(world, lockedTarget) || !sliceBlocks.contains(lockedTarget))) {
            if (!isTunnelBreakable(world, lockedTarget)) {
                minedBlocksCount++;
                if (!announcedFirstBreak) {
                    announcedFirstBreak = true;
                    player.sendMessage(Text.literal("§a[DiamentBot v" + MOD_VERSION + "] §fPierwszy blok wykopany! Kopię dalej tunel 3x3..."), false);
                }
            }
            packetProgress.remove(lockedTarget);
            packetStartTicks.remove(lockedTarget);
            lockedTarget = null;
            targetAttemptTicks = 0;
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
            sendActionBar(client, "[v" + MOD_VERSION + "] Pominięto blok po 15s!");
            return;
        }

        Vec3d aimPoint = Vec3d.ofCenter(lockedTarget);
        double dist = player.getEyePos().distanceTo(aimPoint);

        smoothLookAt(player, aimPoint, 65.0f, 55.0f);

        // Jeśli blok z przodu jest za daleko — podejdź bliżej klawiszem W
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
                sendActionBar(client, "[v" + MOD_VERSION + "] Podchodzę do ściany 3x3 | W=ON | Krok: " + tunnelStep);
            }
            return;
        }

        resetMovementKeys(client);

        // Kopanie vanilla 1 blok naraz (START -> postęp calcBlockBreakingDelta -> STOP).
        // Dzięki temu handleBlockBreaking(false) w MinecraftClient NIE resetuje postępu kopania!
        Direction face = getBestHitFace(player, lockedTarget);
        if (!packetProgress.containsKey(lockedTarget)) {
            client.getNetworkHandler().sendPacket(new PlayerActionC2SPacket(
                    PlayerActionC2SPacket.Action.START_DESTROY_BLOCK, lockedTarget, face));
            packetProgress.put(lockedTarget, 0.0f);
            packetStartTicks.put(lockedTarget, player.age);
        }

        player.swingHand(Hand.MAIN_HAND);

        BlockState state = world.getBlockState(lockedTarget);
        float delta = Math.max(0.0f, state.calcBlockBreakingDelta(player, world, lockedTarget));
        float nextProg = packetProgress.getOrDefault(lockedTarget, 0.0f) + delta;

        if (nextProg >= 1.0f) {
            client.getNetworkHandler().sendPacket(new PlayerActionC2SPacket(
                    PlayerActionC2SPacket.Action.STOP_DESTROY_BLOCK, lockedTarget, face));
            packetProgress.remove(lockedTarget);
            packetStartTicks.remove(lockedTarget);
            minedBlocksCount++;
            if (!announcedFirstBreak) {
                announcedFirstBreak = true;
                player.sendMessage(Text.literal("§a[DiamentBot v" + MOD_VERSION + "] §fPierwszy blok wykopany! Kopię dalej tunel 3x3..."), false);
            }
            lockedTarget = null;
            targetAttemptTicks = 0;
        } else {
            packetProgress.put(lockedTarget, nextProg);
        }

        if (player.age % 6 == 0) {
            int pct = Math.min(100, Math.round(nextProg * 100.0f));
            sendActionBar(client, "[v" + MOD_VERSION + "] Kopię 3x3 (" + pct + "%, ściana: "
                    + sliceBlocks.size() + ") | Krok: " + tunnelStep + " | Wykopano: " + minedBlocksCount);
        }
    }

    private void tickSlicePackets(MinecraftClient client, ClientPlayerEntity player, ClientWorld world, List<BlockPos> sliceBlocks, int maxParallel) {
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
            player.swingHand(Hand.MAIN_HAND);

            List<BlockPos> finished = new ArrayList<>();
            for (Map.Entry<BlockPos, Float> entry : new ArrayList<>(packetProgress.entrySet())) {
                BlockPos pos = entry.getKey();
                BlockState state = world.getBlockState(pos);
                if (!isTunnelBreakable(world, pos)) {
                    finished.add(pos);
                    minedBlocksCount++;
                    continue;
                }
                float delta = state.calcBlockBreakingDelta(player, world, pos);
                float nextProg = entry.getValue() + delta;
                if (nextProg >= 1.0f) {
                    Direction face = getBestHitFace(player, pos);
                    client.getNetworkHandler().sendPacket(new PlayerActionC2SPacket(
                            PlayerActionC2SPacket.Action.STOP_DESTROY_BLOCK, pos, face));
                    finished.add(pos);
                    minedBlocksCount++;
                } else {
                    packetProgress.put(pos, nextProg);
                }
            }
            for (BlockPos done : finished) {
                packetProgress.remove(done);
                packetStartTicks.remove(done);
            }
            if (player.age % 6 == 0) {
                sendActionBar(client, "[v" + MOD_VERSION + "] Tunel 3x3 (" + DIAMOND_SPEED_MODE.toUpperCase()
                        + ") | Krok: " + tunnelStep + " | Wykopano: " + minedBlocksCount);
            }
        }
    }

    private List<BlockPos> getSliceBlocksToBreak(ClientWorld world, int step) {
        List<BlockPos> list = new ArrayList<>(9);
        int fx = tunnelDir.getOffsetX();
        int fz = tunnelDir.getOffsetZ();
        int rx = tunnelRight.getOffsetX();
        int rz = tunnelRight.getOffsetZ();

        for (int dy : SLICE_DY_ORDER) {
            for (int side : SLICE_SIDE_ORDER) {
                BlockPos p = new BlockPos(
                        tunnelOrigin.getX() + fx * step + rx * side,
                        tunnelOrigin.getY() + dy,
                        tunnelOrigin.getZ() + fz * step + rz * side
                );
                if (skippedTargets.contains(p)) continue;
                if (isTunnelBreakable(world, p)) {
                    list.add(p);
                }
            }
        }
        return list;
    }

    private boolean hasLavaAhead(ClientWorld world, int step) {
        int fx = tunnelDir.getOffsetX();
        int fz = tunnelDir.getOffsetZ();
        int rx = tunnelRight.getOffsetX();
        int rz = tunnelRight.getOffsetZ();

        // Sprawdź wyłącznie sam przekrój 3x3 oraz podłogę pod środkiem następnego kroku
        for (int dy = 0; dy <= 2; dy++) {
            for (int side = -1; side <= 1; side++) {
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

    private boolean isTunnelBreakable(ClientWorld world, BlockPos pos) {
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
        if (!COLLECT_DROPS) return false;
        skippedDrops.entrySet().removeIf(e -> player.age >= e.getValue());

        Box searchBox = new Box(player.getBlockPos()).expand(3.5, 2.5, 3.5);
        ItemEntity nearest = null;
        double bestDist = Double.MAX_VALUE;
        for (Entity entity : world.getOtherEntities(player, searchBox)) {
            if (!(entity instanceof ItemEntity itemEntity)) continue;
            if (skippedDrops.containsKey(itemEntity.getUuid())) continue;
            Vec3d pos = itemEntity.getPos();
            double along = getAlongProgress(pos);
            double side = getSideOffset(pos);
            // Zbieraj tylko itemy leżące WEWNĄTRZ wykopanego tunelu (żeby nie obijać się o ściany)
            if (along < tunnelStep - 2.0 || along > tunnelStep + 0.4 || Math.abs(side) > 1.55) continue;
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

    private void releaseAttackKey(MinecraftClient client) {
        client.options.attackKey.setPressed(false);
    }

    private void resetMovementKeys(MinecraftClient client) {
        client.options.forwardKey.setPressed(false);
        client.options.jumpKey.setPressed(false);
        client.options.sprintKey.setPressed(false);
    }

    private Direction getBestHitFace(ClientPlayerEntity player, BlockPos pos) {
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

    private void sendActionBar(MinecraftClient client, String message) {
        if (client.player != null) {
            client.player.sendMessage(Text.literal(message), true);
        }
    }
}
