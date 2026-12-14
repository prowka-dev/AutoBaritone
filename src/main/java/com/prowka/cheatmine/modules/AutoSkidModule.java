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
 *   Baritone mines -> inventory fills -> AutoSkid stops Baritone, teleports to
 *   the storage, dumps everything into the fixed 18-double-chest storage
 *   (never touching chests remembered as full) -> restarts Baritone.
 *
 * The storage is strictly the standard CheatMine room around /home: only double
 * chests in a small box around the teleport point are accepted, and only if
 * there are exactly 18 of them. No walking, no random chests.
 *
 * Hang protection (everything below is bounded by a tick/timeout):
 *  - "full" memory is never lost between cycles; cleared only on world leave/join
 *    or the "Clear Memory" toggle (dimensions keep separate memory buckets);
 *  - the storage map itself is kept in memory too;
 *  - sent commands are not spammed on retries (episode concept);
 *  - chest menu closing is rate-limited and has a hard timeout;
 *  - clicks that do not move any items are detected and the slot/chest is rotated/skipped;
 *  - death / respawn resets the cycle but keeps the chest memory;
 *  - search failures use exponential backoff; a whole deposit episode has a hard time limit.
 */
public class AutoSkidModule extends Module {
    private static final int EPISODE_TIMEOUT_TICKS = 6000;   // 5 min for a single full inventory dump
    private static final int CLOSE_TIMEOUT_TICKS = 100;      // menu refuses to close -> give up for now
    private static final int OPEN_TIMEOUT_TICKS = 60;        // chest refuses to open
    private static final int STORAGE_SCAN_HORIZONTAL = 4;    // scan box around /home (room is 5x3)
    private static final int STORAGE_SCAN_VERTICAL = 4;      // room is 4 high
    private static final int STORAGE_DOUBLES = 18;           // exactly 9 doubles per side
    private static final int STORAGE_SEARCH_TICKS = 200;     // 10 s to let chunks load and find all 18
    private static final long MAP_REBUILD_MIN_MS = 1_000L;   // retry an invalid map once per second
    private static final int CLICK_DELAY_TICKS = 4;          // fixed pause between item moves
    private static final int COOLDOWN_TICKS = 40;            // fixed pause after a successful dump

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
        final List<BlockPos> chestMap = new ArrayList<>();
        boolean mapBuilt;
        boolean mapValid;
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
    private String pendingOptionalCommand;
    private int pendingOptionalTimer;

    // Episode = one "inventory became full -> dumped empty" run.
    private boolean episode;
    private int episodeTicks;
    private int failStreak;

