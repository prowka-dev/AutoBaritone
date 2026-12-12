package com.prowka.cheatmine.modules;

import com.prowka.cheatmine.AutoBaritoneAddon;
import com.prowka.cheatmine.AutoSkidLog;
import com.prowka.cheatmine.DiagLog;
import meteordevelopment.meteorclient.events.game.GameJoinedEvent;
import meteordevelopment.meteorclient.events.game.GameLeftEvent;
import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.*;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.utils.player.InvUtils;
import meteordevelopment.meteorclient.utils.player.Rotations;
import meteordevelopment.meteorclient.utils.player.SlotUtils;
import meteordevelopment.meteorclient.utils.world.BlockUtils;
import meteordevelopment.orbit.EventHandler;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.Container;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.entity.BaseContainerBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.*;

/**
 * AFK deposit loop:
 *   Baritone mines -> inventory fills -> AutoSkid stops Baritone, walks to a
 *   chest if needed, dumps everything (never touching chests remembered as full)
 *   -> restarts Baritone.
 *
 * Hang protection (everything below is bounded by a tick/timeout):
 *  - "full" memory is never lost between cycles; cleared only on world leave/join
 *    or the "Clear Memory" toggle (dimensions keep separate memory buckets);
 *  - the storage map itself is kept in memory too, so walking back works even when
 *    the player mined far away from the chests;
 *  - sent commands are not spammed on retries (episode concept);
 *  - chest menu closing is rate-limited and has a hard timeout;
 *  - clicks that do not move any items are detected and the slot/chest is rotated/skipped;
 *  - a walk to a far chest has a hard timeout plus a "not moving" detector;
 *  - death / respawn resets the cycle but keeps the chest memory;
 *  - search failures use exponential backoff; a whole deposit episode has a hard time limit.
 */
public class AutoSkidModule extends Module {
    private static final int EPISODE_TIMEOUT_TICKS = 6000;   // 5 min for a single full inventory dump
    private static final int CLOSE_TIMEOUT_TICKS = 100;      // menu refuses to close -> give up for now
    private static final int OPEN_TIMEOUT_TICKS = 60;        // chest refuses to open
    private static final int WALK_TIMEOUT_TICKS = 1200;      // 60 s to reach a far chest
    private static final int WALK_STUCK_CHECKS = 4;          // 4 x 5 s without movement -> give up
    private static final int MAX_WALK_FAILURES = 2;          // walk failures before a chest is blacklisted
    private static final long MAP_REBUILD_MIN_MS = 30_000L;  // do not rescan an empty map more often

    private final SettingGroup sgGeneral = settings.getDefaultGroup();

    private final Setting<String> commandBefore = sgGeneral.add(new StringSetting.Builder()
        .name("command-before")
        .description("Команда при полном инвентаре (перед ней всегда отправляется #stop). Для склада CheatMine нужен /home — мгновенный телепорт в центр склада. Слэш необязателен.")
        .defaultValue("/home")
        .wide()
        .build()
    );

    private final Setting<String> commandAfter = sgGeneral.add(new StringSetting.Builder()
        .name("command-after")
        .description("Command sent after the items were placed into a chest. A leading slash is optional.")
        .defaultValue("/say Items stored")
        .wide()
        .build()
    );

    private final Setting<String> commandAfterSkid = sgGeneral.add(new StringSetting.Builder()
        .name("Command After Skid (обязательно)")
        .description("Обязательно. Отправляется после command-after. Можно вводить что угодно, например #mine minecraft:netherrack или #mine minecraft:diamond_ore. #pause и #resume не используются; перед command-before отправляется #stop.")
        .defaultValue("")
        .wide()
        .build()
    );

    private final Setting<List<Item>> exceptions = sgGeneral.add(new ItemListSetting.Builder()
        .name("exceptions")
        .description("Items to KEEP in the inventory. Everything else is put into the chest. Empty list = dump the whole inventory.")
        .defaultValue()
        .build()
    );

    private final Setting<Integer> radius = sgGeneral.add(new IntSetting.Builder()
        .name("radius")
        .description("Storage map scan radius. All (double) chests in this radius are remembered as a map for the whole session; only chests within vanilla reach are opened. Full chests are remembered until you leave the game or press Clear Memory.")
        .defaultValue(20)
        .range(1, 32)
        .sliderRange(1, 32)
        .build()
    );

    private final Setting<Boolean> returnToChest = sgGeneral.add(new BoolSetting.Builder()
        .name("return-to-chest")
        .description("Если ни один сундук не в радиусе — идти к ближайшему сундуку из карты через Baritone #goto. Без этого AutoSkid будет просто ждать, пока вы сами подойдёте к сундуку.")
        .defaultValue(true)
        .build()
    );

    private final Setting<Integer> delay = sgGeneral.add(new IntSetting.Builder()
        .name("click-delay")
        .description("Ticks between item moves.")
        .defaultValue(4)
        .range(1, 20)
        .sliderRange(1, 20)
        .build()
    );

    private final Setting<Integer> cooldown = sgGeneral.add(new IntSetting.Builder()
        .name("cooldown")
        .description("Ticks to wait before the next trigger can happen.")
        .defaultValue(40)
        .range(0, 200)
        .sliderRange(0, 200)
        .build()
    );

    // This Meteor version has no ButtonSetting, so Clear Memory is a momentary
    // toggle: turn it ON in the module menu -> memory is cleared and it turns itself OFF.
    private final Setting<Boolean> clearMemory = sgGeneral.add(new BoolSetting.Builder()
        .name("Clear Memory")
        .description("Включите (ON), чтобы очистить память забитых сундуков и карту хранилища. После очистки тумблер сам выключится. То же самое происходит при выходе из игры.")
        .defaultValue(false)
        .build()
    );

