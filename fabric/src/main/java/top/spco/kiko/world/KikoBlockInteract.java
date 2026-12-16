package top.spco.kiko.world;

import com.google.gson.JsonObject;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.VoxelShape;
import top.spco.kiko.KikoPlayer;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;

/**
 * 麦泽及工作分身多刻世界方块交互控制器：
 * 支持左键/右键点按与长按、4 格交互半径与自动寻路靠近、方块面自动或显式指定、
 * 快捷栏手持物品/空手自动调配、坐标列表与三维矩形范围批量推进以及方块状态变化停止条件。
 * <p>纯参数解析、盒区域蛇形展开与快捷栏选槽逻辑拆分至 {@link KikoBlockInteractLogic}。
 */
public final class KikoBlockInteract {
    public static final double INTERACT_RADIUS = 4.0;
    public static final int HOTBAR_SIZE = 9;
    public static final int MAX_TARGETS = 512;
    public static final int MAX_CLICKS = 500;
    public static final int MAX_INTERVAL_TICKS = 200;
    public static final int MAX_HOLD_TICKS = 1200;
    public static final int MAX_UNTIL_TICKS_PER_BLOCK = 1200;
    public static final int MAX_UNTIL_CLICKS_PER_BLOCK = 200;
    public static final int MAX_TOTAL_TICKS = 6000;

    private static final int RIGHT_HOLD_REPEAT_TICKS = 4;
    private static final int BREAK_COOLDOWN_TICKS = 5;
    private static final int MAX_REPORTED_FAILURES = 20;
    private static final int MAX_DETAILED_TARGETS = 10;

    private static final Map<KikoPlayer, Session> ACTIVE_SESSIONS = new HashMap<>();

    private KikoBlockInteract() {}

    public enum Button { LEFT, RIGHT }
    public enum PressMode { CLICK, HOLD }
    public enum HandMode { ITEM, SLOT }
    public enum StopOn { NONE, STATE_CHANGE, BLOCK_CHANGE }

    /** 单次方块交互会话完整参数配置。 */
    public record Spec(
        String dimension,
        List<BlockPos> targets,
        Direction explicitFace,
        HandMode handMode,
        Identifier itemId,
        int hotbarSlot,
        Button button,
        PressMode pressMode,
        int clicks,
        int intervalTicks,
        int holdTicks,
        StopOn stopOn,
        boolean sneak,
        String error
    ) {
        static Spec fail(String error) {
            return new Spec("", List.of(), null, HandMode.ITEM, null, 0,
                Button.RIGHT, PressMode.CLICK, 0, 1, 0, StopOn.NONE, false, error);
        }
    }

    /** 快捷栏手持物品调配结果。 */
    public record HandResult(boolean ok, int selectedSlot, boolean switched, boolean pulledFromBag, String error) {
        static HandResult ok(int slot, boolean switched, boolean pulled) {
            return new HandResult(true, slot, switched, pulled, null);
        }

        static HandResult fail(String error) {
            return new HandResult(false, -1, false, false, error);
        }
    }

    /** 纯参数解析、区域展开与快捷栏调配逻辑门面（继承自 {@link KikoBlockInteractLogic}）。 */
    public static final class Logic extends KikoBlockInteractLogic {
        private Logic() {}
    }

