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

    private static final int[][] PLOT_OFFSETS = {
            {0, 0}
    };

    private static final int[][] SAPLING_CELLS = {
            {0, 0}, {1, 0}, {0, 1}, {1, 1}
    };

    private enum Phase {
        IDLE,
        FIND_SAPLING,
        PLANT,
        BONEMEAL,
        WAIT_GROWTH,
        FIND_AXE,
        CHOP,
        COLLECT_DROPS,
        RETURN_HOME
    }

    private static KeyBinding toggleKey;
    private static boolean running = false;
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

        ClientTickEvents.END_CLIENT_TICK.register(this::onClientTick);
    }

    private void onClientTick(MinecraftClient client) {
        if (client.player == null || client.world == null || client.interactionManager == null) {
            return;
        }

        while (toggleKey.wasPressed()) {
            if (!running) {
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
                chopQueue.clear();
                activeDigPos = null;
                phase = Phase.FIND_SAPLING;
                sendActionBar(client, "ŚwierkBot START (2x2) — cel: "
                        + farmOrigin.getX() + ", " + farmOrigin.getY() + ", " + farmOrigin.getZ());
            } else {
                stopBot(client, "ŚwierkBot ZATRZYMANY.");
            }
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
                        lookAt(player, Vec3d.ofCenter(target));
                        client.interactionManager.updateBlockBreakingProgress(target, Direction.UP);
                        player.swingHand(Hand.MAIN_HAND);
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
                scanTreeLogs(world, plotOrigin);
                if (chopQueue.isEmpty()) {
                    startCollectOrNext(client);
                    return;
                }
                climbTicks = 0;
                sendActionBar(client, "Ścinam świerk (" + chopQueue.size() + " bloków pnia)...");
                phase = Phase.CHOP;
            }

            case CHOP -> {
                if (!equipBestAxe(client)) {
                    stopBot(client, "Siekiera bliska zniszczenia — zatrzymano.");
                    return;
                }

                // Usuń ze szczytu kolejki bloki już ścięte
                while (!chopQueue.isEmpty() && !world.getBlockState(chopQueue.peekFirst()).isOf(Blocks.SPRUCE_LOG)) {
                    chopQueue.pollFirst();
                }

                if (chopQueue.isEmpty()) {
                    resetMovementKeys(client);
                    activeDigPos = null;
                    sendActionBar(client, COLLECT_DROPS
                            ? "Pień ścięty — zbieram sadzonki i drewno..."
                            : "Świerk ścięty!");
                    startCollectOrNext(client);
                    return;
                }

                BlockPos target = activeDigPos;
                if (target == null || !world.getBlockState(target).isOf(Blocks.SPRUCE_LOG)) {
                    target = chopQueue.peekFirst();
                    activeDigPos = target;
                }

                double dist = player.getEyePos().distanceTo(Vec3d.ofCenter(target));
                if (dist > 4.6) {
                    if (!AUTO_CLIMB_TRUNK) {
                        // Pomiń niedosiężne bloki, jeśli wspinanie jest wyłączone
                        chopQueue.pollFirst();
                        activeDigPos = null;
                        return;
                    }
                    // Podejdź pod pień i podskocz (wchodzenie po schodkach wyciętych w pniu 2x2)
                    climbTicks++;
                    if (climbTicks > 140) {
                        // Zabezpieczenie przed utknięciem na niedostępnym bloku
                        chopQueue.pollFirst();
                        activeDigPos = null;
                        climbTicks = 0;
                        return;
                    }
                    boolean shouldJump = target.getY() > player.getBlockY();
                    walkToward(client, player, Vec3d.ofCenter(target), shouldJump);
                    return;
                }

                climbTicks = 0;
                resetMovementKeys(client);
                lookAt(player, Vec3d.ofCenter(target));
                client.interactionManager.updateBlockBreakingProgress(target, Direction.NORTH);
                player.swingHand(Hand.MAIN_HAND);
                sendActionBar(client, "Ścinam pień — zostało " + chopQueue.size() + " bloków.");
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

    private void scanTreeLogs(ClientWorld world, BlockPos plotOrigin) {
        chopQueue.clear();
        Set<BlockPos> visited = new HashSet<>();
        Deque<BlockPos> bfs = new ArrayDeque<>();
        List<BlockPos> found = new ArrayList<>();

        for (int[] cell : SAPLING_CELLS) {
            BlockPos start = plotOrigin.add(cell[0], 0, cell[1]);
            if (world.getBlockState(start).isOf(Blocks.SPRUCE_LOG)) {
                visited.add(start);
                bfs.add(start);
            }
        }

        while (!bfs.isEmpty() && found.size() < 240) {
            BlockPos cur = bfs.pollFirst();
            if (cur.getY() - plotOrigin.getY() > MAX_TREE_HEIGHT) continue;
            found.add(cur);

            for (Direction dir : Direction.values()) {
                BlockPos next = cur.offset(dir);
                if (visited.contains(next)) continue;
                if (Math.abs(next.getX() - plotOrigin.getX()) > 2
                        || Math.abs(next.getZ() - plotOrigin.getZ()) > 2
                        || next.getY() < plotOrigin.getY()) {
                    continue;
                }
                if (world.getBlockState(next).isOf(Blocks.SPRUCE_LOG)) {
                    visited.add(next);
                    bfs.add(next);
                }
            }
        }

        // Układ spiralny warstwa po warstwie od dołu do czubka
        found.sort(Comparator.comparingInt(BlockPos::getY)
                .thenComparingInt(pos -> (pos.getY() % 2 == 0) ? pos.getX() : -pos.getX())
                .thenComparingInt(BlockPos::getZ));
        chopQueue.addAll(found);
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