    public enum State {
        IDLE,
        SEARCH,
        WALK,
        WAIT_OPEN,
        CLOSE,
        MOVE,
        COOLDOWN
    }

    private enum ChestVerdict {
        ACCEPTS,
        TRULY_FULL,
        NO_SPACE_FOR_OURS
    }

    private State state = State.IDLE;

    /**
     * Storage memory of one dimension. Kept for the whole session: leaving the game
     * and the "Clear Memory" toggle wipe it, a dimension change only switches to
     * another bucket, so Nether &lt;-&gt; Overworld trips lose nothing.
     */
    private static final class DimensionMemory {
        final Set<BlockPos> fullChests = new HashSet<>();
        final Set<BlockPos> badChests = new HashSet<>();
        final Map<BlockPos, Integer> walkFailures = new HashMap<>();
        final List<BlockPos> chestMap = new ArrayList<>();
        boolean mapBuilt;
        int mapRadius = -1;
        long lastMapBuildMs;
    }

    private final Map<ResourceKey<Level>, DimensionMemory> memories = new HashMap<>();
    private DimensionMemory mem = new DimensionMemory();
    private ResourceKey<Level> activeDimension;

    // Per-cycle only.
    private final Set<BlockPos> cycleSkipped = new HashSet<>();

    private BlockPos target;
    private int timer;
    private int searchTicks;
    private int openTicks;
    private int closeTicks;
    private int moveTicks;
    private int pendingClickSlot = -1;
    private int pendingWaitCount;
    private int slotScanStart;
    private int lastDepositTotal;
    private int clicksWithoutProgress;
    private int walkTicks;
    private int walkStuckChecks;
    private Vec3 walkLastPos;
    private String pendingOptionalCommand;
    private int pendingOptionalTimer;

    // Episode = one "inventory became full -> dumped empty" run.
    private boolean episode;
    private int episodeTicks;
    private int failStreak;

    // After Command Before the server may teleport us (e.g. instant /home).
    // Searching right away would build the storage map at the mining spot,
    // before the teleport packet arrives. We wait until the horizontal position
    // actually changes (or a 2 s fallback expires).
    private boolean settlingAfterCommand;
    private int settleTicks;
    private Vec3 settleStartPos;

    private final Map<String, Long> logThrottle = new HashMap<>();

    // Diagnostics for long-running AFK tests: state transitions + heartbeat,
    // so a hang can be reconstructed from the log file alone.
    private State lastLoggedState;
    private long totalTicks;
    private long lastStateLogTick = -100;

    public AutoSkidModule() {
        super(AutoBaritoneAddon.CATEGORY, "AutoSkid", "On a full inventory: run a command, find a nearby non-full chest, dump the whole inventory into it, run another command.");
    }

    @Override
    public void onActivate() {
        AutoSkidLog.ensureCreated();
        checkClearMemoryRequest();
        resetCycle();
        logSessionStart("активация модуля");
    }

    @Override
    public void onDeactivate() {
        stopWalking();
        // Only close a menu we are actively using; do not yank the player's own chest screen.
        if (state != State.IDLE) closeChestQuiet();
        resetCycle();
    }

    @EventHandler
    private void onGameLeft(GameLeftEvent event) {
        clearMemory("выход из игры");
        resetCycle();
    }

    @EventHandler
    private void onGameJoined(GameJoinedEvent event) {
        clearMemory("вход в мир");
        resetCycle();
        logSessionStart("вход в мир");
    }

    private void checkClearMemoryRequest() {
        if (Boolean.TRUE.equals(clearMemory.get())) {
            clearMemory.set(false);
            clearMemory("кнопка Clear Memory");
        }
    }

    private void clearMemory(String reason) {
        memories.clear();
        mem = new DimensionMemory();
        activeDimension = null;
        cycleSkipped.clear();

        stopWalking();
        closeChestQuiet();
        resetCycle();

        AutoSkidLog.ensureCreated();
        AutoSkidLog.log("[i] Память забитых сундуков очищена (" + reason + "). Карта будет перестроена при следующем поиске.");
    }

    @EventHandler
    private void onTick(TickEvent.Pre event) {
        try {
            onTickInternal(event);
        } catch (Throwable t) {
            DiagLog.logThrowable("AutoSkidModule.onTick state=" + state + " target=" + format(target), t);
        }
    }

    private void onTickInternal(TickEvent.Pre event) {
        if (mc.player == null || mc.level == null) return;

        checkClearMemoryRequest();

        ResourceKey<Level> dimension = mc.level.dimension();
        if (!dimension.equals(activeDimension)) {
            if (activeDimension != null) {
                AutoSkidLog.log("[i] Смена измерения — у каждого мира своя память сундуков, старая сохранена.");
            }
            mem = memories.computeIfAbsent(dimension, key -> new DimensionMemory());
            activeDimension = dimension;
            stopWalking();
            closeChestQuiet();
            resetCycle();
        }

        // Death / respawn must never leave the cycle half-done. Chest memory survives.
        if (mc.player.isDeadOrDying() || mc.player.getHealth() <= 0.0f) {
            handleDeath();
            return;
        }

        totalTicks++;
        logStateTransitionIfChanged();
        if (totalTicks % 1200 == 0) logHeartbeat();

        tickOptionalCommand();

        if (timer > 0) timer--;

        if (episode) {
            if (++episodeTicks > EPISODE_TIMEOUT_TICKS) {
                AutoSkidLog.log("[!] Цикл длится слишком долго — сбрасываю и начинаю заново. Осталось предметов: " + depositableTotal()
                    + ". state=" + state + " target=" + format(target) + " pos=" + posStr() + ".");
                stopWalking();
                closeChestQuiet();
                endEpisode();
                startBackoff(true);
                return;
            }
        }

        switch (state) {
            case COOLDOWN -> {
                if (timer <= 0) state = State.IDLE;
            }
            case IDLE -> tickIdle();
            case SEARCH -> searchAndOpen();
            case WALK -> tickWalk();
            case WAIT_OPEN -> waitForChest();
            case CLOSE -> tickClose();
            case MOVE -> moveItems();
        }
    }

