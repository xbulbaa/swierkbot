package pl.swierkbot;

import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.client.MinecraftClient;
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
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import org.lwjgl.glfw.GLFW;

import java.util.*;

/**
 * ŚwierkBot — Mod kliencki Fabric dla Minecraft Java Edition (1.21.8)
 * Układ sadzenia: 2x2 (4 sadzonki = wielki świerk)
 * Klawisz włączania/wyłączania: F6 (działa bez LAN)
 *
 * Funkcje:
 *  1. Zatrzymuje się, gdy zabraknie miejsca w EQ (opcja STOP_ON_FULL_INVENTORY)
 *  2. Szuka sadzonki świerku (SPRUCE_SAPLING) w całym EQ (36 slotów)
 *  3. Sadzi układ 2x2, czyszcząc przeszkadzające liście
 *  4. Szuka mączki kostnej (BONE_MEAL) i aktywuje na sadzonkach
 *  5. Dobiera siekierę z zapasem wytrzymałości i ścina cały pień aż do czubka
 *  6. Zbiera wypadające sadzonki oraz drewno świerkowe i wraca do punktu startu
 */
public class SwierkModClient implements ClientModInitializer {

    private static final boolean USE_BONEMEAL = true;
    private static final int MAX_BONEMEAL_CLICKS = 12;
    private static final int ACTION_DELAY_TICKS = 5;
    private static final int NATURAL_WAIT_TICKS = 1200;
    private static final int MIN_AXE_DURABILITY = 10;
    private static final int MAX_TREE_HEIGHT = 32;
    private static final boolean AUTO_CLIMB_TRUNK = true;
    private static final boolean COLLECT_DROPS = true;
    private static final double DROP_COLLECT_RADIUS = 7.0;
    private static final boolean STOP_ON_FULL_INVENTORY = true;
    private static final boolean LOOP_FOREVER = true;
    private static final String AXE_PREFERENCE = "best";

    // Ustawienia DiamentBot (szybkie kopanie rud diamentu)
    private static final boolean DIAMOND_MINER_ENABLED = true;
    private static final int DIAMOND_RADIUS = 10;
    private static final boolean DIAMOND_AUTO_WALK = true;
    private static final boolean DIAMOND_AVOID_LAVA = false;
    private static final boolean DIAMOND_LOOP = true;
    private static final String DIAMOND_SPEED_MODE = "turbo";
    private static final int DIAMOND_PARALLEL_LIMIT = 16;
    private static final boolean DIAMOND_MINE_BLOCKS = true;
    private static final boolean DIAMOND_MINE_ORES = true;

    private static final int[][] PLOT_OFFSETS = {
            {0, 0}
    };

    private static final int[][] SAPLING_CELLS = {
            {0, 0}, {1, 0}, {0, 1}, {1, 1}
    };

    // Kolejnosc naroznikow w pniu 2x2 tworzaca spiralne schodki (zgodna ze wskazowkami zegara)
    private static final int[][] SPIRAL_RING = {
            {0, 0}, {1, 0}, {1, 1}, {0, 1}
    };

    private enum Phase {
        IDLE,
        FIND_SAPLING,
        PLANT,
        BONEMEAL,
        WAIT_GROWTH,
        FIND_AXE,
        CLIMB_SPIRAL_UP,
        CHOP_SPIRAL_DOWN,
        CHOP_GROUND,
        COLLECT_DROPS,
        RETURN_HOME
    }

    private static KeyBinding toggleKey;
    private static KeyBinding diamondToggleKey;
    private static boolean running = false;
    private static boolean diamondRunning = false;
    private static int diamondMinedCount = 0;
    private static int diamondScanCooldown = 0;
    private static final Map<BlockPos, Float> diamondBreakProgress = new HashMap<>();
    private static Phase phase = Phase.IDLE;
    private static BlockPos homePos = null;
    private static BlockPos farmOrigin = null;
    private static int currentPlotIdx = 0;
    private static int currentCellIdx = 0;
    private static int bonemealClicks = 0;
    private static int cooldownTicks = 0;
    private static int waitTimerTicks = 0;
    private static int collectTimerTicks = 0;
    private static int returnTimerTicks = 0;
    private static int climbTicks = 0;
    private static int spiralStep = 0;
    private static int spiralStartOffset = 0;
    private static int treeTopY = 0;
    private static BlockPos activeDigPos = null;
    private static final Deque<BlockPos> chopQueue = new ArrayDeque<>();

