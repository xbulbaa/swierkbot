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
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import org.lwjgl.glfw.GLFW;

import java.util.*;

/**
 * DiamentBot — Osobny moduł Fabric dla trybu Box PvP (Minecraft Java 1.21.11)
 * Klawisz Start / Stop: H
 * Tryb szybkości: packet (do 8 bloków naraz)
 *
 * Kopie:
 *  - [TAK] Bloki diamentu (DIAMOND_BLOCK)
 *  - [TAK] Rudy diamentu (DIAMOND_ORE / DEEPSLATE_DIAMOND_ORE)
 */
public class DiamentModClient implements ClientModInitializer {

    private static final boolean DIAMOND_MINER_ENABLED = true;
    private static final int DIAMOND_RADIUS = 6;
    private static final boolean DIAMOND_AUTO_WALK = true;
    private static final boolean DIAMOND_AVOID_LAVA = true;
    private static final boolean DIAMOND_LOOP = true;
    private static final String DIAMOND_SPEED_MODE = "packet";
    private static final int DIAMOND_PARALLEL_LIMIT = 8;
    private static final boolean DIAMOND_MINE_BLOCKS = true;
    private static final boolean DIAMOND_MINE_ORES = true;
    private static final boolean COLLECT_DROPS = true;
    private static final boolean STOP_ON_FULL_INVENTORY = true;
    private static final int MIN_PICKAXE_DURABILITY = 10;

    private static final KeyBinding.Category DIAMOND_CATEGORY = KeyBinding.Category.create(Identifier.of("diamentbot", "main"));
    private static KeyBinding diamondToggleKey;
    private static boolean diamondRunning = false;
    private static boolean welcomed = false;
    private static int diamondMinedCount = 0;
    private static int diamondScanCooldown = 0;
    private static BlockPos activeDigPos = null;
    private static final Map<BlockPos, Float> diamondBreakProgress = new HashMap<>();

    @Override
    public void onInitializeClient() {
        diamondToggleKey = KeyBindingHelper.registerKeyBinding(new KeyBinding(
                "key.diamentbot.toggle",
                InputUtil.Type.KEYSYM,
                GLFW.GLFW_KEY_H,
                DIAMOND_CATEGORY
        ));

        ClientTickEvents.END_CLIENT_TICK.register(this::onClientTick);
        System.out.println("[DiamentBot] Zaladowano poprawnie! Klawisz: H");
    }

    private void onClientTick(MinecraftClient client) {
        if (client.player == null || client.world == null || client.interactionManager == null) {
            welcomed = false;
            return;
        }

        if (!welcomed) {
            welcomed = true;
            client.player.sendMessage(Text.literal("§b[DiamentBot] §fZaładowany! Naciśnij §bH §fżeby włączyć/wyłączyć."), false);
        }

        while (diamondToggleKey.wasPressed()) {
            if (!DIAMOND_MINER_ENABLED) {
                sendActionBar(client, "DiamentBot jest wyłączony w konfiguracji.");
            } else if (!diamondRunning) {
                diamondRunning = true;
                diamondMinedCount = 0;
                diamondScanCooldown = 0;
                activeDigPos = null;
                diamondBreakProgress.clear();
                sendActionBar(client, "DiamentBot START (" + DIAMOND_SPEED_MODE.toUpperCase()
                        + ") — promień " + DIAMOND_RADIUS + " kratek!");
            } else {
                stopDiamondBot(client, "DiamentBot ZATRZYMANY. Wykopano: " + diamondMinedCount);
            }
        }

        if (!diamondRunning) return;

        tickDiamondMiner(client, client.player, client.world);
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
        stopMining(client);
        resetMovementKeys(client);
        sendActionBar(client, message);
    }