    private void handleDeath() {
        if (state == State.IDLE && !episode) return;

        stopWalking();
        closeChestQuiet();
        endEpisode();

        state = State.IDLE;
        target = null;
        timer = 60;
        cycleSkipped.clear();
        pendingClickSlot = -1;
        pendingWaitCount = 0;
        pendingOptionalCommand = null;
        pendingOptionalTimer = 0;
        moveTicks = 0;
        walkTicks = 0;
        walkStuckChecks = 0;
        settlingAfterCommand = false;
        settleStartPos = null;
        settleTicks = 0;

        AutoSkidLog.log("[!] Смерть/возрождение — цикл сброшен, память сундуков сохранена.");
    }

    private void tickIdle() {
        if (!isInventoryFull() || !hasItemsToDeposit()) {
            endEpisode();
            return;
        }
        if (!isCommandAfterSkidSet()) {
            logThrottled("after-skid-empty",
                "[!] Command After Skid пуст — AutoSkid не запускается. Заполните его (например #mine minecraft:netherrack).", 30_000L);
            return;
        }
        if (timer > 0) return;

        if (!episode) beginEpisode();
        startCycle();
    }

    private void tickOptionalCommand() {
        if (pendingOptionalCommand == null) return;
        if (--pendingOptionalTimer > 0) return;

        String command = pendingOptionalCommand;
        pendingOptionalCommand = null;
        pendingOptionalTimer = 0;
        AutoSkidLog.log("[x] Прописываю Command After Skid...");
        sendOptionalCommandOrChat(command);
        AutoSkidLog.log("[x] Ожидаю заполнения инвентаря...");
    }

    private void beginEpisode() {
        episode = true;
        episodeTicks = 0;
        failStreak = 0;

        String before = commandBefore.get();
        settlingAfterCommand = before != null && !before.trim().isEmpty();
        settleTicks = 0;
        settleStartPos = mc.player == null ? null : mc.player.position();

        AutoSkidLog.log("[x] Инвентарь забился.");
        String cfg = configSnapshot();
        AutoSkidLog.log("[cfg] " + cfg);
        DiagLog.log("[cfg] " + cfg);
        // Hard order: Baritone must be stopped before Command Before (e.g. /home)
        // is sent, otherwise Baritone can move the player and cancel the teleport.
        sendChat("#stop");
        AutoSkidLog.log("[x] Прописываю Command Before...");
        sendCommand(before);
    }

    private void endEpisode() {
        if (!episode) return;
        episode = false;
        episodeTicks = 0;
        failStreak = 0;
        settlingAfterCommand = false;
        settleStartPos = null;
        settleTicks = 0;
    }

    private void startCycle() {
        cycleSkipped.clear();
        target = null;
        pendingOptionalCommand = null;
        pendingOptionalTimer = 0;
        enterSearch();
    }

    private void enterSearch() {
        state = State.SEARCH;
        searchTicks = 0;
        target = null;
        logThrottled("search", "[x] Ищу сундук...", 2000L);
    }

    private void closeAndSearch() {
        closeChestQuiet();
        state = State.CLOSE;
        closeTicks = 0;
    }

    private void tickClose() {
        if (mc.player == null) return;

        closeTicks++;
        if (!isChestOpen()) {
            enterSearch();
            return;
        }

        // Never spam close packets every tick.
        if (closeTicks == 1 || (closeTicks <= CLOSE_TIMEOUT_TICKS && closeTicks % 10 == 0)
            || (closeTicks > CLOSE_TIMEOUT_TICKS && closeTicks % 40 == 0)) {
            mc.player.closeContainer();
        }

        if (closeTicks == CLOSE_TIMEOUT_TICKS) {
            logThrottled("close-slow", "[!] Меню сундука не закрывается (лаг сервера?) — продолжаю попытки.", 10_000L);
        }
        if (closeTicks > CLOSE_TIMEOUT_TICKS + 200) {
            AutoSkidLog.log("[!] Не удалось закрыть меню сундука — ухожу в ожидание.");
            startBackoff(false);
        }
    }