    @Override
    public void onInitializeClient() {
        toggleKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.swierkbot.toggle",
                InputUtil.Type.KEYSYM,
                GLFW.GLFW_KEY_F6,
                "category.swierkbot"
        ));
        diamondToggleKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.swierkbot.diamond_toggle",
                InputUtil.Type.KEYSYM,
                GLFW.GLFW_KEY_H,
                "category.swierkbot"
        ));

        ClientTickEvents.END_CLIENT_TICK.register(this::onClientTick);
    }

    private void onClientTick(MinecraftClient client) {
        if (client.player == null || client.world == null || client.interactionManager == null) {
            return;
        }

        while (diamondToggleKey.wasPressed()) {
            if (!DIAMOND_MINER_ENABLED) {
                sendActionBar(client, "DiamentBot jest wyłączony w konfiguracji.");
            } else if (!diamondRunning) {
                if (running) {
                    stopBot(client, "Przełączono na DiamentBot.");
                }
                diamondRunning = true;
                diamondMinedCount = 0;
                diamondScanCooldown = 0;
                activeDigPos = null;
                sendActionBar(client, "DiamentBot START — kopię wszystkie diamenty (promień " + DIAMOND_RADIUS + ")!");
            } else {
                stopDiamondBot(client, "DiamentBot ZATRZYMANY. Wykopano: " + diamondMinedCount);
            }
        }

        while (toggleKey.wasPressed()) {
            if (!running) {
                if (diamondRunning) {
                    stopDiamondBot(client, "Przełączono na ŚwierkBot.");
                }
                running = true;
                homePos = client.player.getBlockPos();
                Direction facing = client.player.getHorizontalFacing();
                farmOrigin = homePos.offset(facing, 2);
                currentPlotIdx = 0;
                currentCellIdx = 0;
                bonemealClicks = 0;
                waitTimerTicks = 0;
                collectTimerTicks = 0;
                returnTimerTicks = 0;
                climbTicks = 0;
                spiralStep = 0;
                spiralStartOffset = 0;
                treeTopY = 0;
                chopQueue.clear();
                activeDigPos = null;
                phase = Phase.FIND_SAPLING;
                sendActionBar(client, "ŚwierkBot START (2x2) — cel: "
                        + farmOrigin.getX() + ", " + farmOrigin.getY() + ", " + farmOrigin.getZ());
            } else {
                stopBot(client, "ŚwierkBot ZATRZYMANY.");
            }
        }

        if (diamondRunning) {
            tickDiamondMiner(client, client.player, client.world);
            return;
        }

        if (!running) return;

        ClientPlayerEntity player = client.player;
        ClientWorld world = client.world;

        // Ochrona przed przepełnieniem ekwipunku
        if (STOP_ON_FULL_INVENTORY && !hasInventorySpace(player)) {
            stopBot(client, "Brak miejsca w EQ — zatrzymano ŚwierkBot.");
            return;
        }

        if (cooldownTicks > 0) {
            cooldownTicks--;
            return;
        }

        BlockPos plotOrigin = getActivePlotOrigin();

        switch (phase) {
            case FIND_SAPLING -> {
                resetMovementKeys(client);
                if (countItem(player, Items.SPRUCE_SAPLING) < 4) {
                    stopBot(client, "Za mało sadzonek świerku w EQ (potrzeba min. 4).");
                    return;
                }
                if (!equipItemFromInventory(client, Items.SPRUCE_SAPLING)) {
                    stopBot(client, "Nie udało się przenieść sadzonki świerku do ręki.");
                    return;
                }
                currentCellIdx = 0;
                phase = Phase.PLANT;
                sendActionBar(client, "Sadzę świerk (2x2)...");
            }

            case PLANT -> {
                if (isTreeGrown(world, plotOrigin)) {
                    phase = Phase.FIND_AXE;
                    return;
                }
                if (currentCellIdx >= SAPLING_CELLS.length) {
                    bonemealClicks = 0;
                    waitTimerTicks = 0;
                    phase = USE_BONEMEAL ? Phase.BONEMEAL : Phase.WAIT_GROWTH;
                    return;
                }

                int[] cell = SAPLING_CELLS[currentCellIdx];
                BlockPos target = plotOrigin.add(cell[0], 0, cell[1]);
                BlockState state = world.getBlockState(target);

                if (state.isOf(Blocks.SPRUCE_SAPLING) || state.isOf(Blocks.SPRUCE_LOG)) {
                    currentCellIdx++;
                    return;
                }

                // Usuń przeszkadzające liście lub niską trawę w miejscu sadzonki
                if (!state.isAir() && !state.isReplaceable()) {
                    if (state.isOf(Blocks.SPRUCE_LEAVES)) {
                        mineBlock(client, player, target);
                        return;
                    }
                    currentCellIdx++;
                    return;
                }

                BlockPos ground = target.down();
                if (!isValidSoil(world.getBlockState(ground))) {
                    sendActionBar(client, "Podłoże musi być ziemią, trawą, podzolem lub mchem.");
                    currentCellIdx++;
                    cooldownTicks = ACTION_DELAY_TICKS;
                    return;
                }

                // Podejdź bliżej jeśli działka 4x4 jest poza zasięgiem ręki
                if (player.getEyePos().distanceTo(Vec3d.ofCenter(ground)) > 4.4) {
                    walkToward(client, player, Vec3d.ofCenter(target), false);
                    return;
                }
                resetMovementKeys(client);

                if (!equipItemFromInventory(client, Items.SPRUCE_SAPLING)) {
                    stopBot(client, "Skończyły się sadzonki świerku w EQ.");
                    return;
                }

                lookAt(player, Vec3d.ofCenter(ground).add(0, 0.5, 0));
                BlockHitResult hit = new BlockHitResult(
                        new Vec3d(ground.getX() + 0.5, ground.getY() + 1.0, ground.getZ() + 0.5),
                        Direction.UP,
                        ground,
                        false
                );
                client.interactionManager.interactBlock(player, Hand.MAIN_HAND, hit);
                player.swingHand(Hand.MAIN_HAND);
                currentCellIdx++;
                cooldownTicks = ACTION_DELAY_TICKS;
            }

            case BONEMEAL -> {
                resetMovementKeys(client);
                if (isTreeGrown(world, plotOrigin)) {
                    sendActionBar(client, "Świerk urósł! Szukam siekiery w EQ...");
                    phase = Phase.FIND_AXE;
                    return;
                }

                if (bonemealClicks >= MAX_BONEMEAL_CLICKS) {
                    sendActionBar(client, "Limit mączki osiągnięty — czekam na wzrost...");
                    waitTimerTicks = 0;
                    phase = Phase.WAIT_GROWTH;
                    return;
                }

                if (!equipItemFromInventory(client, Items.BONE_MEAL)) {
                    sendActionBar(client, "Brak mączki kostnej — czekam na naturalny wzrost...");
                    waitTimerTicks = 0;
                    phase = Phase.WAIT_GROWTH;
                    return;
                }

                BlockPos saplingPos = findPlantedSapling(world, plotOrigin);
                if (saplingPos == null) {
                    phase = isTreeGrown(world, plotOrigin) ? Phase.FIND_AXE : Phase.FIND_SAPLING;
                    return;
                }

                lookAt(player, Vec3d.ofCenter(saplingPos));
                BlockHitResult hit = new BlockHitResult(
                        Vec3d.ofCenter(saplingPos),
                        Direction.UP,
                        saplingPos,
                        false
                );
                client.interactionManager.interactBlock(player, Hand.MAIN_HAND, hit);
                player.swingHand(Hand.MAIN_HAND);
                bonemealClicks++;
                sendActionBar(client, "Mączka kostna: " + bonemealClicks + "/" + MAX_BONEMEAL_CLICKS);
                cooldownTicks = ACTION_DELAY_TICKS;
            }

            case WAIT_GROWTH -> {
                resetMovementKeys(client);
                if (isTreeGrown(world, plotOrigin)) {
                    sendActionBar(client, "Świerk urósł! Szukam siekiery w EQ...");
                    phase = Phase.FIND_AXE;
                    return;
                }
                waitTimerTicks++;
                if (waitTimerTicks % 20 == 0) {
                    sendActionBar(client, "Czekam na wyrośnięcie świerku (" + (waitTimerTicks / 20) + " s)...");
                }
                if (waitTimerTicks >= NATURAL_WAIT_TICKS) {
                    waitTimerTicks = 0;
                    bonemealClicks = 0;
                    phase = USE_BONEMEAL ? Phase.BONEMEAL : Phase.WAIT_GROWTH;
                }
            }

            case FIND_AXE -> {
                resetMovementKeys(client);
                if (!equipBestAxe(client)) {
                    stopBot(client, "Brak sprawnej siekiery w EQ (zapas wyr. > " + MIN_AXE_DURABILITY + ").");
                    return;
                }
                treeTopY = findTreeTopY(world, plotOrigin);
                if (treeTopY < plotOrigin.getY()) {
                    startCollectOrNext(client);
                    return;
                }
                climbTicks = 0;
                spiralStep = 0;
                spiralStartOffset = findNearestCornerIndex(player, plotOrigin);
                activeDigPos = null;
                if (AUTO_CLIMB_TRUNK) {
                    sendActionBar(client, "Buduję spiralne schodki w górę do Y=" + treeTopY + "...");
                    phase = Phase.CLIMB_SPIRAL_UP;
                } else {
                    scanTreeLogsTopDown(world, plotOrigin, false);
                    sendActionBar(client, "Ścinam dostępne pnie z ziemi (" + chopQueue.size() + ")...");
                    phase = Phase.CHOP_GROUND;
                }
            }

            case CLIMB_SPIRAL_UP -> {
                if (!equipBestAxe(client)) {
                    stopBot(client, "Siekiera bliska zniszczenia — zatrzymano.");
                    return;
                }

                int baseY = plotOrigin.getY();
                int targetFeetY = baseY + spiralStep;

                // Gdy osiągnęliśmy czubek drzewa (albo wyżej nie ma już pni), przejdź do ścinania z góry w dół!
                if (targetFeetY > treeTopY || !hasAnyLogAtOrAbove(world, plotOrigin, targetFeetY)) {
                    resetMovementKeys(client);
                    stopMining(client);
                    scanTreeLogsTopDown(world, plotOrigin, true);
                    if (chopQueue.isEmpty()) {
                        startCollectOrNext(client);
                    } else {
                        sendActionBar(client, "Na szczycie! Ścinam wszystko w dół (" + chopQueue.size() + " pni)...");
                        phase = Phase.CHOP_SPIRAL_DOWN;
                    }
                    return;
                }

                // Zaczynamy od najbliższego narożnika pnia i idziemy spiralnie wokół 2x2
                int[] corner = SPIRAL_RING[(spiralStartOffset + spiralStep) % 4];
                BlockPos stepStandSpot = new BlockPos(
                        plotOrigin.getX() + corner[0],
                        targetFeetY,
                        plotOrigin.getZ() + corner[1]
                );

                // Jeśli to kolejny schodek i pod nim nie ma bloku do stanięcia (np. koniec pnia), zacznij ścinać w dół!
                if (spiralStep > 0 && world.getBlockState(stepStandSpot.down()).isAir()) {
                    resetMovementKeys(client);
                    stopMining(client);
                    scanTreeLogsTopDown(world, plotOrigin, true);
                    phase = chopQueue.isEmpty() ? Phase.COLLECT_DROPS : Phase.CHOP_SPIRAL_DOWN;
                    return;
                }

                // KLUCZOWE: wykopujemy DOKŁADNIE 3 bloki nad schodkiem (dy = 0, 1, 2)!
                // Blok na dy = 3 MUSI zostać, bo to podłoga kolejnego okrążenia spirali (krok + 4)!
                BlockPos blocking = findFirstClearableBlock(world, stepStandSpot, 3);
                if (blocking != null) {
                    double digDist = player.getEyePos().distanceTo(Vec3d.ofCenter(blocking));
                    if (digDist > 4.4) {
                        stopMining(client);
                        walkToward(client, player, Vec3d.ofBottomCenter(stepStandSpot), false);
                        climbTicks++;
                        if (climbTicks > 120) {
                            resetMovementKeys(client);
                            stopMining(client);
                            climbTicks = 0;
                            scanTreeLogsTopDown(world, plotOrigin, true);
                            phase = chopQueue.isEmpty() ? Phase.COLLECT_DROPS : Phase.CHOP_SPIRAL_DOWN;
                        }
                        return;
                    }
                    resetMovementKeys(client);
                    climbTicks = 0;
                    mineBlock(client, player, blocking);
                    sendActionBar(client, "Schodki w górę: " + spiralStep + "/" + (treeTopY - baseY));
                    return;
                }

                stopMining(client);

                // Przejdź i wskocz na wykopany schodek — przejdź dalej dopiero gdy pewnie wylądujesz!
                Vec3d destCenter = Vec3d.ofBottomCenter(stepStandSpot);
                double dx = destCenter.x - player.getX();
                double dz = destCenter.z - player.getZ();
                double distXZ = Math.sqrt(dx * dx + dz * dz);

                boolean landedOnStep = distXZ <= 0.48
                        && player.isOnGround()
                        && player.getY() >= targetFeetY - 0.1
                        && player.getY() <= targetFeetY + 0.35;

                if (landedOnStep) {
                    resetMovementKeys(client);
                    climbTicks = 0;
                    spiralStep++;
                    cooldownTicks = 2;
                    return;
                }

                climbTicks++;
                if (climbTicks > 120) {
                    // Zabezpieczenie przed utknięciem — zacznij ścinać to, co zostało z góry w dół
                    resetMovementKeys(client);
                    stopMining(client);
                    climbTicks = 0;
                    scanTreeLogsTopDown(world, plotOrigin, true);
                    phase = chopQueue.isEmpty() ? Phase.COLLECT_DROPS : Phase.CHOP_SPIRAL_DOWN;
                    return;
                }

                boolean needJump = targetFeetY > player.getY() + 0.15;
                walkToward(client, player, destCenter, needJump);
            }

            case CHOP_SPIRAL_DOWN -> {
                if (!equipBestAxe(client)) {
                    stopBot(client, "Siekiera bliska zniszczenia — zatrzymano.");
                    return;
                }

                // Wybierz kolejny blok z najwyższej pozostałej warstwy (najpierw boki, na końcu blok pod stopami!)
                BlockPos target = pickNextTopDownLog(world, player, plotOrigin);
                if (target == null) {
                    resetMovementKeys(client);
                    activeDigPos = null;
                    sendActionBar(client, COLLECT_DROPS
                            ? "Cały świerk ścięty! Zbieram sadzonki i drewno..."
                            : "Cały świerk ścięty!");
                    startCollectOrNext(client);
                    return;
                }

                double dist = player.getEyePos().distanceTo(Vec3d.ofCenter(target));
                if (dist > 4.4) {
                    stopMining(client);
                    walkToward(client, player, Vec3d.ofCenter(target), false);
                    return;
                }

                resetMovementKeys(client);
                mineBlock(client, player, target);
                sendActionBar(client, "Ścinam w dół — zostało " + chopQueue.size() + " pni (Y=" + target.getY() + ").");
            }

            case CHOP_GROUND -> {
                if (!equipBestAxe(client)) {
                    stopBot(client, "Siekiera bliska zniszczenia — zatrzymano.");
                    return;
                }
                while (!chopQueue.isEmpty() && !world.getBlockState(chopQueue.peekFirst()).isOf(Blocks.SPRUCE_LOG)) {
                    chopQueue.pollFirst();
                }
                if (chopQueue.isEmpty()) {
                    resetMovementKeys(client);
                    stopMining(client);
                    startCollectOrNext(client);
                    return;
                }
                BlockPos target = chopQueue.peekFirst();
                if (player.getEyePos().distanceTo(Vec3d.ofCenter(target)) > 4.4) {
                    stopMining(client);
                    chopQueue.pollFirst();
                    return;
                }
                resetMovementKeys(client);
                mineBlock(client, player, target);
            }

            case COLLECT_DROPS -> {
                collectTimerTicks++;
                if (!COLLECT_DROPS || collectTimerTicks > 160) {
                    resetMovementKeys(client);
                    startReturnHome();
                    return;
                }

                ItemEntity nearestDrop = findNearestSpruceDrop(world, player, plotOrigin);
                if (nearestDrop == null) {
                    resetMovementKeys(client);
                    startReturnHome();
                    return;
                }

                Vec3d dropPos = nearestDrop.getPos();
                double dist = player.getPos().distanceTo(dropPos);
                if (dist < 0.7) {
                    resetMovementKeys(client);
                    return;
                }

                boolean jump = dropPos.y > player.getY() + 0.6;
                walkToward(client, player, dropPos, jump);
                if (collectTimerTicks % 20 == 0) {
                    sendActionBar(client, "Zbieram sadzonki i drewno świerkowe...");
                }
            }

            case RETURN_HOME -> {
                returnTimerTicks++;
                if (homePos == null || returnTimerTicks > 120) {
                    resetMovementKeys(client);
                    advanceToNextPlot();
                    return;
                }

                Vec3d target = Vec3d.ofBottomCenter(homePos);
                if (player.getPos().distanceTo(target) <= 1.25) {
                    resetMovementKeys(client);
                    advanceToNextPlot();
                    return;
                }

                boolean jump = target.y > player.getY() + 0.6;
                walkToward(client, player, target, jump);
            }

            case IDLE -> resetMovementKeys(client);
        }
    }

    private void stopBot(MinecraftClient client, String message) {
        running = false;
        phase = Phase.IDLE;
        activeDigPos = null;
        chopQueue.clear();
        resetMovementKeys(client);
        if (client.interactionManager != null) {
            client.interactionManager.cancelBlockBreaking();
        }
        sendActionBar(client, message);
    }

    private void stopDiamondBot(MinecraftClient client, String message) {
        if (client.getNetworkHandler() != null && client.player != null) {
            for (BlockPos p : diamondBreakProgress.keySet()) {
                Direction face = getBestHitFace(client.player, p);
                client.getNetworkHandler().sendPacket(new PlayerActionC2SPacket(
                        PlayerActionC2SPacket.Action.ABORT_DESTROY_BLOCK, p, face));
            }
        }
        diamondBreakProgress.clear();
        diamondRunning = false;
        activeDigPos = null;
        resetMovementKeys(client);
        if (client.interactionManager != null) {
            client.interactionManager.cancelBlockBreaking();
        }
        sendActionBar(client, message);
    }

    private void tickDiamondMiner(MinecraftClient client, ClientPlayerEntity player, ClientWorld world) {
        if (STOP_ON_FULL_INVENTORY && !hasDiamondInventorySpace(player)) {
            stopDiamondBot(client, "Brak miejsca w EQ — wykopano diamentów: " + diamondMinedCount);
            return;
        }

        if (!equipBestPickaxe(client)) {
            stopDiamondBot(client, "Brak żelaznego/diamentowego/netherite kilofa w EQ (wyr. > " + MIN_AXE_DURABILITY + ")!");
            return;
        }

        // Gdy akurat nic nie kopiemy, skanujemy co kilka ticków dla pełnych FPS
        if (activeDigPos == null && diamondBreakProgress.isEmpty() && diamondScanCooldown > 0) {
            diamondScanCooldown--;
            return;
        }

        // Tryb PACKET (Nuker równoległy) lub TURBO (0 opóźnienia 5-tickowego)
        if (DIAMOND_SPEED_MODE.equals("packet") || DIAMOND_SPEED_MODE.equals("turbo")) {
            tickDiamondFastPackets(client, player, world, DIAMOND_SPEED_MODE.equals("packet") ? DIAMOND_PARALLEL_LIMIT : 1);
            return;
        }

        // Tryb NORMALNY (klasyczny vanilla bez pakietów równoległych)
        for (int chain = 0; chain < 4; chain++) {
            List<BlockPos> ores = findDiamondOres(world, player);
            if (ores.isEmpty()) {
                handleNoDiamondsFound(client, player, world);
                return;
            }

            BlockPos closest = ores.get(0);
            Vec3d center = Vec3d.ofCenter(closest);
            double dist = player.getEyePos().distanceTo(center);

            if (dist <= 4.5) {
                resetMovementKeys(client);
                mineBlock(client, player, closest);
                if (!isDiamondOre(world.getBlockState(closest))) {
                    diamondMinedCount++;
                    diamondScanCooldown = 0;
                    stopMining(client);
                    continue;
                }
                if (player.age % 4 == 0) {
                    sendActionBar(client, "Kopię diamenty! W pobliżu: " + ores.size() + " | Wykopano: " + diamondMinedCount);
                }
                return;
            }

            stopMining(client);
            walkOrWaitForDiamond(client, player, closest, center, dist);
            return;
        }
    }

    private void tickDiamondFastPackets(MinecraftClient client, ClientPlayerEntity player, ClientWorld world, int maxParallel) {
        if (client.getNetworkHandler() == null) return;

        // 1. Usuń z kolejki rudy, które już zniknęły albo wyszły poza zasięg 4.5 kratki
        Iterator<Map.Entry<BlockPos, Float>> it = diamondBreakProgress.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<BlockPos, Float> entry = it.next();
            BlockPos p = entry.getKey();
            if (!isDiamondOre(world.getBlockState(p))) {
                diamondMinedCount++;
                it.remove();
            } else if (player.getEyePos().distanceTo(Vec3d.ofCenter(p)) > 4.55) {
                Direction face = getBestHitFace(player, p);
                client.getNetworkHandler().sendPacket(new PlayerActionC2SPacket(
                        PlayerActionC2SPacket.Action.ABORT_DESTROY_BLOCK, p, face));
                it.remove();
            }
        }

        List<BlockPos> ores = findDiamondOres(world, player);
        if (ores.isEmpty() && diamondBreakProgress.isEmpty()) {
            handleNoDiamondsFound(client, player, world);
            return;
        }

        // 2. Wyślij START_DESTROY_BLOCK dla wszystkich najbliższych rud w zasięgu (do limitu równoległego)
        int inRangeCount = 0;
        for (BlockPos pos : ores) {
            double d = player.getEyePos().distanceTo(Vec3d.ofCenter(pos));
            if (d > 4.5) continue;
            inRangeCount++;
            if (!diamondBreakProgress.containsKey(pos) && diamondBreakProgress.size() < maxParallel) {
                Direction face = getBestHitFace(player, pos);
                client.getNetworkHandler().sendPacket(new PlayerActionC2SPacket(
                        PlayerActionC2SPacket.Action.START_DESTROY_BLOCK, pos, face));
                diamondBreakProgress.put(pos, 0.0f);
            }
        }

        // 3. Jeżeli coś kopiemy równolegle — licz dokładny postęp co tick i natychmiast wysyłaj STOP_DESTROY_BLOCK!
        if (!diamondBreakProgress.isEmpty()) {
            resetMovementKeys(client);
            BlockPos lookTarget = diamondBreakProgress.keySet().iterator().next();
            lookAt(player, Vec3d.ofCenter(lookTarget));
            player.swingHand(Hand.MAIN_HAND);

            List<BlockPos> finished = new ArrayList<>();
            for (Map.Entry<BlockPos, Float> entry : new ArrayList<>(diamondBreakProgress.entrySet())) {
                BlockPos pos = entry.getKey();
                BlockState state = world.getBlockState(pos);
                if (!isDiamondOre(state)) {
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
            }

            if (player.age % 4 == 0) {
                sendActionBar(client, "MEGA DIAMENTY (" + DIAMOND_SPEED_MODE.toUpperCase() + ") — naraz: "
                        + Math.max(1, diamondBreakProgress.size()) + " | W zasięgu: " + inRangeCount + " | Wykopano: " + diamondMinedCount);
            }
            return;
        }

        // 4. Najbliższy diament jest poza zasięgiem ręki — podejdź
        if (!ores.isEmpty()) {
            BlockPos closest = ores.get(0);
            Vec3d center = Vec3d.ofCenter(closest);
            double dist = player.getEyePos().distanceTo(center);
            walkOrWaitForDiamond(client, player, closest, center, dist);
        }
    }

    private void handleNoDiamondsFound(MinecraftClient client, ClientPlayerEntity player, ClientWorld world) {
        stopMining(client);
        if (COLLECT_DROPS) {
            ItemEntity drop = findNearestDiamondDrop(world, player);
            if (drop != null) {
                Vec3d dropPos = drop.getPos();
                if (player.getPos().distanceTo(dropPos) > 0.7) {
                    walkToward(client, player, dropPos, dropPos.y > player.getY() + 0.5);
                    return;
                }
            }
        }
        resetMovementKeys(client);
        if (!DIAMOND_LOOP) {
            stopDiamondBot(client, "Wszystkie diamenty wykopane! Razem: " + diamondMinedCount);
            return;
        }
        diamondScanCooldown = 3;
        if (player.age % 20 == 0) {
            sendActionBar(client, "Szukam diamentów (promień " + DIAMOND_RADIUS + ") — wykopano: " + diamondMinedCount);
        }
    }

    private void walkOrWaitForDiamond(MinecraftClient client, ClientPlayerEntity player, BlockPos closest, Vec3d center, double dist) {
        if (DIAMOND_AUTO_WALK) {
            walkToward(client, player, center, closest.getY() > player.getY() + 0.4);
            if (player.age % 10 == 0) {
                sendActionBar(client, "Podchodzę do diamentu (" + String.format("%.1f", dist) + " m) | Wykopano: " + diamondMinedCount);
            }
            return;
        }
        resetMovementKeys(client);
        if (!DIAMOND_LOOP) {
            stopDiamondBot(client, "Koniec diamentów w zasięgu ręki. Wykopano: " + diamondMinedCount);
            return;
        }
        diamondScanCooldown = 4;
    }

    private List<BlockPos> findDiamondOres(ClientWorld world, ClientPlayerEntity player) {
        List<BlockPos> found = new ArrayList<>();
        BlockPos origin = player.getBlockPos();
        Vec3d eyes = player.getEyePos();
        int r = DIAMOND_RADIUS;

        for (int dx = -r; dx <= r; dx++) {
            for (int dy = -r; dy <= r; dy++) {
                for (int dz = -r; dz <= r; dz++) {
                    BlockPos p = origin.add(dx, dy, dz);
                    if (!isDiamondOre(world.getBlockState(p))) continue;
                    if (DIAMOND_AVOID_LAVA && hasLavaNeighbor(world, p)) continue;
                    found.add(p);
                }
            }
        }

        found.sort(Comparator.comparingDouble(p -> eyes.squaredDistanceTo(Vec3d.ofCenter(p))));
        return found;
    }

    private boolean isDiamondOre(BlockState state) {
        if (DIAMOND_MINE_BLOCKS && state.isOf(Blocks.DIAMOND_BLOCK)) {
            return true;
        }
        if (DIAMOND_MINE_ORES && (state.isOf(Blocks.DIAMOND_ORE) || state.isOf(Blocks.DEEPSLATE_DIAMOND_ORE))) {
            return true;
        }
        return false;
    }

    private boolean hasLavaNeighbor(ClientWorld world, BlockPos pos) {
        for (Direction dir : Direction.values()) {
            if (world.getBlockState(pos.offset(dir)).isOf(Blocks.LAVA)) {
                return true;
            }
        }
        return false;
    }

    private ItemEntity findNearestDiamondDrop(ClientWorld world, ClientPlayerEntity player) {
        Box searchBox = new Box(player.getBlockPos()).expand(Math.max(5.0, DIAMOND_RADIUS), 4.0, Math.max(5.0, DIAMOND_RADIUS));
        ItemEntity best = null;
        double bestDist = Double.MAX_VALUE;
        for (Entity entity : world.getOtherEntities(player, searchBox)) {
            if (!(entity instanceof ItemEntity itemEntity)) continue;
            ItemStack stack = itemEntity.getStack();
            if (!stack.isOf(Items.DIAMOND) && !stack.isOf(Items.DIAMOND_BLOCK)) continue;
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
            if ((stack.isOf(Items.DIAMOND) || stack.isOf(Items.DIAMOND_BLOCK)) && stack.getCount() < stack.getMaxCount()) {
                return true;
            }
        }
        return false;
    }

    private boolean equipBestPickaxe(MinecraftClient client) {
        ClientPlayerEntity player = client.player;
        if (player == null || client.interactionManager == null) return false;

        int bestSlot = -1;
        int bestRank = Integer.MAX_VALUE;

        for (int i = 0; i < 36; i++) {
            ItemStack stack = player.getInventory().getStack(i);
            if (!stack.isIn(ItemTags.PICKAXES)) continue;

            int rank = pickaxeRank(stack.getItem());
            if (rank >= 99) continue; // Tylko żelazny / diamentowy / netherite (kamienny nie dropi diamentów!)

            int remaining = stack.isDamageable() ? stack.getMaxDamage() - stack.getDamage() : Integer.MAX_VALUE;
            if (remaining <= MIN_AXE_DURABILITY) continue;

            if (rank < bestRank) {
                bestRank = rank;
                bestSlot = i;
            }
        }

        if (bestSlot == -1) return false;

        if (bestSlot < 9) {
            player.getInventory().setSelectedSlot(bestSlot);
        } else {
            int hotbarSlot = player.getInventory().getSelectedSlot();
            client.interactionManager.clickSlot(
                    player.playerScreenHandler.syncId,
                    bestSlot,
                    hotbarSlot,
                    SlotActionType.SWAP,
                    player
            );
        }
        return true;
    }

    private static int pickaxeRank(Item item) {
        if (item == Items.NETHERITE_PICKAXE) return 1;
        if (item == Items.DIAMOND_PICKAXE) return 2;
        if (item == Items.IRON_PICKAXE) return 3;
        return 99;
    }

    private void startCollectOrNext(MinecraftClient client) {
        resetMovementKeys(client);
        activeDigPos = null;
        if (COLLECT_DROPS) {
            collectTimerTicks = 0;
            phase = Phase.COLLECT_DROPS;
        } else {
            startReturnHome();
        }
    }

    private void startReturnHome() {
        returnTimerTicks = 0;
        phase = Phase.RETURN_HOME;
    }

    private BlockPos getActivePlotOrigin() {
        int[] offset = PLOT_OFFSETS[currentPlotIdx % PLOT_OFFSETS.length];
        return farmOrigin.add(offset[0], 0, offset[1]);
    }

    private void advanceToNextPlot() {
        currentPlotIdx++;
        if (currentPlotIdx >= PLOT_OFFSETS.length) {
            currentPlotIdx = 0;
            if (!LOOP_FOREVER) {
                running = false;
                phase = Phase.IDLE;
                return;
            }
        }
        currentCellIdx = 0;
        bonemealClicks = 0;
        waitTimerTicks = 0;
        cooldownTicks = ACTION_DELAY_TICKS * 2;
        phase = Phase.FIND_SAPLING;
    }

    private boolean isTreeGrown(ClientWorld world, BlockPos plotOrigin) {
        for (int[] cell : SAPLING_CELLS) {
            if (world.getBlockState(plotOrigin.add(cell[0], 0, cell[1])).isOf(Blocks.SPRUCE_LOG)) {
                return true;
            }
        }
        return false;
    }

    private BlockPos findPlantedSapling(ClientWorld world, BlockPos plotOrigin) {
        for (int[] cell : SAPLING_CELLS) {
            BlockPos pos = plotOrigin.add(cell[0], 0, cell[1]);
            if (world.getBlockState(pos).isOf(Blocks.SPRUCE_SAPLING)) {
                return pos;
            }
        }
        return null;
    }

    private boolean isValidSoil(BlockState state) {
        return state.isOf(Blocks.DIRT)
                || state.isOf(Blocks.GRASS_BLOCK)
                || state.isOf(Blocks.PODZOL)
                || state.isOf(Blocks.COARSE_DIRT)
                || state.isOf(Blocks.ROOTED_DIRT)
                || state.isOf(Blocks.MOSS_BLOCK)
                || state.isOf(Blocks.MYCELIUM)
                || state.isOf(Blocks.MUD);
    }

    private int findTreeTopY(ClientWorld world, BlockPos plotOrigin) {
        int baseY = plotOrigin.getY();
        int topY = baseY - 1;
        for (int dy = 0; dy <= MAX_TREE_HEIGHT; dy++) {
            int y = baseY + dy;
            boolean foundOnLayer = false;
            for (int[] cell : SAPLING_CELLS) {
                BlockPos p = new BlockPos(plotOrigin.getX() + cell[0], y, plotOrigin.getZ() + cell[1]);
                if (world.getBlockState(p).isOf(Blocks.SPRUCE_LOG)) {
                    foundOnLayer = true;
                    break;
                }
            }
            if (foundOnLayer) {
                topY = y;
            }
        }
        return topY;
    }

    private boolean hasAnyLogAtOrAbove(ClientWorld world, BlockPos plotOrigin, int minY) {
        for (int y = minY; y <= treeTopY; y++) {
            for (int[] cell : SAPLING_CELLS) {
                BlockPos p = new BlockPos(plotOrigin.getX() + cell[0], y, plotOrigin.getZ() + cell[1]);
                if (world.getBlockState(p).isOf(Blocks.SPRUCE_LOG)) {
                    return true;
                }
            }
        }
        return false;
    }

    private int findNearestCornerIndex(ClientPlayerEntity player, BlockPos plotOrigin) {
        int bestIdx = 0;
        double bestDist = Double.MAX_VALUE;
        for (int i = 0; i < SPIRAL_RING.length; i++) {
            int[] c = SPIRAL_RING[i];
            Vec3d center = Vec3d.ofBottomCenter(plotOrigin.add(c[0], 0, c[1]));
            double d = player.squaredDistanceTo(center);
            if (d < bestDist) {
                bestDist = d;
                bestIdx = i;
            }
        }
        return bestIdx;
    }

    private BlockPos findFirstClearableBlock(ClientWorld world, BlockPos feetPos, int height) {
        for (int dy = 0; dy < height; dy++) {
            BlockPos p = feetPos.up(dy);
            BlockState state = world.getBlockState(p);
            if (state.isOf(Blocks.SPRUCE_LOG) || state.isOf(Blocks.SPRUCE_LEAVES) || state.isOf(Blocks.SNOW)) {
                return p;
            }
        }
        return null;
    }

    private void mineBlock(MinecraftClient client, ClientPlayerEntity player, BlockPos pos) {
        if (client.interactionManager == null) return;
        Direction face = getBestHitFace(player, pos);
        lookAt(player, Vec3d.ofCenter(pos));
        if (!pos.equals(activeDigPos)) {
            client.interactionManager.cancelBlockBreaking();
            activeDigPos = pos;
            client.interactionManager.attackBlock(pos, face);
        }
        client.interactionManager.updateBlockBreakingProgress(pos, face);
        player.swingHand(Hand.MAIN_HAND);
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

    private void scanTreeLogsTopDown(ClientWorld world, BlockPos plotOrigin, boolean topDown) {
        chopQueue.clear();
        List<BlockPos> found = new ArrayList<>();
        int baseY = plotOrigin.getY();

        for (int dy = 0; dy <= MAX_TREE_HEIGHT; dy++) {
            int y = baseY + dy;
            for (int[] cell : SAPLING_CELLS) {
                BlockPos p = new BlockPos(plotOrigin.getX() + cell[0], y, plotOrigin.getZ() + cell[1]);
                if (world.getBlockState(p).isOf(Blocks.SPRUCE_LOG)) {
                    found.add(p);
                }
            }
        }

        if (topDown) {
            found.sort(Comparator.comparingInt(BlockPos::getY).reversed()
                    .thenComparingInt(BlockPos::getX)
                    .thenComparingInt(BlockPos::getZ));
        } else {
            found.sort(Comparator.comparingInt(BlockPos::getY)
                    .thenComparingInt(BlockPos::getX)
                    .thenComparingInt(BlockPos::getZ));
        }
        chopQueue.addAll(found);
    }

    private BlockPos pickNextTopDownLog(ClientWorld world, ClientPlayerEntity player, BlockPos plotOrigin) {
        // Wyczyść z kolejki bloki, które zostały już wykopane
        chopQueue.removeIf(pos -> !world.getBlockState(pos).isOf(Blocks.SPRUCE_LOG));
        if (chopQueue.isEmpty()) return null;

        int highestY = chopQueue.stream().mapToInt(BlockPos::getY).max().orElse(plotOrigin.getY());
        BlockPos playerPos = player.getBlockPos();

        // Na najwyższej warstwie najpierw ścinamy sąsiednie 3 pnie, a blok pod stopami gracza jako OSTATNI!
        BlockPos underFoot = null;
        for (BlockPos pos : chopQueue) {
            if (pos.getY() != highestY) continue;
            if (pos.getX() == playerPos.getX() && pos.getZ() == playerPos.getZ()) {
                underFoot = pos;
            } else {
                return pos;
            }
        }
        return underFoot != null ? underFoot : chopQueue.peekFirst();
    }

    private ItemEntity findNearestSpruceDrop(ClientWorld world, ClientPlayerEntity player, BlockPos center) {
        Box searchBox = new Box(center).expand(DROP_COLLECT_RADIUS, 4.0, DROP_COLLECT_RADIUS);
        ItemEntity best = null;
        double bestDist = Double.MAX_VALUE;

        for (Entity entity : world.getOtherEntities(player, searchBox)) {
            if (!(entity instanceof ItemEntity itemEntity)) continue;
            ItemStack stack = itemEntity.getStack();
            if (!stack.isOf(Items.SPRUCE_SAPLING) && !stack.isOf(Items.SPRUCE_LOG)) continue;

            double dist = player.squaredDistanceTo(itemEntity);
            if (dist < bestDist) {
                bestDist = dist;
                best = itemEntity;
            }
        }
        return best;
    }

    private boolean hasInventorySpace(ClientPlayerEntity player) {
        for (int i = 0; i < 36; i++) {
            ItemStack stack = player.getInventory().getStack(i);
            if (stack.isEmpty()) return true;
            if (stack.isOf(Items.SPRUCE_LOG) && stack.getCount() < stack.getMaxCount()) {
                return true;
            }
        }
        return false;
    }

    private int countItem(ClientPlayerEntity player, Item item) {
        int total = 0;
        for (int i = 0; i < 36; i++) {
            ItemStack stack = player.getInventory().getStack(i);
            if (stack.isOf(item)) {
                total += stack.getCount();
            }
        }
        return total;
    }

    private boolean equipItemFromInventory(MinecraftClient client, Item targetItem) {
        ClientPlayerEntity player = client.player;
        if (player == null || client.interactionManager == null) return false;

        for (int i = 0; i < 9; i++) {
            if (player.getInventory().getStack(i).isOf(targetItem)) {
                player.getInventory().setSelectedSlot(i);
                return true;
            }
        }

        for (int i = 9; i < 36; i++) {
            if (player.getInventory().getStack(i).isOf(targetItem)) {
                int hotbarSlot = player.getInventory().getSelectedSlot();
                client.interactionManager.clickSlot(
                        player.playerScreenHandler.syncId,
                        i,
                        hotbarSlot,
                        SlotActionType.SWAP,
                        player
                );
                return true;
            }
        }
        return false;
    }

    private boolean equipBestAxe(MinecraftClient client) {
        ClientPlayerEntity player = client.player;
        if (player == null || client.interactionManager == null) return false;

        int bestSlot = -1;
        int bestRank = Integer.MAX_VALUE;

        for (int i = 0; i < 36; i++) {
            ItemStack stack = player.getInventory().getStack(i);
            if (!stack.isIn(ItemTags.AXES)) continue;

            int remaining = stack.isDamageable() ? stack.getMaxDamage() - stack.getDamage() : Integer.MAX_VALUE;
            if (remaining <= MIN_AXE_DURABILITY) continue;

            int rank = AXE_PREFERENCE.equals("any") ? 0 : axeRank(stack.getItem());
            if (rank < bestRank) {
                bestRank = rank;
                bestSlot = i;
            }
        }

        if (bestSlot == -1) return false;

        if (bestSlot < 9) {
            player.getInventory().setSelectedSlot(bestSlot);
        } else {
            int hotbarSlot = player.getInventory().getSelectedSlot();
            client.interactionManager.clickSlot(
                    player.playerScreenHandler.syncId,
                    bestSlot,
                    hotbarSlot,
                    SlotActionType.SWAP,
                    player
            );
        }
        return true;
    }

    private static int axeRank(Item item) {
        if (item == Items.NETHERITE_AXE) return 1;
        if (item == Items.DIAMOND_AXE) return 2;
        if (item == Items.IRON_AXE) return 3;
        if (item == Items.STONE_AXE) return 4;
        if (item == Items.GOLDEN_AXE) return 5;
        if (item == Items.WOODEN_AXE) return 6;
        return 99;
    }

    private void walkToward(MinecraftClient client, ClientPlayerEntity player, Vec3d target, boolean jump) {
        lookAtHorizontal(player, target);
        client.options.forwardKey.setPressed(true);
        client.options.jumpKey.setPressed(jump);
    }

    private void resetMovementKeys(MinecraftClient client) {
        client.options.forwardKey.setPressed(false);
        client.options.jumpKey.setPressed(false);
    }

    private void lookAtHorizontal(ClientPlayerEntity player, Vec3d target) {
        Vec3d eyes = player.getEyePos();
        double dx = target.x - eyes.x;
        double dz = target.z - eyes.z;
        float yaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
        player.setYaw(yaw);
    }

    private void lookAt(ClientPlayerEntity player, Vec3d target) {
        Vec3d eyes = player.getEyePos();
        double dx = target.x - eyes.x;
        double dy = target.y - eyes.y;
        double dz = target.z - eyes.z;
        double distXZ = Math.sqrt(dx * dx + dz * dz);

        float yaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
        float pitch = (float) -Math.toDegrees(Math.atan2(dy, distXZ));

        player.setYaw(yaw);
        player.setPitch(pitch);
    }

    private void sendActionBar(MinecraftClient client, String message) {
        if (client.player != null) {
            client.player.sendMessage(Text.literal(message), true);
        }
    }
}