    // A failed/partial dump leaves the inventory no longer 36/36 full, so the
    // normal "full inventory" trigger would never fire again while Baritone is
    // already stopped. Remember the debt and keep retrying the dump.
    private boolean depositPending;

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
        super(AutoBaritoneAddon.CATEGORY, "AutoSkid", "On a full inventory: run a command, deposit into the standard 18-double storage around /home, run another command.");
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
            boolean wasEpisode = episode;
            mem = memories.computeIfAbsent(dimension, key -> new DimensionMemory());
            activeDimension = dimension;
            closeChestQuiet();
            resetCycle();
            // A dimension change in the middle of a dump must not leave the
            // player standing with a half-full inventory and a stopped Baritone.
            if (wasEpisode) depositPending = hasItemsToDeposit();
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
                closeChestQuiet();
                // The dump may have finished right before the timeout: never
                // leave Baritone stopped when there is nothing left to store.
                if (!hasItemsToDeposit()) {
                    finishSuccess();
                    return;
                }
                endEpisode();
                startBackoff(true);
                depositPending = true;
                return;
            }
        }

        switch (state) {
            case COOLDOWN -> {
                if (timer <= 0) state = State.IDLE;
            }
            case IDLE -> tickIdle();
            case SEARCH -> searchAndOpen();
            case WAIT_OPEN -> waitForChest();
            case CLOSE -> tickClose();
            case MOVE -> moveItems();
        }
    }

    private void handleDeath() {
        if (state == State.IDLE && !episode) return;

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
        settlingAfterCommand = false;
        settleStartPos = null;
        settleTicks = 0;
        // With keepInventory the dump may still be owed after respawn.
        depositPending = hasItemsToDeposit();

        AutoSkidLog.log("[!] Смерть/возрождение — цикл сброшен, память сундуков сохранена.");
    }

    private void tickIdle() {
        if (!hasItemsToDeposit()) {
            depositPending = false;
            endEpisode();
            return;
        }

        // Normal trigger: 36/36 slots. A partial dump is a special case: we
        // already stopped Baritone and must not wait for another full inventory.
        if (!isInventoryFull() && !depositPending) {
            endEpisode();
            return;
        }

        if (!isCommandAfterSkidSet()) {
            logThrottled("after-skid-empty",
                "[!] Command After Skid пуст — AutoSkid не запускается. Заполните его (например #mine minecraft:netherrack).", 30_000L);
            return;
        }
        if (timer > 0) return;

        if (depositPending && !isInventoryFull()) {
            logThrottled("deposit-retry",
                "[!] Выгрузка не закончена, в инвентаре осталось " + depositableTotal()
                    + " предметов — продолжаю попытки (Baritone не перезапускаю, инвентарь не полон).", 60_000L);
        }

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
        depositPending = false;

        // Every /home trip rescans the storage around the new position. Full-chest
        // memory is absolute and survives; only the map is rebuilt and revalidated.
        mem.mapBuilt = false;
        mem.mapValid = false;
        mem.chestMap.clear();
        mem.lastMapBuildMs = 0L;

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
            depositPending = hasItemsToDeposit();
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

        // Strict rule: only the standard storage counts. A partial map (e.g. chunks
        // not loaded yet or a chest replaced) is never used — we wait and rescan.
        if (!ensureMapBuilt()) {
            if (searchTicks++ < STORAGE_SEARCH_TICKS) return;
            diagnoseAndFail(0);
            return;
        }

        List<BlockPos> candidates = new ArrayList<>(mem.chestMap);
        candidates.sort(Comparator.comparingDouble(this::distanceSqToChest));

        List<BlockPos> dead = new ArrayList<>();
        int reachable = 0;
        BlockPos chosen = null;

        for (BlockPos pos : candidates) {
            if (mem.fullChests.contains(pos) || cycleSkipped.contains(pos)) continue;

            // Unloaded chunks report air: never treat that as "chest destroyed".
            if (!mc.level.isLoaded(pos)) continue;

            BlockState blockState = mc.level.getBlockState(pos);
            if (!(blockState.getBlock() instanceof ChestBlock)) {
                dead.add(pos); // chest was destroyed / replaced — forget it
                continue;
            }

            if (!isReachable(pos)) continue;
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

        if (!dead.isEmpty()) {
            mem.chestMap.removeAll(dead);
            // The standard storage must stay exactly 18 doubles. A broken chest
            // invalidates the map until a rescan proves 18 again.
            if (mem.chestMap.size() != STORAGE_DOUBLES) {
                mem.mapValid = false;
                mem.mapBuilt = false;
                mem.lastMapBuildMs = 0L;
            }
        }

        if (!mem.mapValid || mem.chestMap.size() != STORAGE_DOUBLES) {
            if (searchTicks++ < STORAGE_SEARCH_TICKS) return;
            diagnoseAndFail(reachable);
            return;
        }

        if (chosen != null) {
            searchTicks = 0;
            target = chosen;
            DiagLog.log("[search] chosen=(" + format(chosen) + ") reachable=" + reachable
                + " candidates=" + candidates.size() + " mapSize=" + mem.chestMap.size()
                + " full=" + mem.fullChests.size()
                + " cycleSkipped=" + cycleSkipped.size() + " pos=" + posStr() + ".");
            AutoSkidLog.log("[x] Нашел! (" + format(target) + ")");
            openChest(chosen);
            state = State.WAIT_OPEN;
            openTicks = 0;
            return;
        }

        if (searchTicks++ < STORAGE_SEARCH_TICKS) return;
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

    /**
     * Builds the storage map strictly around the /home teleport point and accepts
     * it only if it contains exactly 18 double chests (the standard CheatMine
     * storage: 9 doubles per side, 3x3). Anything else is ignored.
     */
    private boolean ensureMapBuilt() {
        if (mem.mapBuilt && mem.mapValid) return true;

        long now = System.currentTimeMillis();
        if (mem.mapBuilt && now - mem.lastMapBuildMs < MAP_REBUILD_MIN_MS) return false;

        mem.mapBuilt = true;
        mem.lastMapBuildMs = now;
        mem.chestMap.clear();

        Set<BlockPos> seen = new HashSet<>();
        BlockPos origin = mc.player.blockPosition();

        for (int dx = -STORAGE_SCAN_HORIZONTAL; dx <= STORAGE_SCAN_HORIZONTAL; dx++) {
            for (int dy = -STORAGE_SCAN_VERTICAL; dy <= STORAGE_SCAN_VERTICAL; dy++) {
                for (int dz = -STORAGE_SCAN_HORIZONTAL; dz <= STORAGE_SCAN_HORIZONTAL; dz++) {
                    BlockPos pos = origin.offset(dx, dy, dz);
                    if (!mc.level.isLoaded(pos)) continue;
                    BlockState blockState = mc.level.getBlockState(pos);
                    if (!(blockState.getBlock() instanceof ChestBlock)) continue;
                    if (blockState.getValue(ChestBlock.TYPE) == ChestType.SINGLE) continue; // doubles only
                    if (!(mc.level.getBlockEntity(pos) instanceof BaseContainerBlockEntity)) continue;

                    BlockPos canonical = canonicalChest(pos, blockState);
                    if (canonical == null) continue;
                    if (Math.abs(canonical.getX() - origin.getX()) > STORAGE_SCAN_HORIZONTAL
                        || Math.abs(canonical.getY() - origin.getY()) > STORAGE_SCAN_VERTICAL
                        || Math.abs(canonical.getZ() - origin.getZ()) > STORAGE_SCAN_HORIZONTAL) continue;

                    BlockState canonicalState = mc.level.getBlockState(canonical);
                    if (!(canonicalState.getBlock() instanceof ChestBlock)) continue;
                    if (canonicalState.getValue(ChestBlock.TYPE) == ChestType.SINGLE) continue;

                    if (seen.add(canonical)) mem.chestMap.add(canonical);
                }
            }
        }

        // Stable order: bottom rows first, then along the room. The bot always
        // fills the same chests in the same sequence until one is remembered full.
        mem.chestMap.sort(Comparator.<BlockPos>comparingInt(p -> p.getY())
            .thenComparingInt(p -> p.getZ())
            .thenComparingInt(p -> p.getX()));

        mem.mapValid = mem.chestMap.size() == STORAGE_DOUBLES;

        if (mem.mapValid) {
            logThrottled("storage-valid", "[i] Стандартный склад распознан: ровно "
                + STORAGE_DOUBLES + " даблов вокруг /home.", 60_000L);
            DiagLog.log("[map] valid doubles=" + STORAGE_DOUBLES + " origin=" + format(origin) + " pos=" + posStr() + ".");
        } else {
            logThrottled("storage-invalid-" + mem.chestMap.size(), "[!] Стандартный склад не распознан: найдено "
                + mem.chestMap.size() + " даблов вместо " + STORAGE_DOUBLES
                + " вокруг /home. Работаю только с 18 даблами — жду правильный склад.", 10_000L);
            DiagLog.log("[map] invalid doubles=" + mem.chestMap.size() + " expected=" + STORAGE_DOUBLES
                + " origin=" + format(origin) + " pos=" + posStr() + ".");
        }
        return mem.mapValid;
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
        moveTicks = CLICK_DELAY_TICKS;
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
        moveTicks = CLICK_DELAY_TICKS;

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
                // Give slow servers ~4 seconds (20 * CLICK_DELAY_TICKS) to update the inventory.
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
     * (exponentially). Only a map with exactly 18 doubles is ever used; every new
     * /home teleport rebuilds and revalidates it.
     */
    private void diagnoseAndFail(int reachable) {
        int mapSize = mem.chestMap.size();
        int full = 0;
        for (BlockPos pos : mem.chestMap) {
            if (mem.fullChests.contains(pos)) full++;
        }

        String reason;
        boolean lostStorage = !mem.mapValid || mapSize != STORAGE_DOUBLES || reachable == 0;
        if (!mem.mapValid || mapSize != STORAGE_DOUBLES) {
            reason = "стандартный склад не распознан: " + mapSize + " даблов вместо " + STORAGE_DOUBLES
                + " вокруг /home (сканирую " + STORAGE_SCAN_HORIZONTAL + " блоков по горизонтали, "
                + STORAGE_SCAN_VERTICAL + " по вертикали)";
        } else if (full >= mapSize) {
            reason = "все 18 сундуков в памяти забиты (" + full + "/" + mapSize + ") — почистите память";
        } else if (reachable == 0) {
            reason = "ни один из 18 сундуков не в досягаемости — /home должен телепортировать в центр склада";
        } else {
            reason = "нет подходящего сундука (склад " + mapSize + ", забито " + full
                + ", достижимо " + reachable + ")";
        }

        AutoSkidLog.log("[!] Не нашел куда сложить: " + reason + ". Осталось предметов: " + depositableTotal()
            + ". Позиция: " + posStr() + ".");

        // Not at the standard storage (or no chest is reachable): do not sit at
        // the mining spot until the 5-minute episode timeout. Start the next
        // attempt from Command Before again so /home can teleport us back.
        if (lostStorage) {
            episode = false;
            episodeTicks = 0;
            settlingAfterCommand = false;
            settleStartPos = null;
            settleTicks = 0;
        }

        if (!hasItemsToDeposit()) {
            finishSuccess();
            return;
        }
        depositPending = true;
        startBackoff(lostStorage);
    }

    private void startBackoff(boolean longBackoff) {
        failStreak = Math.min(failStreak + 1, 5);
        int base = COOLDOWN_TICKS;
        int ticks = longBackoff ? 600 : Math.min(base * (1 << (failStreak - 1)), 600);

        state = State.COOLDOWN;
        timer = ticks;
        target = null;
        cycleSkipped.clear();
        pendingClickSlot = -1;
        pendingWaitCount = 0;
        moveTicks = 0;
    }

    private void finishSuccess() {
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
        depositPending = false;
        state = State.COOLDOWN;
        timer = COOLDOWN_TICKS;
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
        cycleSkipped.clear();
        pendingOptionalCommand = null;
        pendingOptionalTimer = 0;
        episode = false;
        episodeTicks = 0;
        failStreak = 0;
        depositPending = false;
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
            + " storageDoubles=" + STORAGE_DOUBLES;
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

    /** True while AutoSkid still owes a dump after a partial/failed attempt. */
    public boolean isDepositPending() {
        return depositPending;
    }

    public String getHudState() {
        return switch (state) {
            case IDLE -> {
                if (!isInventoryFull() && !depositPending) yield "IDLE";
                if (!isCommandAfterSkidSet()) yield "SET CMD";
                if (!hasItemsToDeposit()) yield "NO ITEMS";
                yield depositPending ? "RETRY" : "READY";
            }
            case SEARCH -> "SEARCH";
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