    private void searchAndOpen() {
        if (isSettlingAfterCommand()) return;

        if (timer > 0) return;

        if (isChestOpen()) {
            // Never open a new chest while a menu is still open (that was a hang source).
            state = State.CLOSE;
            closeTicks = 0;
            return;
        }

        ensureMapBuilt();

        List<BlockPos> candidates = new ArrayList<>(mem.chestMap);
        candidates.sort(Comparator.comparingDouble(this::distanceSqToChest));

        List<BlockPos> dead = new ArrayList<>();
        int reachable = 0;
        BlockPos chosen = null;
        BlockPos nearestFar = null;

        for (BlockPos pos : candidates) {
            if (mem.fullChests.contains(pos) || mem.badChests.contains(pos) || cycleSkipped.contains(pos)) continue;

            // Unloaded chunks report air: never treat that as "chest destroyed".
            if (!mc.level.isLoaded(pos)) {
                if (nearestFar == null) nearestFar = pos;
                continue;
            }

            BlockState blockState = mc.level.getBlockState(pos);
            if (!(blockState.getBlock() instanceof ChestBlock)) {
                dead.add(pos); // chest was destroyed / replaced — forget it
                continue;
            }

            if (!isReachable(pos)) {
                if (nearestFar == null) nearestFar = pos;
                continue;
            }
            reachable++;

            Container inventory = getChestInventory(pos, blockState);
            if (inventory == null) {
                cycleSkipped.add(pos);
                continue;
            }

            ChestVerdict verdict = judgeChest(inventory);
            if (verdict == ChestVerdict.ACCEPTS) {
                chosen = pos;
                break;
            }
            if (verdict == ChestVerdict.TRULY_FULL) {
                markFull(pos);
            } else {
                skipForThisCycle(pos, "есть место, но не под мои предметы");
            }
        }

        if (!dead.isEmpty()) mem.chestMap.removeAll(dead);

        if (chosen != null) {
            searchTicks = 0;
            target = chosen;
            DiagLog.log("[search] chosen=(" + format(chosen) + ") reachable=" + reachable
                + " candidates=" + candidates.size() + " mapSize=" + mem.chestMap.size()
                + " full=" + mem.fullChests.size() + " bad=" + mem.badChests.size()
                + " cycleSkipped=" + cycleSkipped.size() + " pos=" + posStr() + ".");
            AutoSkidLog.log("[x] Нашел! (" + format(target) + ")");
            openChest(chosen);
            state = State.WAIT_OPEN;
            openTicks = 0;
            return;
        }

        if (nearestFar != null && returnToChest.get()) {
            searchTicks = 0;
            startWalk(nearestFar);
            return;
        }

        if (searchTicks++ < 20) return;
        diagnoseAndFail(reachable);
    }

    /**
     * True while we still wait for the Command Before teleport to land.
     * Horizontal movement only: falling after #stop must not count as a teleport.
     */
    private boolean isSettlingAfterCommand() {
        if (!settlingAfterCommand) return false;

        settleTicks++;

        boolean teleported = false;
        if (settleStartPos != null && mc.player != null) {
            Vec3 now = mc.player.position();
            double dx = now.x - settleStartPos.x;
            double dz = now.z - settleStartPos.z;
            teleported = dx * dx + dz * dz > 4.0;
        }

        if (!teleported && settleTicks < 40) return true;

        settlingAfterCommand = false;
        settleStartPos = null;
        if (teleported) {
            AutoSkidLog.log("[i] Телепорт после Command Before получен — ищу сундуки на месте.");
        }
        return false;
    }

    private void ensureMapBuilt() {
        int r = radius.get();
        long now = System.currentTimeMillis();

        if (mem.mapBuilt && mem.mapRadius == r) {
            // Keep a non-empty map forever (walk-back). Re-scan only an empty map, rarely.
            if (!mem.chestMap.isEmpty()) return;
            if (now - mem.lastMapBuildMs < MAP_REBUILD_MIN_MS) return;
        }

        mem.mapBuilt = true;
        mem.mapRadius = r;
        mem.lastMapBuildMs = now;
        mem.chestMap.clear();

        Set<BlockPos> seen = new HashSet<>();
        BlockPos origin = mc.player.blockPosition();

        for (int dx = -r; dx <= r; dx++) {
            for (int dy = -r; dy <= r; dy++) {
                for (int dz = -r; dz <= r; dz++) {
                    BlockPos pos = origin.offset(dx, dy, dz);
                    if (!mc.level.isLoaded(pos)) continue;
                    BlockState blockState = mc.level.getBlockState(pos);
                    if (!(blockState.getBlock() instanceof ChestBlock)) continue;
                    if (!(mc.level.getBlockEntity(pos) instanceof BaseContainerBlockEntity)) continue;

                    BlockPos canonical = canonicalChest(pos, blockState);
                    if (canonical != null && seen.add(canonical)) {
                        mem.chestMap.add(canonical);
                    }
                }
            }
        }

        AutoSkidLog.log("[i] Карта хранилища построена: сундуков (даблов) найдено " + mem.chestMap.size() + " в радиусе " + r + ".");
        if (mem.chestMap.isEmpty()) {
            AutoSkidLog.log("[!] В радиусе " + r + " сундуков нет — увеличьте radius или подойдите к хранилищу.");
        }
    }

    private BlockPos canonicalChest(BlockPos pos, BlockState blockState) {
        if (!(blockState.getBlock() instanceof ChestBlock)) return null;
        ChestType type = blockState.getValue(ChestBlock.TYPE);
        if (type == ChestType.RIGHT) {
            return pos.relative(ChestBlock.getConnectedDirection(blockState)).immutable();
        }
        return pos.immutable();
    }

    private Container getChestInventory(BlockPos pos, BlockState blockState) {
        if (!(blockState.getBlock() instanceof ChestBlock chestBlock)) return null;
        return ChestBlock.getContainer(chestBlock, blockState, mc.level, pos, true);
    }

    private void openChest(BlockPos pos) {
        if (mc.player == null) return;

        Vec3 center = Vec3.atCenterOf(pos);
        BlockPos targetPos = pos.immutable();

        // Rotate through Meteor's rotation manager: it sends a real look packet
        // first and only then runs the callback. Sending the use-item packet with
        // a snapped head rotation (setYRot) is what strict anticheats flag/reject.
        Rotations.rotate(Rotations.getYaw(center), Rotations.getPitch(center), 10, () -> {
            if (mc.player == null || state != State.WAIT_OPEN) {
                DiagLog.log("[open] callback dropped: player=" + (mc.player != null) + " state=" + state + " target=" + format(targetPos) + ".");
                return;
            }
            if (!targetPos.equals(target) || isChestOpen()) {
                DiagLog.log("[open] callback dropped: targetNow=" + format(target) + " chestOpen=" + isChestOpen() + " target=" + format(targetPos) + ".");
                return;
            }

            DiagLog.log("[open] interact sent target=" + format(targetPos)
                + " dist~" + Math.round(Math.sqrt(distanceSqToChest(targetPos))) + "м pos=" + posStr() + ".");
            BlockHitResult hit = new BlockHitResult(center, Direction.UP, targetPos, false);
            BlockUtils.interact(hit, InteractionHand.MAIN_HAND, true);
        });
    }