    /**
     * 启动新的多刻方块交互会话（自动取消该执行体当前未完成的寻路、村民或方块交互任务）。
     */
    public static Object interact(CommandSourceStack source, KikoPlayer actor, JsonObject args) {
        var server = source.getServer();
        var requester = source.getPlayer();
        if (requester != null && server.getPlayerList().getPlayer(requester.getUUID()) == null) {
            return Map.of("error", "提问者已离线。");
        }
        if (actor == null || actor.isDeadOrDying() || actor.isRemoved()) {
            return Map.of("error", "麦泽尚未就位。");
        }
        Spec spec = Logic.parse(args);
        if (spec.error() != null) {
            return Map.of("error", spec.error());
        }

        ServerLevel level = actor.level();
        if (!spec.dimension().isEmpty()) {
            var dimId = Identifier.tryParse(spec.dimension());
            ServerLevel targetLevel = dimId == null ? null : server.getLevel(ResourceKey.create(Registries.DIMENSION, dimId));
            if (targetLevel == null) {
                return Map.of("error", "找不到这个已加载的维度：" + spec.dimension());
            }
            if (targetLevel != level) {
                return Map.of("error", "目标方块不在当前执行体所在维度（当前在 " + level.dimension().identifier() + "）。");
            }
        }

        for (BlockPos pos : spec.targets()) {
            if (!level.isInWorldBounds(pos) || !level.getWorldBorder().isWithinBounds(pos)) {
                return Map.of("error", "目标方块坐标 (" + pos.getX() + ", " + pos.getY() + ", " + pos.getZ()
                    + ") 超出当前维度的世界边界或建造高度。");
            }
        }

        // 在发起寻路与交互前预先校验并准备手持物品
        var inv = actor.getInventory();
        int storageSlots = inv.getNonEquipmentItems().size();
        var initialHand = Logic.ensureHeldItem(inv, storageSlots, inv.getSelectedSlot(),
            spec.handMode(), spec.itemId(), spec.hotbarSlot());
        if (!initialHand.ok()) {
            return Map.of("error", initialHand.error());
        }
        applyHandSelection(actor, initialHand);

        KikoVillagers.cancel(actor);
        cancel(actor);
        KikoNavigator.cancel(actor);
        var session = new Session(actor, level, spec);
        ACTIVE_SESSIONS.put(actor, session);
        session.result.whenComplete((res, err) -> {
            if (session.result.isCancelled()) {
                Runnable clean = () -> {
                    if (ACTIVE_SESSIONS.remove(actor, session)) {
                        session.cleanup();
                    }
                };
                if (server.isSameThread()) clean.run();
                else server.execute(clean);
            }
        });
        return session.result;
    }

    private static void applyHandSelection(KikoPlayer actor, HandResult hand) {
        var inv = actor.getInventory();
        if (inv.getSelectedSlot() != hand.selectedSlot()) {
            inv.setSelectedSlot(hand.selectedSlot());
            inv.setChanged();
        }
        if (hand.switched() || hand.pulledFromBag()) {
            actor.containerMenu.broadcastChanges();
        }
    }

    public static void tick(MinecraftServer server) {
        if (ACTIVE_SESSIONS.isEmpty()) return;
        var it = ACTIVE_SESSIONS.entrySet().iterator();
        while (it.hasNext()) {
            var entry = it.next();
            var actor = entry.getKey();
            var session = entry.getValue();
            boolean alive = server.getPlayerList().getPlayer(actor.getUUID()) == actor
                && !actor.isRemoved() && !actor.isDeadOrDying() && actor.level() == session.level;
            if (session.result.isDone() || !alive) {
                session.cleanup();
                if (!session.result.isDone()) {
                    session.complete("interrupted", alive ? "交互已取消。" : "执行体状态变化，交互已中断。");
                }
                it.remove();
            } else if (session.tick()) {
                it.remove();
            }
        }
    }

    static boolean active(KikoPlayer actor) {
        return ACTIVE_SESSIONS.containsKey(actor);
    }

    public static void cancel(KikoPlayer actor) {
        if (actor == null) return;
        var session = ACTIVE_SESSIONS.remove(actor);
        if (session != null) {
            session.cleanup();
            if (!session.result.isDone()) {
                session.complete("interrupted", "交互已中断。");
            }
        }
    }

    public static void close() {
        for (var session : ACTIVE_SESSIONS.values()) {
            session.cleanup();
            if (!session.result.isDone()) {
                session.complete("interrupted", "服务器正在关闭。");
            }
        }
        ACTIVE_SESSIONS.clear();
    }

    private static final class Session {
        private static final int[] WALK_RANGE_FALLBACKS = {3, 2, 1, 4};

        final KikoPlayer actor;
        final ServerLevel level;
        final Spec spec;
        final CompletableFuture<Object> result = new CompletableFuture<>();

        int targetIndex = 0;
        int totalTicks = 0;
        int totalActions = 0;
        int processedCount = 0;
        int conditionMetCount = 0;
        int unchangedCount = 0;
        int unreachableCount = 0;
        int skippedCount = 0;
        int statesChangedCount = 0;
        int handSwitches = 0;
        int bagPulls = 0;
        final Map<String, Integer> blockTransitions = new TreeMap<>();
        final List<Map<String, Object>> failures = new ArrayList<>();
        int omittedFailures = 0;
        final List<Map<String, Object>> details = new ArrayList<>();

