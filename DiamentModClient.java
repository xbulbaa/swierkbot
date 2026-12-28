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
 * DiamentBot — AFK kopanie wybranych surowców (bloki, bloki surowego metalu, rudy, łupek, nether) dla Minecraft Java 1.21.8
 *
 * Wybrane surowce: Diament, Szmaragd, Złoto, Żelazo, Miedź, Węgiel, Redstone, Lazuryt, Netheryt, Kwarc
 * Klawisz Start / Stop: F7
 * Tryb kopania: hold (domyślnie "hold" = trzyma LPM bez spamu pakietów)
 * Auto-wylogowanie (gdy gracz w promieniu <= 15 m): WŁ.
 *
 * Komendy klienckie:
 *   /dpos1   (lub /diament pos1)   — ustaw 1. narożnik strefy
 *   /dpos2   (lub /diament pos2)   — ustaw 2. narożnik strefy
 *   /dclear  (lub /diament clear)  — usuń strefę
 *   /dlogout (lub /diament logout) — włącz/wyłącz auto-wylogowanie przy graczu
 *   /diament info                  — pokaż strefę, surowce, tryb i statystyki
 */
public class DiamentModClient implements ClientModInitializer {

    private static final boolean DIAMOND_MINER_ENABLED = true;
    private static final int DIAMOND_RADIUS = 10;
    private static final boolean DIAMOND_AUTO_WALK = true;
    private static final boolean DIAMOND_AVOID_LAVA = true;
    private static final boolean DIAMOND_LOOP = true;
    private static final String DIAMOND_SPEED_MODE = "hold";
    private static final int DIAMOND_PARALLEL_LIMIT = 16;
    private static final boolean DIAMOND_MINE_BLOCKS = true;
    private static final boolean DIAMOND_MINE_ORES = true;
    private static final boolean COLLECT_DROPS = true;
    private static final boolean STOP_ON_FULL_INVENTORY = true;
    private static final int MIN_PICKAXE_DURABILITY = 10;
    private static final double AUTO_LOGOUT_RADIUS = 15.0;
    private static final int TARGET_TIMEOUT_TICKS = 300; // 15 sekund (20 ticków = 1 s)
    private static final int SKIP_COOLDOWN_TICKS = 200; // 10 sekund przerwy przed ponownym celem
    private static final int DROP_TIMEOUT_TICKS = 100; // 5 sekund na dojście do itemu
    private static final int DROP_SKIP_COOLDOWN_TICKS = 200; // 10 sekund przerwy dla nieosiągalnego itemu
    private static final String SELECTED_RESOURCES = "Diament, Szmaragd, Złoto, Żelazo, Miedź, Węgiel, Redstone, Lazuryt, Netheryt, Kwarc";

    private static KeyBinding diamondToggleKey;
    private static boolean diamondRunning = false;
    private static boolean autoLogoutEnabled = true;
    private static boolean welcomed = false;
    private static int diamondMinedCount = 0;
    private static int diamondScanCooldown = 0;
    private static BlockPos lockedTarget = null;
    private static BlockPos timedTarget = null;
    private static int targetAttemptTicks = 0;
    private static UUID timedDropUuid = null;
    private static int dropAttemptTicks = 0;
    private static BlockPos activeDigPos = null;
    private static final Map<BlockPos, Float> diamondBreakProgress = new HashMap<>();
    private static final Map<BlockPos, Integer> packetStartTicks = new HashMap<>();
    private static final Map<BlockPos, Integer> skippedTargets = new HashMap<>();
    private static final Map<UUID, Integer> skippedDrops = new HashMap<>();

    // Strefa wyznaczona przez gracza komendami /dpos1 i /dpos2
    private static BlockPos zonePos1 = null;
    private static BlockPos zonePos2 = null;