    // ------------------------------------------------------------------
    // Walking to a far chest (Baritone #goto). Only used when nothing is in reach.
    // ------------------------------------------------------------------

    private void startWalk(BlockPos pos) {
        target = pos.immutable();
        state = State.WALK;
        walkTicks = 0;
        walkStuckChecks = 0;
        walkLastPos = mc.player.position();
        logThrottled("walk", "[x] Сундук не в радиусе — иду к нему (Baritone #goto): (" + format(pos) + "), дистанция ~"
            + Math.round(Math.sqrt(distanceSqToChest(pos))) + "м, позиция " + posStr() + ".", 5000L);
        sendChat("#goto " + pos.getX() + " " + pos.getY() + " " + pos.getZ());
        DiagLog.log("[walk] #goto " + format(pos) + " dist~"
            + Math.round(Math.sqrt(distanceSqToChest(pos))) + "м pos=" + posStr() + ".");
    }

    private void tickWalk() {
        if (mc.player == null || mc.level == null) return;

        walkTicks++;

        if (isChestOpen()) {
            // Something opened a menu while we were walking: stop moving first.
            sendChat("#stop");
            state = State.CLOSE;
            closeTicks = 0;
            return;
        }

        BlockPos pos = target;
        if (pos == null) {
            enterSearch();
            return;
        }

        if (isReachable(pos)) {
            // Stop Baritone so it cannot drag us away while looting.
            sendChat("#stop");
            mem.walkFailures.remove(pos);

            BlockState blockState = mc.level.getBlockState(pos);
            if (!(blockState.getBlock() instanceof ChestBlock)) {
                mem.chestMap.remove(pos);
                enterSearch();
                return;
            }

            Container chest = getChestInventory(pos, blockState);
            if (chest == null) {
                skipForThisCycle(pos, "нет доступа к содержимому");
                enterSearch();
                return;
            }

            ChestVerdict verdict = judgeChest(chest);
            if (verdict != ChestVerdict.ACCEPTS) {
                if (verdict == ChestVerdict.TRULY_FULL) markFull(pos);
                else skipForThisCycle(pos, "есть место, но не под мои предметы");
                enterSearch();
                return;
            }

            AutoSkidLog.log("[x] Нашел! (" + format(pos) + ")");
            openChest(pos);
            state = State.WAIT_OPEN;
            openTicks = 0;
            return;
        }

        if (walkTicks % 100 == 0) {
            Vec3 now = mc.player.position();
            if (walkLastPos != null && now.distanceToSqr(walkLastPos) < 1.0) walkStuckChecks++;
            else walkStuckChecks = 0;
            walkLastPos = now;
        }

        if (walkTicks > WALK_TIMEOUT_TICKS || walkStuckChecks >= WALK_STUCK_CHECKS) {
            failWalk();
        }
    }

    private void failWalk() {
        BlockPos pos = target;
        sendChat("#stop");
        target = null;

        if (pos != null) {
            int fails = mem.walkFailures.merge(pos, 1, Integer::sum);
            if (fails >= MAX_WALK_FAILURES) {
                mem.walkFailures.remove(pos);
                mem.badChests.add(pos);
                AutoSkidLog.log("[!] Не смог дойти до сундука " + fails + " раза — больше не пытаюсь (до сброса памяти): (" + format(pos) + ")."
                    + " ticks=" + walkTicks + " stuckChecks=" + walkStuckChecks + " pos=" + posStr() + ".");
            } else {
                skipForThisCycle(pos, "не дошёл за отведённое время");
            }
        }

        enterSearch();
    }

    private void stopWalking() {
        if (state == State.WALK) sendChat("#stop");
        walkTicks = 0;
        walkStuckChecks = 0;
        walkLastPos = null;
    }

    // ------------------------------------------------------------------
    // Deposit
    // ------------------------------------------------------------------

    private void waitForChest() {
        if (++openTicks > OPEN_TIMEOUT_TICKS) {
            skipForThisCycle(target, "не смог открыть");
            closeAndSearch();
            return;
        }

        if (!isChestOpen()) {
            // Only a couple of gentle retries: no packet spam for anti-cheat.
            if (target != null && (openTicks == 20 || openTicks == 40)) {
                AutoSkidLog.log("[open] Повтор открытия на тике " + openTicks + ": (" + format(target) + "), дистанция ~"
                    + Math.round(Math.sqrt(distanceSqToChest(target))) + "м, позиция " + posStr() + ".");
                openChest(target);
            }
            return;
        }

        if (!(mc.player.containerMenu instanceof ChestMenu chestMenu)) {
            closeAndSearch();
            return;
        }

        ChestVerdict verdict = judgeChest(chestMenu.getContainer());
        if (verdict != ChestVerdict.ACCEPTS) {
            if (verdict == ChestVerdict.TRULY_FULL) markFull(target);
            else skipForThisCycle(target, "есть место, но не под мои предметы");
            closeAndSearch();
            return;
        }

        state = State.MOVE;
        moveTicks = delay.get();
        pendingClickSlot = -1;
        pendingWaitCount = 0;
        slotScanStart = 0;
        lastDepositTotal = depositableTotal();
        clicksWithoutProgress = 0;
        AutoSkidLog.log("[x] Складываю... (" + format(target) + ")");
    }