    private void tickDiamondMiner(MinecraftClient client, ClientPlayerEntity player, ClientWorld world) {
        if (STOP_ON_FULL_INVENTORY && !hasDiamondInventorySpace(player)) {
            stopDiamondBot(client, "Brak miejsca w EQ — wykopano: " + diamondMinedCount);
            return;
        }

        int pickaxeStatus = equipBestPickaxe(client);
        if (pickaxeStatus == 0) {
            stopDiamondBot(client, "Brak żelaznego/diamentowego/netherite kilofa (wyr. > " + MIN_PICKAXE_DURABILITY + ")!");
            return;
        }
        if (pickaxeStatus == 2) {
            // Daj 1 tick serwerowi na zsynchronizowanie nowo wybranego kilofa
            return;
        }

        if (activeDigPos == null && diamondBreakProgress.isEmpty() && diamondScanCooldown > 0) {
            diamondScanCooldown--;
            return;
        }

        if (DIAMOND_SPEED_MODE.equals("packet") || DIAMOND_SPEED_MODE.equals("turbo")) {
            int maxParallel = DIAMOND_SPEED_MODE.equals("packet") ? DIAMOND_PARALLEL_LIMIT : 1;
            tickDiamondFastPackets(client, player, world, maxParallel);
            return;
        }

        // Tryb NORMALNY (klasyczny vanilla z natychmiastowym łańcuchem)
        for (int chain = 0; chain < 4; chain++) {
            List<BlockPos> targets = findDiamondTargets(world, player);
            if (targets.isEmpty()) {
                handleNoDiamondsFound(client, player, world);
                return;
            }

            BlockPos closest = targets.get(0);
            Vec3d center = Vec3d.ofCenter(closest);
            double dist = player.getEyePos().distanceTo(center);

            if (dist <= 4.5) {
                resetMovementKeys(client);
                mineBlock(client, player, closest);
                if (!isDiamondTarget(world.getBlockState(closest))) {
                    diamondMinedCount++;
                    diamondScanCooldown = 0;
                    stopMining(client);
                    continue;
                }
                if (player.age % 4 == 0) {
                    sendActionBar(client, "Kopię diamenty! W pobliżu: " + targets.size() + " | Wykopano: " + diamondMinedCount);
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

        // Usuń bloki już wykopane lub poza zasięgiem 4.5 kratki
        Iterator<Map.Entry<BlockPos, Float>> it = diamondBreakProgress.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<BlockPos, Float> entry = it.next();
            BlockPos p = entry.getKey();
            if (!isDiamondTarget(world.getBlockState(p))) {
                diamondMinedCount++;
                it.remove();
            } else if (player.getEyePos().distanceTo(Vec3d.ofCenter(p)) > 4.55) {
                Direction face = getBestHitFace(player, p);
                client.getNetworkHandler().sendPacket(new PlayerActionC2SPacket(
                        PlayerActionC2SPacket.Action.ABORT_DESTROY_BLOCK, p, face));
                it.remove();
            }
        }

        List<BlockPos> targets = findDiamondTargets(world, player);
        if (targets.isEmpty() && diamondBreakProgress.isEmpty()) {
            handleNoDiamondsFound(client, player, world);
            return;
        }

        // Wyślij START_DESTROY_BLOCK dla wszystkich najbliższych bloków naraz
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
            }
        }

        // Licz dokładny postęp co tick i natychmiast wysyłaj STOP_DESTROY_BLOCK (0 ms opóźnienia!)
        if (!diamondBreakProgress.isEmpty()) {
            resetMovementKeys(client);
            BlockPos lookTarget = diamondBreakProgress.keySet().iterator().next();
            lookAt(player, Vec3d.ofCenter(lookTarget));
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
            }

            if (player.age % 4 == 0) {
                sendActionBar(client, "MEGA DIAMENTY (" + DIAMOND_SPEED_MODE.toUpperCase() + ") — naraz: "
                        + Math.max(1, diamondBreakProgress.size()) + " | W zasięgu: " + inRangeCount + " | Wykopano: " + diamondMinedCount);
            }
            return;
        }

        // Najbliższy blok diamentu jest poza zasięgiem ręki — podejdź
        if (!targets.isEmpty()) {
            BlockPos closest = targets.get(0);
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
                Vec3d dropPos = drop.getEntityPos();
                if (player.getEntityPos().distanceTo(dropPos) > 0.7) {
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

    private List<BlockPos> findDiamondTargets(ClientWorld world, ClientPlayerEntity player) {
        List<BlockPos> found = new ArrayList<>();
        BlockPos origin = player.getBlockPos();
        Vec3d eyes = player.getEyePos();
        int r = DIAMOND_RADIUS;

        for (int dx = -r; dx <= r; dx++) {
            for (int dy = -r; dy <= r; dy++) {
                for (int dz = -r; dz <= r; dz++) {
                    BlockPos p = origin.add(dx, dy, dz);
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
            if (rank >= 99) continue; // Tylko żelazny / diamentowy / netherite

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

    private void walkToward(MinecraftClient client, ClientPlayerEntity player, Vec3d target, boolean jump) {
        Vec3d eyes = player.getEyePos();
        double dx = target.x - eyes.x;
        double dz = target.z - eyes.z;
        float yaw = (float) (Math.toDegrees(Math.atan2(dz, dx)) - 90.0);
        player.setYaw(yaw);
        client.options.forwardKey.setPressed(true);
        client.options.jumpKey.setPressed(jump);
    }

    private void resetMovementKeys(MinecraftClient client) {
        client.options.forwardKey.setPressed(false);
        client.options.jumpKey.setPressed(false);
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