    @Override
    public void onInitializeClient() {
        diamondToggleKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.diamentbot.toggle",
                InputUtil.Type.KEYSYM,
                GLFW.GLFW_KEY_F7,
                "category.diamentbot"
        ));

        registerCommands();
        ClientTickEvents.END_CLIENT_TICK.register(this::onClientTick);
        System.out.println("[DiamentBot] Zaladowano poprawnie! Klawisz: F7 | Tryb: " + DIAMOND_SPEED_MODE);
    }

    private void registerCommands() {
        ClientCommandRegistrationCallback.EVENT.register((dispatcher, registryAccess) -> {
            dispatcher.register(ClientCommandManager.literal("dpos1")
                    .executes(ctx -> setZonePos1(ctx.getSource().getPlayer())));
            dispatcher.register(ClientCommandManager.literal("dpos2")
                    .executes(ctx -> setZonePos2(ctx.getSource().getPlayer())));
            dispatcher.register(ClientCommandManager.literal("dclear")
                    .executes(ctx -> clearZone(ctx.getSource().getPlayer())));
            dispatcher.register(ClientCommandManager.literal("dlogout")
                    .executes(ctx -> toggleAutoLogout(ctx.getSource().getPlayer())));

            dispatcher.register(ClientCommandManager.literal("diament")
                    .then(ClientCommandManager.literal("pos1")
                            .executes(ctx -> setZonePos1(ctx.getSource().getPlayer())))
                    .then(ClientCommandManager.literal("pos2")
                            .executes(ctx -> setZonePos2(ctx.getSource().getPlayer())))
                    .then(ClientCommandManager.literal("clear")
                            .executes(ctx -> clearZone(ctx.getSource().getPlayer())))
                    .then(ClientCommandManager.literal("logout")
                            .executes(ctx -> toggleAutoLogout(ctx.getSource().getPlayer())))
                    .then(ClientCommandManager.literal("info")
                            .executes(ctx -> showZoneInfo(ctx.getSource().getPlayer()))));
        });
    }

    private int setZonePos1(ClientPlayerEntity player) {
        if (player == null) return 0;
        zonePos1 = player.getBlockPos();
        player.sendMessage(Text.literal("§b[DiamentBot] §fUstawiono §bPOS1§f: "
                + zonePos1.getX() + ", " + zonePos1.getY() + ", " + zonePos1.getZ()
                + (zonePos2 != null ? " §a(strefa aktywna!)" : " §7(teraz wpisz /dpos2)")), false);
        return 1;
    }

    private int setZonePos2(ClientPlayerEntity player) {
        if (player == null) return 0;
        zonePos2 = player.getBlockPos();
        player.sendMessage(Text.literal("§b[DiamentBot] §fUstawiono §bPOS2§f: "
                + zonePos2.getX() + ", " + zonePos2.getY() + ", " + zonePos2.getZ()
                + (zonePos1 != null ? " §a(strefa aktywna — bot nie wyjdzie poza ten obszar!)" : " §7(teraz wpisz /dpos1)")), false);
        return 1;
    }

    private int clearZone(ClientPlayerEntity player) {
        if (player == null) return 0;
        zonePos1 = null;
        zonePos2 = null;
        player.sendMessage(Text.literal("§b[DiamentBot] §fStrefa usunięta."), false);
        return 1;
    }

    private int toggleAutoLogout(ClientPlayerEntity player) {
        if (player == null) return 0;
        autoLogoutEnabled = !autoLogoutEnabled;
        player.sendMessage(Text.literal("§b[DiamentBot] §fAuto-wylogowanie (≤ " + (int) AUTO_LOGOUT_RADIUS + " m): "
                + (autoLogoutEnabled ? "§aWŁ." : "§cWYŁ.")), false);
        return 1;
    }

    private int showZoneInfo(ClientPlayerEntity player) {
        if (player == null) return 0;
        String zoneText;
        if (!hasZone()) {
            zoneText = "§7brak (/dpos1, /dpos2)";
        } else {
            int minX = Math.min(zonePos1.getX(), zonePos2.getX());
            int maxX = Math.max(zonePos1.getX(), zonePos2.getX());
            int minZ = Math.min(zonePos1.getZ(), zonePos2.getZ());
            int maxZ = Math.max(zonePos1.getZ(), zonePos2.getZ());
            zoneText = "§7X:" + minX + ".." + maxX + " Z:" + minZ + ".." + maxZ;
        }
        player.sendMessage(Text.literal("§b[DiamentBot] §fStan: " + (diamondRunning ? "§aWŁ." : "§cWYŁ.")
                + " §f| Surowce: §b" + SELECTED_RESOURCES
                + " §f| AutoLog: " + (autoLogoutEnabled ? "§a≤" + (int) AUTO_LOGOUT_RADIUS + "m" : "§cWYŁ.")
                + " §f| Tryb: §b" + DIAMOND_SPEED_MODE
                + " §f| Strefa: " + zoneText
                + " §f| Wykopano: §b" + diamondMinedCount), false);
        return 1;
    }

    private boolean hasZone() {
        return zonePos1 != null && zonePos2 != null;
    }

    private boolean isInsideZoneXZ(BlockPos pos) {
        if (!hasZone()) return true;
        int minX = Math.min(zonePos1.getX(), zonePos2.getX());
        int maxX = Math.max(zonePos1.getX(), zonePos2.getX());
        int minZ = Math.min(zonePos1.getZ(), zonePos2.getZ());
        int maxZ = Math.max(zonePos1.getZ(), zonePos2.getZ());
        return pos.getX() >= minX && pos.getX() <= maxX
                && pos.getZ() >= minZ && pos.getZ() <= maxZ;
    }

    private boolean isInsideZoneXZ(double x, double z, double margin) {
        if (!hasZone()) return true;
        int minX = Math.min(zonePos1.getX(), zonePos2.getX());
        int maxX = Math.max(zonePos1.getX(), zonePos2.getX());
        int minZ = Math.min(zonePos1.getZ(), zonePos2.getZ());
        int maxZ = Math.max(zonePos1.getZ(), zonePos2.getZ());
        return x >= minX + margin && x <= maxX + 1.0 - margin
                && z >= minZ + margin && z <= maxZ + 1.0 - margin;
    }

    private Vec3d getZoneCenter(double y) {
        int minX = Math.min(zonePos1.getX(), zonePos2.getX());
        int maxX = Math.max(zonePos1.getX(), zonePos2.getX());
        int minZ = Math.min(zonePos1.getZ(), zonePos2.getZ());
        int maxZ = Math.max(zonePos1.getZ(), zonePos2.getZ());
        return new Vec3d((minX + maxX + 1) / 2.0, y, (minZ + maxZ + 1) / 2.0);
    }

    private void onClientTick(MinecraftClient client) {
        if (client.player == null || client.world == null || client.interactionManager == null) {
            welcomed = false;
            return;
        }

        if (!welcomed) {
            welcomed = true;
            client.player.sendMessage(Text.literal("§b[DiamentBot] §fZaładowany! §bF7 §f= start/stop | §b/dpos1 /dpos2 §f= strefa | §b/dlogout §f= auto-log (≤" + (int) AUTO_LOGOUT_RADIUS + "m) | Surowce: §b" + SELECTED_RESOURCES), false);
        }

        while (diamondToggleKey.wasPressed()) {
            if (!DIAMOND_MINER_ENABLED) {
                sendActionBar(client, "DiamentBot jest wyłączony w konfiguracji.");
            } else if (!diamondRunning) {
                diamondRunning = true;
                diamondMinedCount = 0;
                diamondScanCooldown = 0;
                lockedTarget = null;
                timedTarget = null;
                targetAttemptTicks = 0;
                timedDropUuid = null;
                dropAttemptTicks = 0;
                activeDigPos = null;
                diamondBreakProgress.clear();
                packetStartTicks.clear();
                skippedTargets.clear();
                skippedDrops.clear();
                sendActionBar(client, "DiamentBot START (" + DIAMOND_SPEED_MODE.toUpperCase() + ")"
                        + (hasZone() ? " — strefa aktywna!" : " — brak strefy (/dpos1, /dpos2)"));
            } else {
                stopDiamondBot(client, "DiamentBot ZATRZYMANY. Wykopano: " + diamondMinedCount);
            }
        }

        if (!diamondRunning) return;

        tickDiamondMiner(client, client.player, client.world);
    }

    private void stopDiamondBot(MinecraftClient client, String message) {
        if (client.getNetworkHandler() != null && client.player != null && !diamondBreakProgress.isEmpty()) {
            for (BlockPos p : diamondBreakProgress.keySet()) {
                Direction face = getBestHitFace(client.player, p);
                client.getNetworkHandler().sendPacket(new PlayerActionC2SPacket(
                        PlayerActionC2SPacket.Action.ABORT_DESTROY_BLOCK, p, face));
            }
        }
        diamondBreakProgress.clear();
        packetStartTicks.clear();
        skippedTargets.clear();
        skippedDrops.clear();
        lockedTarget = null;
        timedTarget = null;
        targetAttemptTicks = 0;
        timedDropUuid = null;
        dropAttemptTicks = 0;
        diamondRunning = false;
        releaseAttackKey(client);
        stopMining(client);
        resetMovementKeys(client);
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

    private void tickDiamondMiner(MinecraftClient client, ClientPlayerEntity player, ClientWorld world) {
        if (autoLogoutEnabled && checkPlayerAutoLogout(client, player, world)) {
            return;
        }

        if (STOP_ON_FULL_INVENTORY && !hasDiamondInventorySpace(player)) {
            stopDiamondBot(client, "Pełne EQ! Wpisano /spawn i wyłączono bota. Wykopano: " + diamondMinedCount);
            if (client.getNetworkHandler() != null) {
                client.getNetworkHandler().sendChatCommand("spawn");
            }
            return;
        }

        int pickaxeStatus = equipBestPickaxe(client);
        if (pickaxeStatus == 0) {
            stopDiamondBot(client, "Brak żelaznego/diamentowego/netherite kilofa (wyr. > " + MIN_PICKAXE_DURABILITY + ")!");
            return;
        }
        if (pickaxeStatus == 2) {
            releaseAttackKey(client);
            return;
        }

        // Jeśli gracz znalazł się poza wyznaczoną strefą — wróć do środka strefy
        if (hasZone() && !isInsideZoneXZ(player.getBlockPos())) {
            releaseAttackKey(client);
            stopMining(client);
            lockedTarget = null;
            Vec3d center = getZoneCenter(player.getY());
            smoothLookAtHorizontal(player, center, 20.0f);
            client.options.forwardKey.setPressed(true);
            client.options.jumpKey.setPressed(player.horizontalCollision);
            if (player.age % 10 == 0) {
                sendActionBar(client, "Wracam do wyznaczonej strefy...");
            }
            return;
        }

        if (DIAMOND_SPEED_MODE.equals("hold")) {
            tickDiamondHoldKey(client, player, world);
            return;
        }

        if (lockedTarget == null && activeDigPos == null && diamondBreakProgress.isEmpty() && diamondScanCooldown > 0) {
            diamondScanCooldown--;
            return;
        }

        if (DIAMOND_SPEED_MODE.equals("packet") || DIAMOND_SPEED_MODE.equals("turbo")) {
            int maxParallel = DIAMOND_SPEED_MODE.equals("packet") ? DIAMOND_PARALLEL_LIMIT : 1;
            tickDiamondFastPackets(client, player, world, maxParallel);
            return;
        }

        // Tryb NORMALNY (vanilla)
        tickDiamondHoldKey(client, player, world);
    }

    /**
     * Tryb AFK bezpieczny dla anty-cheatu:
     * - Nie wysyła żadnych ręcznych pakietów niszczenia bloków!
     * - Namierza jeden blok diamentu i TRZYMA cały czas lewy przycisk myszy (attackKey)
     *   aż blok faktycznie zostanie wykopany, potem od razu bierze następny.
     */
    private void tickDiamondHoldKey(MinecraftClient client, ClientPlayerEntity player, ClientWorld world) {
        // Sprawdź, czy obecnie zablokowany blok nadal jest celem w strefie (i nie jest pod nami gdy stoimy na bedrocku)
        if (lockedTarget != null) {
            BlockState lockedState = world.getBlockState(lockedTarget);
            if (!isDiamondTarget(lockedState)) {
                diamondMinedCount++;
                lockedTarget = null;
                timedTarget = null;
                targetAttemptTicks = 0;
                diamondScanCooldown = 0;
            } else if (!isInsideZoneXZ(lockedTarget)
                    || (DIAMOND_AVOID_LAVA && hasLavaNeighbor(world, lockedTarget))
                    || (isStandingOnBedrock(world, player) && lockedTarget.getY() < player.getBlockY())) {
                releaseAttackKey(client);
                lockedTarget = null;
                timedTarget = null;
                targetAttemptTicks = 0;
            }
        }

        // Jeśli nie mamy zablokowanego celu — najpierw zbierz leżące obok itemy, potem kop następny blok
        if (lockedTarget == null) {
            if (tryCollectNearbyDrop(client, player, world, Math.max(6.0, DIAMOND_RADIUS))) {
                return;
            }
            if (diamondScanCooldown > 0) {
                diamondScanCooldown--;
                releaseAttackKey(client);
                return;
            }
            List<BlockPos> targets = findDiamondTargets(world, player);
            if (targets.isEmpty()) {
                releaseAttackKey(client);
                handleNoDiamondsFound(client, player, world);
                return;
            }
            lockedTarget = targets.get(0);
            timedTarget = lockedTarget;
            targetAttemptTicks = 0;
        }

        // Limit 15s na wykopanie jednego celu — jeśli się nie udało, pomiń go i kop inny
        if (lockedTarget.equals(timedTarget)) {
            targetAttemptTicks++;
            if (targetAttemptTicks >= TARGET_TIMEOUT_TICKS) {
                skippedTargets.put(lockedTarget, player.age + SKIP_COOLDOWN_TICKS);
                releaseAttackKey(client);
                stopMining(client);
                lockedTarget = null;
                timedTarget = null;
                targetAttemptTicks = 0;
                diamondScanCooldown = 0;
                sendActionBar(client, "Nie wykopano przez 15s — zmieniam cel!");
                return;
            }
        } else {
            timedTarget = lockedTarget;
            targetAttemptTicks = 0;
        }

        Vec3d aimPoint = Vec3d.ofCenter(lockedTarget);
        double dist = player.getEyePos().distanceTo(aimPoint);

        if (dist <= 4.4) {
            resetMovementKeys(client);
            smoothLookAt(player, aimPoint, 32.0f, 26.0f);
            // Trzymamy cały czas przycisk kopania dopiero gdy celownik jest na bloku diamentu
            if (isAimedAt(player, aimPoint, 18.0f)) {
                client.options.attackKey.setPressed(true);
            } else {
                releaseAttackKey(client);
            }

            if (player.age % 6 == 0) {
                sendActionBar(client, "Kopię AFK (trzymam LPM) | Wykopano: " + diamondMinedCount
                        + (hasZone() ? " | Strefa OK" : ""));
            }
            return;
        }

        // Cel jest dalej niż 4.4 kratki — puść LPM i podejdź (nie wychodząc poza strefę)
        releaseAttackKey(client);
        walkOrWaitForDiamond(client, player, lockedTarget, aimPoint, dist);
    }

    private void tickDiamondFastPackets(MinecraftClient client, ClientPlayerEntity player, ClientWorld world, int maxParallel) {
        if (client.getNetworkHandler() == null) return;

        Iterator<Map.Entry<BlockPos, Float>> it = diamondBreakProgress.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<BlockPos, Float> entry = it.next();
            BlockPos p = entry.getKey();
            int startTick = packetStartTicks.getOrDefault(p, player.age);
            if (!isDiamondTarget(world.getBlockState(p))) {
                diamondMinedCount++;
                packetStartTicks.remove(p);
                it.remove();
            } else if (!isInsideZoneXZ(p)
                    || (isStandingOnBedrock(world, player) && p.getY() < player.getBlockY())
                    || player.getEyePos().distanceTo(Vec3d.ofCenter(p)) > 4.55) {
                Direction face = getBestHitFace(player, p);
                client.getNetworkHandler().sendPacket(new PlayerActionC2SPacket(
                        PlayerActionC2SPacket.Action.ABORT_DESTROY_BLOCK, p, face));
                packetStartTicks.remove(p);
                it.remove();
            } else if (player.age - startTick >= TARGET_TIMEOUT_TICKS) {
                Direction face = getBestHitFace(player, p);
                client.getNetworkHandler().sendPacket(new PlayerActionC2SPacket(
                        PlayerActionC2SPacket.Action.ABORT_DESTROY_BLOCK, p, face));
                skippedTargets.put(p, player.age + SKIP_COOLDOWN_TICKS);
                packetStartTicks.remove(p);
                it.remove();
            }
        }

        if (diamondBreakProgress.isEmpty() && tryCollectNearbyDrop(client, player, world, Math.max(6.0, DIAMOND_RADIUS))) {
            return;
        }

        List<BlockPos> targets = findDiamondTargets(world, player);
        if (targets.isEmpty() && diamondBreakProgress.isEmpty()) {
            handleNoDiamondsFound(client, player, world);
            return;
        }

        int inRangeCount = 0;
        for (BlockPos pos : targets) {
            double d = player.getEyePos().distanceTo(Vec3d.ofCenter(pos));
            if (d > 4.5) continue;
            inRangeCount++;
            if (!diamondBreakProgress.containsKey(pos) && diamondBreakProgress.size() < maxParallel) {
                Direction face = getBestHitFace(player, pos);
                client.getNetworkHandler().sendPacket(new PlayerActionC2SPacket(
                        PlayerActionC2SPacket.Action.START_DESTROY_BLOCK, pos, face));
                diamondBreakProgress.put(pos, 0.0f);
                packetStartTicks.put(pos, player.age);
            }
        }

        if (!diamondBreakProgress.isEmpty()) {
            resetMovementKeys(client);
            BlockPos lookTarget = diamondBreakProgress.keySet().iterator().next();
            smoothLookAt(player, Vec3d.ofCenter(lookTarget), 35.0f, 30.0f);
            player.swingHand(Hand.MAIN_HAND);

            List<BlockPos> finished = new ArrayList<>();
            for (Map.Entry<BlockPos, Float> entry : new ArrayList<>(diamondBreakProgress.entrySet())) {
                BlockPos pos = entry.getKey();
                BlockState state = world.getBlockState(pos);
                if (!isDiamondTarget(state)) {
                    finished.add(pos);
                    diamondMinedCount++;
                    continue;
                }
                float delta = state.calcBlockBreakingDelta(player, world, pos);
                float nextProg = entry.getValue() + delta;
                if (nextProg >= 1.0f) {
                    Direction face = getBestHitFace(player, pos);
                    client.getNetworkHandler().sendPacket(new PlayerActionC2SPacket(
                            PlayerActionC2SPacket.Action.STOP_DESTROY_BLOCK, pos, face));
                    finished.add(pos);
                    diamondMinedCount++;
                    diamondScanCooldown = 0;
                } else {
                    diamondBreakProgress.put(pos, nextProg);
                }
            }
            for (BlockPos done : finished) {
                diamondBreakProgress.remove(done);
                packetStartTicks.remove(done);
            }

            if (player.age % 4 == 0) {
                sendActionBar(client, "DIAMENTY (" + DIAMOND_SPEED_MODE.toUpperCase() + ") — naraz: "
                        + Math.max(1, diamondBreakProgress.size()) + " | W zasięgu: " + inRangeCount + " | Wykopano: " + diamondMinedCount);
            }
            return;
        }

        if (!targets.isEmpty()) {
            BlockPos closest = targets.get(0);
            Vec3d center = Vec3d.ofCenter(closest);
            double dist = player.getEyePos().distanceTo(center);
            walkOrWaitForDiamond(client, player, closest, center, dist);
        }
    }

    private void handleNoDiamondsFound(MinecraftClient client, ClientPlayerEntity player, ClientWorld world) {
        releaseAttackKey(client);
        stopMining(client);
        if (tryCollectNearbyDrop(client, player, world, Math.max(6.0, DIAMOND_RADIUS))) {
            return;
        }
        resetMovementKeys(client);
        if (!DIAMOND_LOOP) {
            stopDiamondBot(client, "Wszystkie wybrane surowce wykopane! Razem: " + diamondMinedCount);
            return;
        }
        diamondScanCooldown = 3;
        if (player.age % 20 == 0) {
            sendActionBar(client, "Czekam na surowce" + (hasZone() ? " w strefie" : " (promień " + DIAMOND_RADIUS + ")")
                    + " | Wykopano: " + diamondMinedCount);
        }
    }

    private void walkOrWaitForDiamond(MinecraftClient client, ClientPlayerEntity player, BlockPos closest, Vec3d center, double dist) {
        if (DIAMOND_AUTO_WALK && isInsideZoneXZ(closest)) {
            walkTowardSafe(client, player, center, closest.getY() > player.getY() + 0.4 || player.horizontalCollision);
            if (player.age % 10 == 0) {
                sendActionBar(client, "Podchodzę do surowca (" + String.format("%.1f", dist) + " m) | Wykopano: " + diamondMinedCount);
            }
            return;
        }
        resetMovementKeys(client);
        if (!DIAMOND_LOOP) {
            stopDiamondBot(client, "Koniec diamentów w zasięgu. Wykopano: " + diamondMinedCount);
            return;
        }
        lockedTarget = null;
        diamondScanCooldown = 4;
    }

    private boolean isStandingOnBedrock(ClientWorld world, ClientPlayerEntity player) {
        return world.getBlockState(player.getBlockPos().down()).isOf(Blocks.BEDROCK);
    }

    private List<BlockPos> findDiamondTargets(ClientWorld world, ClientPlayerEntity player) {
        skippedTargets.entrySet().removeIf(e -> player.age >= e.getValue());

        List<BlockPos> found = new ArrayList<>();
        BlockPos origin = player.getBlockPos();
        Vec3d eyes = player.getEyePos();
        int r = DIAMOND_RADIUS;
        boolean onBedrock = isStandingOnBedrock(world, player);

        for (int dx = -r; dx <= r; dx++) {
            for (int dy = -r; dy <= r; dy++) {
                for (int dz = -r; dz <= r; dz++) {
                    BlockPos p = origin.add(dx, dy, dz);
                    if (onBedrock && p.getY() < origin.getY()) continue;
                    if (skippedTargets.containsKey(p)) continue;
                    if (!isInsideZoneXZ(p)) continue;
                    if (!isDiamondTarget(world.getBlockState(p))) continue;
                    if (DIAMOND_AVOID_LAVA && hasLavaNeighbor(world, p)) continue;
                    found.add(p);
                }
            }
        }

        found.sort(Comparator.comparingDouble(p -> eyes.squaredDistanceTo(Vec3d.ofCenter(p))));
        return found;
    }

    private boolean isDiamondTarget(BlockState state) {
        if (DIAMOND_MINE_BLOCKS && (state.isOf(Blocks.DIAMOND_BLOCK) || state.isOf(Blocks.EMERALD_BLOCK) || state.isOf(Blocks.GOLD_BLOCK) || state.isOf(Blocks.RAW_GOLD_BLOCK) || state.isOf(Blocks.IRON_BLOCK) || state.isOf(Blocks.RAW_IRON_BLOCK) || state.isOf(Blocks.COPPER_BLOCK) || state.isOf(Blocks.RAW_COPPER_BLOCK) || state.isOf(Blocks.COAL_BLOCK) || state.isOf(Blocks.REDSTONE_BLOCK) || state.isOf(Blocks.LAPIS_BLOCK) || state.isOf(Blocks.NETHERITE_BLOCK) || state.isOf(Blocks.QUARTZ_BLOCK))) {
            return true;
        }
        if (DIAMOND_MINE_ORES && (state.isOf(Blocks.DIAMOND_ORE) || state.isOf(Blocks.DEEPSLATE_DIAMOND_ORE) || state.isOf(Blocks.EMERALD_ORE) || state.isOf(Blocks.DEEPSLATE_EMERALD_ORE) || state.isOf(Blocks.GOLD_ORE) || state.isOf(Blocks.DEEPSLATE_GOLD_ORE) || state.isOf(Blocks.NETHER_GOLD_ORE) || state.isOf(Blocks.IRON_ORE) || state.isOf(Blocks.DEEPSLATE_IRON_ORE) || state.isOf(Blocks.COPPER_ORE) || state.isOf(Blocks.DEEPSLATE_COPPER_ORE) || state.isOf(Blocks.COAL_ORE) || state.isOf(Blocks.DEEPSLATE_COAL_ORE) || state.isOf(Blocks.REDSTONE_ORE) || state.isOf(Blocks.DEEPSLATE_REDSTONE_ORE) || state.isOf(Blocks.LAPIS_ORE) || state.isOf(Blocks.DEEPSLATE_LAPIS_ORE) || state.isOf(Blocks.ANCIENT_DEBRIS) || state.isOf(Blocks.NETHER_QUARTZ_ORE))) {
            return true;
        }
        return false;
    }

    private boolean isTargetDropItem(ItemStack stack) {
        return stack.isOf(Items.DIAMOND) || stack.isOf(Items.DIAMOND_BLOCK) || stack.isOf(Items.DIAMOND_ORE) || stack.isOf(Items.DEEPSLATE_DIAMOND_ORE) || stack.isOf(Items.EMERALD) || stack.isOf(Items.EMERALD_BLOCK) || stack.isOf(Items.EMERALD_ORE) || stack.isOf(Items.DEEPSLATE_EMERALD_ORE) || stack.isOf(Items.RAW_GOLD) || stack.isOf(Items.GOLD_INGOT) || stack.isOf(Items.GOLD_NUGGET) || stack.isOf(Items.GOLD_BLOCK) || stack.isOf(Items.RAW_GOLD_BLOCK) || stack.isOf(Items.GOLD_ORE) || stack.isOf(Items.DEEPSLATE_GOLD_ORE) || stack.isOf(Items.NETHER_GOLD_ORE) || stack.isOf(Items.RAW_IRON) || stack.isOf(Items.IRON_INGOT) || stack.isOf(Items.IRON_BLOCK) || stack.isOf(Items.RAW_IRON_BLOCK) || stack.isOf(Items.IRON_ORE) || stack.isOf(Items.DEEPSLATE_IRON_ORE) || stack.isOf(Items.RAW_COPPER) || stack.isOf(Items.COPPER_INGOT) || stack.isOf(Items.COPPER_BLOCK) || stack.isOf(Items.RAW_COPPER_BLOCK) || stack.isOf(Items.COPPER_ORE) || stack.isOf(Items.DEEPSLATE_COPPER_ORE) || stack.isOf(Items.COAL) || stack.isOf(Items.COAL_BLOCK) || stack.isOf(Items.COAL_ORE) || stack.isOf(Items.DEEPSLATE_COAL_ORE) || stack.isOf(Items.REDSTONE) || stack.isOf(Items.REDSTONE_BLOCK) || stack.isOf(Items.REDSTONE_ORE) || stack.isOf(Items.DEEPSLATE_REDSTONE_ORE) || stack.isOf(Items.LAPIS_LAZULI) || stack.isOf(Items.LAPIS_BLOCK) || stack.isOf(Items.LAPIS_ORE) || stack.isOf(Items.DEEPSLATE_LAPIS_ORE) || stack.isOf(Items.NETHERITE_BLOCK) || stack.isOf(Items.ANCIENT_DEBRIS) || stack.isOf(Items.NETHERITE_SCRAP) || stack.isOf(Items.NETHERITE_INGOT) || stack.isOf(Items.QUARTZ) || stack.isOf(Items.QUARTZ_BLOCK) || stack.isOf(Items.NETHER_QUARTZ_ORE);
    }

    private boolean hasLavaNeighbor(ClientWorld world, BlockPos pos) {
        for (Direction dir : Direction.values()) {
            if (world.getBlockState(pos.offset(dir)).isOf(Blocks.LAVA)) {
                return true;
            }
        }
        return false;
    }

    private boolean tryCollectNearbyDrop(MinecraftClient client, ClientPlayerEntity player, ClientWorld world, double maxDist) {
        if (!COLLECT_DROPS) return false;
        skippedDrops.entrySet().removeIf(e -> player.age >= e.getValue());

        ItemEntity drop = findNearestDiamondDrop(world, player);
        if (drop == null) {
            timedDropUuid = null;
            dropAttemptTicks = 0;
            return false;
        }

        Vec3d dropPos = drop.getPos();
        double dist = player.getPos().distanceTo(dropPos);
        if (dist <= 0.65 || dist > maxDist || !isInsideZoneXZ(drop.getBlockPos())) {
            timedDropUuid = null;
            dropAttemptTicks = 0;
            return false;
        }

        UUID dropId = drop.getUuid();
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

        releaseAttackKey(client);
        stopMining(client);
        walkTowardSafe(client, player, dropPos, dropPos.y > player.getY() + 0.5 || player.horizontalCollision);
        if (player.age % 10 == 0) {
            sendActionBar(client, "Zbieram itemy (" + String.format("%.1f", dist) + " m) | Wykopano: " + diamondMinedCount);
        }
        return true;
    }

    private ItemEntity findNearestDiamondDrop(ClientWorld world, ClientPlayerEntity player) {
        Box searchBox = new Box(player.getBlockPos()).expand(Math.max(6.0, DIAMOND_RADIUS), 4.0, Math.max(6.0, DIAMOND_RADIUS));
        ItemEntity best = null;
        double bestDist = Double.MAX_VALUE;
        for (Entity entity : world.getOtherEntities(player, searchBox)) {
            if (!(entity instanceof ItemEntity itemEntity)) continue;
            if (skippedDrops.containsKey(itemEntity.getUuid())) continue;
            if (!isInsideZoneXZ(itemEntity.getBlockPos())) continue;
            double d = player.squaredDistanceTo(itemEntity);
            if (d < bestDist) {
                bestDist = d;
                best = itemEntity;
            }
        }
        return best;
    }

    private boolean hasDiamondInventorySpace(ClientPlayerEntity player) {
        for (int i = 0; i < 36; i++) {
            ItemStack stack = player.getInventory().getStack(i);
            if (stack.isEmpty()) return true;
            if (isTargetDropItem(stack) && stack.getCount() < stack.getMaxCount()) {
                return true;
            }
        }
        return false;
    }

    /**
     * @return 0 = brak kilofa, 1 = kilof już w ręku, 2 = przełączono kilof (poczekaj 1 tick)
     */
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
        return 99;
    }

    private void releaseAttackKey(MinecraftClient client) {
        client.options.attackKey.setPressed(false);
    }

    private void stopMining(MinecraftClient client) {
        if (activeDigPos != null && client.interactionManager != null) {
            client.interactionManager.cancelBlockBreaking();
        }
        activeDigPos = null;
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

    private void walkTowardSafe(MinecraftClient client, ClientPlayerEntity player, Vec3d target, boolean jump) {
        smoothLookAtHorizontal(player, target, 24.0f);

        if (hasZone()) {
            double dx = target.x - player.getX();
            double dz = target.z - player.getZ();
            double len = Math.sqrt(dx * dx + dz * dz);
            if (len > 0.001) {
                double nextX = player.getX() + (dx / len) * 0.55;
                double nextZ = player.getZ() + (dz / len) * 0.55;
                if (!isInsideZoneXZ(nextX, nextZ, 0.2)) {
                    resetMovementKeys(client);
                    return;
                }
            }
        }

        client.options.forwardKey.setPressed(true);
        client.options.jumpKey.setPressed(jump);
    }

    private void resetMovementKeys(MinecraftClient client) {
        client.options.forwardKey.setPressed(false);
        client.options.jumpKey.setPressed(false);
    }

    private void smoothLookAtHorizontal(ClientPlayerEntity player, Vec3d target, float maxYawStep) {
        Vec3d eyes = player.getEyePos();
        double dx = target.x - eyes.x;
        double dz = target.z - eyes.z;
        float desiredYaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
        float deltaYaw = MathHelper.wrapDegrees(desiredYaw - player.getYaw());
        player.setYaw(player.getYaw() + MathHelper.clamp(deltaYaw, -maxYawStep, maxYawStep));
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