    private void moveItems() {
        if (!isChestOpen()) {
            if (!hasItemsToDeposit()) {
                finishSuccess();
            } else {
                AutoSkidLog.log("[!] Меню сундука закрылось, а предметы еще остались — ищу сундук дальше...");
                closeAndSearch();
            }
            return;
        }

        if (--moveTicks > 0) return;
        moveTicks = delay.get();

        if (!(mc.player.containerMenu instanceof ChestMenu chestMenu)) {
            closeAndSearch();
            return;
        }
        Container chest = chestMenu.getContainer();
        int total = depositableTotal();

        if (pendingClickSlot != -1) {
            if (total < lastDepositTotal) {
                lastDepositTotal = total;
                clicksWithoutProgress = 0;
                pendingClickSlot = -1;
                pendingWaitCount = 0;
            } else if (++pendingWaitCount < 20) {
                // Give slow servers ~4 seconds (20 * click-delay) to update the inventory.
                return;
            } else {
                // Click had no effect: rotate the scan start so one stubborn
                // slot cannot block the whole chest forever.
                int failedSlot = pendingClickSlot;
                slotScanStart = (pendingClickSlot + 1) % 36;
                pendingClickSlot = -1;
                pendingWaitCount = 0;
                clicksWithoutProgress++;
                DiagLog.log("[move] клик без эффекта: slot=" + failedSlot + " count=" + clicksWithoutProgress
                    + " total=" + total + " chest=" + format(target) + ".");

                if (clicksWithoutProgress >= 6) {
                    AutoSkidLog.log("[move] Нет прогресса после " + clicksWithoutProgress
                        + " кликов без эффекта (слот " + failedSlot + "), предметов осталось " + total
                        + ", сундук (" + format(target) + "), позиция " + posStr() + ".");
                    skipForThisCycle(target, "не принимает предметы (нет прогресса)");
                    closeAndSearch();
                    return;
                }
            }
        }

        int chosenSlot = -1;
        for (int n = 0; n < 36; n++) {
            int i = (slotScanStart + n) % 36;
            ItemStack stack = mc.player.getInventory().getItem(i);
            if (!isDepositable(stack)) continue;
            if (!canAccept(chest, stack.getItem())) continue;
            chosenSlot = i;
            break;
        }

        if (chosenSlot == -1) {
            if (hasItemsToDeposit()) {
                ChestVerdict verdict = judgeChest(chest);
                if (verdict == ChestVerdict.TRULY_FULL) {
                    markFull(target);
                    AutoSkidLog.log("[x] Сложил, но место в сундуке кончилось. Ищу новый сундук...");
                } else {
                    skipForThisCycle(target, "нет места под оставшиеся предметы");
                    AutoSkidLog.log("[x] Сложил (частично), но под оставшиеся предметы места нет. Ищу новый сундук...");
                }
                closeAndSearch();
            } else {
                AutoSkidLog.log("[x] Сложил!");
                finishSuccess();
            }
            return;
        }

        pendingClickSlot = chosenSlot;
        pendingWaitCount = 0;
        lastDepositTotal = total;
        ItemStack clicked = mc.player.getInventory().getItem(chosenSlot);
        DiagLog.log("[move] click slot=" + chosenSlot + " item=" + BuiltInRegistries.ITEM.getKey(clicked.getItem())
            + " x" + clicked.getCount() + " totalBefore=" + total + " chest=" + format(target) + ".");
        InvUtils.shiftClick().slotId(SlotUtils.indexToId(chosenSlot));
    }

    private void skipForThisCycle(BlockPos pos, String why) {
        if (pos == null) return;
        if (cycleSkipped.add(pos.immutable())) {
            AutoSkidLog.log("[!] Пропускаю сундук в этом цикле (" + format(pos) + "): " + why + ".");
        }
    }

    private void markFull(BlockPos pos) {
        if (pos == null) return;
        if (mem.fullChests.add(pos.immutable())) {
            AutoSkidLog.log("[i] Сундук забит, вношу в память и больше не трогаю: (" + format(pos) + ")");
        }
    }

    private ChestVerdict judgeChest(Container chest) {
        if (chest == null) return ChestVerdict.NO_SPACE_FOR_OURS;
        if (canAcceptAny(chest)) return ChestVerdict.ACCEPTS;
        if (!hasAnyCapacity(chest)) return ChestVerdict.TRULY_FULL;
        return ChestVerdict.NO_SPACE_FOR_OURS;
    }

    private boolean canAcceptAny(Container chest) {
        if (chest == null || mc.player == null) return false;

        Set<Item> types = new LinkedHashSet<>();
        for (int i = 0; i <= 35; i++) {
            ItemStack stack = mc.player.getInventory().getItem(i);
            if (isDepositable(stack)) types.add(stack.getItem());
        }

        for (Item item : types) {
            if (canAccept(chest, item)) return true;
        }
        return false;
    }

    /** True if the chest has an empty slot (any item fits) or a partial stack (could accept more). */
    private boolean hasAnyCapacity(Container chest) {
        for (int i = 0; i < chest.getContainerSize(); i++) {
            ItemStack stack = chest.getItem(i);
            if (stack.isEmpty()) return true;
            if (stack.getCount() < stack.getMaxStackSize()) return true;
        }
        return false;
    }

    private boolean canAccept(Container chest, Item item) {
        for (int i = 0; i < chest.getContainerSize(); i++) {
            ItemStack stack = chest.getItem(i);
            if (stack.isEmpty()) return true;
            if (stack.getItem() == item && stack.getCount() < stack.getMaxStackSize()) return true;
        }
        return false;
    }

    /** Items AutoSkid keeps in the inventory (its exceptions setting). Used by AutoDrop. */
    public boolean isKeptItem(Item item) {
        return item != null && exceptions.get().contains(item);
    }