        enum Phase { INIT_BLOCK, WALKING, INTERACTING }
        Phase phase = Phase.INIT_BLOCK;
        BlockPos currentPos;
        Direction currentFace;
        BlockState initialState;
        Block initialBlock;
        int walkAttemptIdx = 0;
        CompletableFuture<?> walkFuture;
        int blockTicks = 0;
        int blockClicksDone = 0;
        int nextClickCountdown = 0;
        int holdTicksDone = 0;
        boolean activeBreak = false;
        float breakProgress = 0f;
        int breakCooldown = 0;
        int breakHandSlot = -1;
        Identifier breakHandItem = null;
        boolean holdingRightItem = false;

        Session(KikoPlayer actor, ServerLevel level, Spec spec) {
            this.actor = actor;
            this.level = level;
            this.spec = spec;
        }

        boolean tick() {
            totalTicks++;
            if (totalTicks > MAX_TOTAL_TICKS) {
                cleanup();
                complete("stopped", "已达到单次交互总时长上限（" + (MAX_TOTAL_TICKS / 20) + " 秒）。");
                return true;
            }

            while (targetIndex < spec.targets().size()) {
                if (phase == Phase.INIT_BLOCK) {
                    currentPos = spec.targets().get(targetIndex);
                    walkAttemptIdx = 0;
                    blockTicks = 0;
                    blockClicksDone = 0;
                    nextClickCountdown = 0;
                    holdTicksDone = 0;
                    activeBreak = false;
                    breakProgress = 0f;
                    breakCooldown = 0;
                    holdingRightItem = false;

                    var hand = ensureHand();
                    if (!hand.ok()) {
                        cleanup();
                        complete(processedCount > 0 ? "partial" : "stopped", hand.error());
                        return true;
                    }

                    Direction resolvedFace = Logic.resolveFace(spec.explicitFace(), actor.getEyePosition(), currentPos);
                    Vec3 hitPoint = hitPointFor(currentPos, resolvedFace);
                    if (level.isLoaded(currentPos) && Logic.isWithinReach(actor.getEyePosition(), hitPoint)) {
                        currentFace = resolvedFace;
                        beginInteracting();
                    } else {
                        if (!startWalkAttempt()) {
                            recordFailure(currentPos, "unreachable", "目标超出 4 格交互距离且无法寻路到达。");
                            unreachableCount++;
                            advanceBlock();
                            continue;
                        }
                        phase = Phase.WALKING;
                        return false;
                    }
                }

                if (phase == Phase.WALKING) {
                    if (walkFuture != null && !walkFuture.isDone()) {
                        return false;
                    }
                    walkFuture = null;
                    Direction resolvedFace = Logic.resolveFace(spec.explicitFace(), actor.getEyePosition(), currentPos);
                    Vec3 hitPoint = hitPointFor(currentPos, resolvedFace);
                    if (level.isLoaded(currentPos) && Logic.isWithinReach(actor.getEyePosition(), hitPoint)) {
                        currentFace = resolvedFace;
                        beginInteracting();
                    } else {
                        walkAttemptIdx++;
                        if (!startWalkAttempt()) {
                            String reason = level.isLoaded(currentPos) ? "out_of_range" : "unloaded";
                            String detail = level.isLoaded(currentPos)
                                ? "自动寻路后仍无法进入 4 格交互范围内。"
                                : "目标所在区块未能加载。";
                            recordFailure(currentPos, reason, detail);
                            unreachableCount++;
                            advanceBlock();
                            continue;
                        }
                        return false;
                    }
                }

                if (phase == Phase.INTERACTING) {
                    if (!level.isLoaded(currentPos)) {
                        abortCurrentBlockAction();
                        recordFailure(currentPos, "unloaded", "交互期间目标区块已卸载。");
                        unreachableCount++;
                        advanceBlock();
                        continue;
                    }
                    Direction resolvedFace = Logic.resolveFace(spec.explicitFace(), actor.getEyePosition(), currentPos);
                    Vec3 hitPoint = hitPointFor(currentPos, resolvedFace);
                    if (!Logic.isWithinReach(actor.getEyePosition(), hitPoint)) {
                        abortCurrentBlockAction();
                        if (walkAttemptIdx < WALK_RANGE_FALLBACKS.length && startWalkAttempt()) {
                            phase = Phase.WALKING;
                            return false;
                        }
                        recordFailure(currentPos, "out_of_range", "交互期间偏离超过 4 格交互距离。");
                        unreachableCount++;
                        advanceBlock();
                        continue;
                    }
                    currentFace = resolvedFace;

                    var hand = ensureHand();
                    if (!hand.ok()) {
                        cleanup();
                        complete(processedCount > 0 ? "partial" : "stopped", hand.error());
                        return true;
                    }

                    // 左键无限等待状态改变时，立即跳过已是空气或不可破坏（如基岩）的目标方块
                    if (blockTicks == 0 && spec.button() == Button.LEFT && spec.stopOn() != StopOn.NONE) {
                        BlockState curState = level.getBlockState(currentPos);
                        boolean indefinite = (spec.pressMode() == PressMode.HOLD && spec.holdTicks() == 0)
                            || (spec.pressMode() == PressMode.CLICK && spec.clicks() == 0);
                        if (indefinite && curState.isAir()) {
                            recordFailure(currentPos, "already_air", "目标方块已是空气，无需左键挖掘。");
                            skippedCount++;
                            advanceBlock();
                            continue;
                        }
                        if (indefinite && !actor.isCreative() && curState.getDestroySpeed(level, currentPos) < 0f) {
                            recordFailure(currentPos, "unbreakable", "目标方块不可破坏。");
                            skippedCount++;
                            advanceBlock();
                            continue;
                        }
                    }

                    blockTicks++;
                    actor.setShiftKeyDown(spec.sneak());
                    aimAt(aimPointFor(currentPos, currentFace));

                    if (spec.pressMode() == PressMode.CLICK) {
                        if (nextClickCountdown > 0) {
                            nextClickCountdown--;
                            if (checkConditionMet()) {
                                finishCurrentBlock("condition_met");
                                advanceBlock();
                                return targetIndex >= spec.targets().size() && completeDone();
                            }
                            return false;
                        }
                        performSingleClick(currentPos, currentFace, hitPoint);
                        blockClicksDone++;
                        totalActions++;

                        if (checkConditionMet()) {
                            finishCurrentBlock("condition_met");
                            advanceBlock();
                            return targetIndex >= spec.targets().size() && completeDone();
                        }

                        int clickLimit = spec.clicks() > 0 ? spec.clicks() : MAX_UNTIL_CLICKS_PER_BLOCK;
                        if (blockClicksDone >= clickLimit || blockTicks >= MAX_UNTIL_TICKS_PER_BLOCK) {
                            finishCurrentBlock(spec.stopOn() == StopOn.NONE ? "done" : "unchanged");
                            advanceBlock();
                            return targetIndex >= spec.targets().size() && completeDone();
                        }
                        nextClickCountdown = Math.max(0, spec.intervalTicks() - 1);
                        return false;
                    } else {
                        performHoldTick(currentPos, currentFace, hitPoint);
                        holdTicksDone++;
                        totalActions++;

                        if (checkConditionMet()) {
                            finishCurrentBlock("condition_met");
                            advanceBlock();
                            return targetIndex >= spec.targets().size() && completeDone();
                        }

                        int tickLimit = spec.holdTicks() > 0 ? spec.holdTicks() : MAX_UNTIL_TICKS_PER_BLOCK;
                        if (holdTicksDone >= tickLimit) {
                            finishCurrentBlock(spec.stopOn() == StopOn.NONE ? "done" : "unchanged");
                            advanceBlock();
                            return targetIndex >= spec.targets().size() && completeDone();
                        }
                        return false;
                    }
                }
            }
            return completeDone();
        }