    private boolean isDepositable(ItemStack stack) {
        return stack != null && !stack.isEmpty() && !exceptions.get().contains(stack.getItem());
    }

    private boolean hasItemsToDeposit() {
        if (mc.player == null) return false;
        for (int i = 0; i <= 35; i++) {
            if (isDepositable(mc.player.getInventory().getItem(i))) return true;
        }
        return false;
    }

    private int depositableTotal() {
        if (mc.player == null) return 0;
        int total = 0;
        for (int i = 0; i <= 35; i++) {
            ItemStack stack = mc.player.getInventory().getItem(i);
            if (isDepositable(stack)) total += stack.getCount();
        }
        return total;
    }

    /** True when every main-inventory/hotbar slot is occupied (armor/offhand ignored). */
    private boolean isInventoryFull() {
        if (mc.player == null) return false;
        for (int i = 0; i <= 35; i++) {
            if (mc.player.getInventory().getItem(i).isEmpty()) return false;
        }
        return true;
    }

    private boolean isChestOpen() {
        return mc.player != null && mc.player.containerMenu instanceof ChestMenu;
    }

    private boolean isReachable(BlockPos pos) {
        return distanceSqToChest(pos) <= 4.5 * 4.5;
    }

    private double distanceSqToChest(BlockPos pos) {
        if (mc.player == null) return Double.MAX_VALUE;
        Vec3 eye = mc.player.getEyePosition();
        double cx = Math.max(pos.getX(), Math.min(eye.x, pos.getX() + 1.0));
        double cy = Math.max(pos.getY(), Math.min(eye.y, pos.getY() + 1.0));
        double cz = Math.max(pos.getZ(), Math.min(eye.z, pos.getZ() + 1.0));
        return eye.distanceToSqr(cx, cy, cz);
    }

    private String format(BlockPos pos) {
        return pos == null ? "?" : pos.getX() + ", " + pos.getY() + ", " + pos.getZ();
    }

    /**
     * No usable chest left in this attempt. Logs exactly why once, then backs off
     * (exponentially). The storage map stays in memory on purpose: it is needed to
     * walk back to the chests after mining far away.
     */
    private void diagnoseAndFail(int reachable) {
        int mapSize = mem.chestMap.size();
        int full = 0;
        int bad = 0;
        for (BlockPos pos : mem.chestMap) {
            if (mem.fullChests.contains(pos)) full++;
            if (mem.badChests.contains(pos)) bad++;
        }

        String reason;
        if (mapSize == 0) {
            reason = "карта пуста (в радиусе " + radius.get() + " сундуков нет)";
        } else if (full >= mapSize) {
            reason = "все сундуки в памяти забиты (" + full + "/" + mapSize + ") — почистите память или добавьте сундуки";
        } else if (reachable == 0) {
            reason = "ни один сундук из карты не в радиусе досягаемости (карта " + mapSize
                + (returnToChest.get() ? ", не смог дойти" : ", включите return-to-chest") + ")";
        } else {
            reason = "нет подходящего сундука (карта " + mapSize + ", забито " + full
                + ", недоступно " + bad + ", достижимо " + reachable + ")";
        }

        AutoSkidLog.log("[!] Не нашел куда сложить: " + reason + ". Осталось предметов: " + depositableTotal()
            + ". Позиция: " + posStr() + ".");

        if (!hasItemsToDeposit()) {
            finishSuccess();
            return;
        }
        startBackoff(false);
    }

    private void startBackoff(boolean longBackoff) {
        failStreak = Math.min(failStreak + 1, 5);
        int base = Math.max(cooldown.get(), 40);
        int ticks = longBackoff ? 600 : Math.min(base * (1 << (failStreak - 1)), 600);

        state = State.COOLDOWN;
        timer = ticks;
        target = null;
        cycleSkipped.clear();
        pendingClickSlot = -1;
        pendingWaitCount = 0;
        moveTicks = 0;
        walkTicks = 0;
        walkStuckChecks = 0;
        walkLastPos = null;
    }

    private void finishSuccess() {
        stopWalking();
        closeChestQuiet();
        AutoSkidLog.log("[x] Инвентарь пуст!");
        AutoSkidLog.log("[diag] Выгрузка завершена: kept-предметов осталось " + keptTotal() + ", позиция " + posStr() + ".");
        DiagLog.log("[finish] kept=" + keptTotal() + " pos=" + posStr() + " dim="
            + (mc.level == null ? "?" : mc.level.dimension().identifier()) + ".");
        AutoSkidLog.log("[x] Прописываю Command After...");
        sendCommand(commandAfter.get());

        // STRICT ORDER: Command After Skid is scheduled (and sent 12 ticks later)
        // only after Command After has been sent above. Never reorder these lines.
        scheduleOptionalCommandOrChat(commandAfterSkid.get());

        endEpisode();
        state = State.COOLDOWN;
        timer = cooldown.get();
        target = null;
        cycleSkipped.clear();
        pendingClickSlot = -1;
        pendingWaitCount = 0;
    }

    private void closeChestQuiet() {
        if (mc.player == null) return;
        if (isChestOpen()) mc.player.closeContainer();
    }

    private void resetCycle() {
        state = State.IDLE;
        target = null;
        timer = 0;
        searchTicks = 0;
        openTicks = 0;
        closeTicks = 0;
        moveTicks = 0;
        pendingClickSlot = -1;
        pendingWaitCount = 0;
        slotScanStart = 0;
        lastDepositTotal = 0;
        clicksWithoutProgress = 0;
        walkTicks = 0;
        walkStuckChecks = 0;
        walkLastPos = null;
        cycleSkipped.clear();
        pendingOptionalCommand = null;
        pendingOptionalTimer = 0;
        episode = false;
        episodeTicks = 0;
        failStreak = 0;
        settlingAfterCommand = false;
        settleStartPos = null;
        settleTicks = 0;
        lastLoggedState = State.IDLE;
    }

    private void sendCommand(String raw) {
        String command = raw == null ? "" : raw.trim();
        if (command.isEmpty() || mc.getConnection() == null) return;
        if (command.startsWith("/")) command = command.substring(1);
        mc.getConnection().sendCommand(command);
    }

    private boolean isCommandAfterSkidSet() {
        String value = commandAfterSkid.get();
        return value != null && !value.trim().isEmpty();
    }

    private void scheduleOptionalCommandOrChat(String raw) {
        String command = raw == null ? "" : raw.trim();
        if (command.isEmpty()) return;
        pendingOptionalCommand = command;
        pendingOptionalTimer = 12;
    }

    private void sendOptionalCommandOrChat(String raw) {
        String command = raw == null ? "" : raw.trim();
        if (command.isEmpty() || mc.getConnection() == null) return;
        if (command.startsWith("#")) mc.getConnection().sendChat(command);
        else sendCommand(command);
    }

    private void sendChat(String message) {
        String msg = message == null ? "" : message.trim();
        if (msg.isEmpty() || mc.getConnection() == null) return;
        mc.getConnection().sendChat(msg);
    }

    // ------------------------------------------------------------------
    // Diagnostics (for debugging long AFK sessions from the log file alone)
    // ------------------------------------------------------------------

    private void logSessionStart(String why) {
        String modVersion = FabricLoader.getInstance().getModContainer("autobaritone")
            .map(c -> c.getMetadata().getVersion().getFriendlyString()).orElse("?");
        String mcVersion = FabricLoader.getInstance().getModContainer("minecraft")
            .map(c -> c.getMetadata().getVersion().getFriendlyString()).orElse("?");

        String player = mc.player == null ? "none" : mc.player.getName().getString();
        String dim = mc.level == null ? "none" : mc.level.dimension().identifier().toString();

        String line = "[start] " + why + ": AutoBaritone " + modVersion + ", Minecraft " + mcVersion
            + ", игрок=" + player + ", измерение=" + dim + ", позиция=" + posStr();
        AutoSkidLog.log(line);
        DiagLog.log(line);
    }

    private void logStateTransitionIfChanged() {
        if (lastLoggedState == null) {
            lastLoggedState = state;
            return;
        }
        if (state == lastLoggedState) return;

        State from = lastLoggedState;
        lastLoggedState = state;

        // Rate limit: a pathological state loop must not flood the file every tick.
        if (totalTicks - lastStateLogTick < 5) return;
        lastStateLogTick = totalTicks;

        String line = "[st] " + from + " -> " + state
            + " pos=" + posStr()
            + " dim=" + (mc.level == null ? "?" : mc.level.dimension().identifier())
            + " items=" + depositableTotal()
            + " target=" + format(target)
            + " timer=" + timer
            + " episodeTicks=" + episodeTicks;
        AutoSkidLog.log(line);
        DiagLog.log(line);
    }

    private void logHeartbeat() {
        AutoSkidLog.log("[hb] t=" + totalTicks
            + " state=" + state
            + " pos=" + posStr()
            + " items=" + depositableTotal()
            + " target=" + format(target)
            + " timer=" + timer
            + " episode=" + episode
            + " episodeTicks=" + episodeTicks);
    }

    private String posStr() {
        if (mc.player == null) return "?";
        Vec3 p = mc.player.position();
        return String.format(Locale.ROOT, "(%.1f, %.1f, %.1f)", p.x, p.y, p.z);
    }

    private String configSnapshot() {
        StringBuilder exc = new StringBuilder("[");
        boolean first = true;
        for (Item item : exceptions.get()) {
            if (!first) exc.append(",");
            first = false;
            exc.append(BuiltInRegistries.ITEM.getKey(item));
        }
        exc.append("]");

        return "before='" + commandBefore.get() + "'"
            + " after='" + commandAfter.get() + "'"
            + " afterSkid='" + commandAfterSkid.get() + "'"
            + " exc=" + exc
            + " radius=" + radius.get()
            + " clickDelay=" + delay.get()
            + " cooldown=" + cooldown.get()
            + " returnToChest=" + returnToChest.get();
    }

    private int keptTotal() {
        if (mc.player == null) return 0;
        int total = 0;
        for (int i = 0; i <= 35; i++) {
            ItemStack stack = mc.player.getInventory().getItem(i);
            if (!stack.isEmpty() && exceptions.get().contains(stack.getItem())) total += stack.getCount();
        }
        return total;
    }

    private void logThrottled(String key, String message, long intervalMs) {
        long now = System.currentTimeMillis();
        Long last = logThrottle.get(key);
        if (last != null && now - last < intervalMs) return;
        logThrottle.put(key, now);
        AutoSkidLog.log(message);
    }

    public State getState() {
        return state;
    }

    public String getHudState() {
        return switch (state) {
            case IDLE -> {
                if (!isInventoryFull()) yield "IDLE";
                if (!isCommandAfterSkidSet()) yield "SET CMD";
                if (hasItemsToDeposit()) yield "READY";
                yield "NO ITEMS";
            }
            case SEARCH -> "SEARCH";
            case WALK -> "WALK";
            case WAIT_OPEN -> "OPEN";
            case CLOSE -> "CLOSE";
            case MOVE -> "MOVE";
            case COOLDOWN -> "WAIT " + timer;
        };
    }

    public String getHudTarget() {
        return target == null ? "" : format(target);
    }
}