        private boolean completeDone() {
            cleanup();
            String status = (unreachableCount == 0 && unchangedCount == 0 && skippedCount == 0) ? "completed" : "partial";
            complete(status, null);
            return true;
        }

        private HandResult ensureHand() {
            var inv = actor.getInventory();
            int storageSlots = inv.getNonEquipmentItems().size();
            var hand = Logic.ensureHeldItem(inv, storageSlots, inv.getSelectedSlot(),
                spec.handMode(), spec.itemId(), spec.hotbarSlot());
            if (hand.ok()) {
                if (hand.switched()) handSwitches++;
                if (hand.pulledFromBag()) bagPulls++;
                applyHandSelection(actor, hand);
            }
            return hand;
        }

        private boolean startWalkAttempt() {
            actor.setShiftKeyDown(false);
            while (walkAttemptIdx < WALK_RANGE_FALLBACKS.length) {
                int range = WALK_RANGE_FALLBACKS[walkAttemptIdx];
                Object started = KikoNavigator.startWalk(actor, currentPos, range);
                if (started instanceof CompletableFuture<?> future) {
                    walkFuture = future;
                    return true;
                }
                if (started instanceof Map<?, ?> map && "arrived".equals(map.get("status"))) {
                    Direction f = Logic.resolveFace(spec.explicitFace(), actor.getEyePosition(), currentPos);
                    if (level.isLoaded(currentPos) && Logic.isWithinReach(actor.getEyePosition(), hitPointFor(currentPos, f))) {
                        walkFuture = CompletableFuture.completedFuture(map);
                        return true;
                    }
                }
                walkAttemptIdx++;
            }
            return false;
        }

        private void beginInteracting() {
            KikoNavigator.cancel(actor);
            actor.stopNavigationInput();
            initialState = level.getBlockState(currentPos);
            initialBlock = initialState.getBlock();
            phase = Phase.INTERACTING;
        }

        private void performSingleClick(BlockPos pos, Direction face, Vec3 hitPoint) {
            if (spec.button() == Button.LEFT) {
                BlockState state = level.getBlockState(pos);
                float instant = state.isAir() ? 0f : state.getDestroyProgress(actor, level, pos);
                actor.gameMode.handleBlockBreakAction(pos, ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK,
                    face, level.getMaxY(), 0);
                actor.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);
                if (!state.isAir() && instant < 1.0f && !actor.isCreative()) {
                    actor.gameMode.handleBlockBreakAction(pos, ServerboundPlayerActionPacket.Action.ABORT_DESTROY_BLOCK,
                        face, level.getMaxY(), 0);
                }
            } else {
                triggerRightClick(pos, face, hitPoint);
            }
        }

        private void performHoldTick(BlockPos pos, Direction face, Vec3 hitPoint) {
            if (spec.button() == Button.LEFT) {
                int curSlot = actor.getInventory().getSelectedSlot();
                ItemStack held = actor.getMainHandItem();
                Identifier curItem = held.isEmpty() ? null : BuiltInRegistries.ITEM.getKey(held.getItem());
                if (activeBreak && (curSlot != breakHandSlot || !Objects.equals(curItem, breakHandItem))) {
                    actor.gameMode.handleBlockBreakAction(pos, ServerboundPlayerActionPacket.Action.ABORT_DESTROY_BLOCK,
                        face, level.getMaxY(), 0);
                    activeBreak = false;
                    breakProgress = 0f;
                }
                if (breakCooldown > 0) {
                    breakCooldown--;
                    return;
                }
                BlockState state = level.getBlockState(pos);
                if (state.isAir()) {
                    if (activeBreak) {
                        activeBreak = false;
                        breakProgress = 0f;
                    }
                    return;
                }
                if (!activeBreak) {
                    float step = state.getDestroyProgress(actor, level, pos);
                    actor.gameMode.handleBlockBreakAction(pos, ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK,
                        face, level.getMaxY(), 0);
                    actor.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);
                    if (step >= 1.0f || actor.isCreative()) {
                        breakCooldown = BREAK_COOLDOWN_TICKS;
                    } else {
                        activeBreak = true;
                        breakProgress = step;
                        breakHandSlot = curSlot;
                        breakHandItem = curItem;
                    }
                } else {
                    if (holdTicksDone % 4 == 0) {
                        actor.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);
                    }
                    breakProgress += state.getDestroyProgress(actor, level, pos);
                    if (breakProgress >= 1.0f) {
                        actor.gameMode.handleBlockBreakAction(pos, ServerboundPlayerActionPacket.Action.STOP_DESTROY_BLOCK,
                            face, level.getMaxY(), 0);
                        activeBreak = false;
                        breakProgress = 0f;
                        breakCooldown = BREAK_COOLDOWN_TICKS;
                    }
                }
            } else {
                // 右键长按：若已进入持续使用物品状态（如拉弓/刷扫/进食/举盾）则交由原版刻自动推进，否则按 4 刻周期重发右键
                if (actor.isUsingItem()) {
                    holdingRightItem = true;
                    return;
                }
                if (holdingRightItem) {
                    holdingRightItem = false;
                }
                if (holdTicksDone % RIGHT_HOLD_REPEAT_TICKS == 0) {
                    triggerRightClick(pos, face, hitPoint);
                    if (actor.isUsingItem()) {
                        holdingRightItem = true;
                    }
                }
            }
        }

        private void triggerRightClick(BlockPos pos, Direction face, Vec3 hitPoint) {
            BlockHitResult hit = new BlockHitResult(hitPoint, face, pos, false);
            ItemStack mainStack = actor.getMainHandItem();
            InteractionResult res = actor.gameMode.useItemOn(actor, level, mainStack, InteractionHand.MAIN_HAND, hit);
            if (res instanceof InteractionResult.Success s && s.shouldSwing()) {
                actor.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);
            }
            // 对齐原版客户端行为：当方块交互未消耗右键时（如水桶给楼梯含水或使用手持物品），回退触发 useItem
            if (!res.consumesAction() && !actor.getMainHandItem().isEmpty()) {
                InteractionResult itemRes = actor.gameMode.useItem(actor, level, actor.getMainHandItem(), InteractionHand.MAIN_HAND);
                if (itemRes instanceof InteractionResult.Success s && s.shouldSwing()) {
                    actor.swing(InteractionHand.MAIN_HAND, SwingAnimation.DEFAULT, true);
                }
            }
            actor.containerMenu.broadcastChanges();
        }

        private boolean checkConditionMet() {
            if (spec.stopOn() == StopOn.NONE) return false;
            BlockState now = level.getBlockState(currentPos);
            return switch (spec.stopOn()) {
                case STATE_CHANGE -> !now.equals(initialState);
                case BLOCK_CHANGE -> now.getBlock() != initialBlock;
                case NONE -> false;
            };
        }

        private void finishCurrentBlock(String blockStatus) {
            abortCurrentBlockAction();
            processedCount++;
            BlockState afterState = level.isLoaded(currentPos) ? level.getBlockState(currentPos) : initialState;
            boolean stateChanged = !afterState.equals(initialState);
            boolean blockChanged = afterState.getBlock() != initialBlock;
            if (stateChanged) statesChangedCount++;
            String beforeId = BuiltInRegistries.BLOCK.getKey(initialBlock).toString();
            String afterId = BuiltInRegistries.BLOCK.getKey(afterState.getBlock()).toString();
            if (blockChanged) {
                blockTransitions.merge(beforeId + " -> " + afterId, 1, Integer::sum);
            }
            if ("condition_met".equals(blockStatus)) {
                conditionMetCount++;
            } else if ("unchanged".equals(blockStatus)) {
                unchangedCount++;
                recordFailure(currentPos, "unchanged", "在上限内未检测到目标方块变化。");
            }
            if (spec.targets().size() <= MAX_DETAILED_TARGETS) {
                var row = new LinkedHashMap<String, Object>();
                row.put("position", List.of(currentPos.getX(), currentPos.getY(), currentPos.getZ()));
                row.put("face", currentFace.getName());
                row.put("status", blockStatus);
                row.put("before_block", beforeId);
                row.put("after_block", afterId);
                row.put("state_changed", stateChanged);
                row.put("block_changed", blockChanged);
                row.put(spec.pressMode() == PressMode.CLICK ? "clicks" : "hold_ticks",
                    spec.pressMode() == PressMode.CLICK ? blockClicksDone : holdTicksDone);
                details.add(row);
            }
        }

        private void advanceBlock() {
            abortCurrentBlockAction();
            targetIndex++;
            phase = Phase.INIT_BLOCK;
        }

        private void abortCurrentBlockAction() {
            if (activeBreak && currentPos != null && currentFace != null) {
                actor.gameMode.handleBlockBreakAction(currentPos, ServerboundPlayerActionPacket.Action.ABORT_DESTROY_BLOCK,
                    currentFace, level.getMaxY(), 0);
                activeBreak = false;
                breakProgress = 0f;
            }
            if (actor.isUsingItem()) {
                actor.releaseUsingItem();
            }
            holdingRightItem = false;
            if (actor.containerMenu != actor.inventoryMenu) {
                actor.closeContainer();
            }
            actor.setShiftKeyDown(false);
        }

        void cleanup() {
            if (walkFuture != null && !walkFuture.isDone()) {
                walkFuture.cancel(false);
                KikoNavigator.cancel(actor);
                actor.stopNavigationInput();
            }
            walkFuture = null;
            abortCurrentBlockAction();
        }

        private Vec3 hitPointFor(BlockPos pos, Direction face) {
            if (level.isLoaded(pos)) {
                VoxelShape shape = level.getBlockState(pos).getShape(level, pos);
                if (!shape.isEmpty()) {
                    return Logic.faceHitPoint(pos, face, shape.bounds());
                }
            }
            return Logic.faceHitPoint(pos, face);
        }

        private Vec3 aimPointFor(BlockPos pos, Direction face) {
            Vec3 facePt = hitPointFor(pos, face);
            // 向方块体素内微缩 0.02 格，确保基于视线的射线检测（如 BucketItem 水桶含水）稳定命中该体素
            return facePt.add(-face.getStepX() * 0.02, -face.getStepY() * 0.02, -face.getStepZ() * 0.02);
        }

        private void aimAt(Vec3 target) {
            Vec3 eye = actor.getEyePosition();
            double dx = target.x - eye.x;
            double dy = target.y - eye.y;
            double dz = target.z - eye.z;
            double horiz = Math.hypot(dx, dz);
            float yaw = horiz > 1e-5 ? (float) Math.toDegrees(Math.atan2(-dx, dz)) : actor.getYRot();
            float pitch = (float) Mth.clamp(-Math.toDegrees(Math.atan2(dy, horiz)), -90.0, 90.0);
            actor.setYRot(yaw);
            actor.setYHeadRot(yaw);
            actor.setXRot(pitch);
        }

        private void recordFailure(BlockPos pos, String reason, String detail) {
            if (failures.size() >= MAX_REPORTED_FAILURES) {
                omittedFailures++;
                return;
            }
            var row = new LinkedHashMap<String, Object>();
            row.put("position", List.of(pos.getX(), pos.getY(), pos.getZ()));
            row.put("reason", reason);
            row.put("detail", detail);
            failures.add(row);
        }

        void complete(String status, String stopReason) {
            var out = new LinkedHashMap<String, Object>();
            out.put("actor", actor.getGameProfile().name());
            out.put("status", status);
            if (stopReason != null && !stopReason.isEmpty()) {
                out.put("stop_reason", stopReason);
            }
            out.put("dimension", level.dimension().identifier().toString());
            out.put("button", spec.button().name().toLowerCase(Locale.ROOT));
            out.put("press_mode", spec.pressMode().name().toLowerCase(Locale.ROOT));
            out.put("stop_on", spec.stopOn().name().toLowerCase(Locale.ROOT));
            out.put("hand_mode", spec.handMode().name().toLowerCase(Locale.ROOT));
            out.put("selected_hotbar_slot", actor.getInventory().getSelectedSlot());
            ItemStack held = actor.getMainHandItem();
            out.put("held_item", held.isEmpty() ? "minecraft:air" : BuiltInRegistries.ITEM.getKey(held.getItem()).toString());
            out.put("held_count", held.getCount());
            out.put("targets_total", spec.targets().size());
            out.put("processed", processedCount);
            if (spec.stopOn() != StopOn.NONE) {
                out.put("condition_met", conditionMetCount);
                out.put("unchanged", unchangedCount);
            }
            out.put("states_changed", statesChangedCount);
            if (unreachableCount > 0) out.put("unreachable", unreachableCount);
            if (skippedCount > 0) out.put("skipped", skippedCount);
            if (handSwitches > 0) out.put("hotbar_switches", handSwitches);
            if (bagPulls > 0) out.put("pulled_from_inventory", bagPulls);
            out.put(spec.pressMode() == PressMode.CLICK ? "total_clicks" : "total_hold_ticks", totalActions);
            out.put("total_ticks", totalTicks);
            if (!blockTransitions.isEmpty()) {
                out.put("block_transitions", blockTransitions);
            }
            if (!details.isEmpty()) {
                out.put("details", details);
            }
            if (!failures.isEmpty()) {
                out.put("failures", failures);
                if (omittedFailures > 0) out.put("failures_omitted", omittedFailures);
            }
            result.complete(out);
        }
    }
}
