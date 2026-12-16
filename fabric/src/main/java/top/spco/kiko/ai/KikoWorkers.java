package top.spco.kiko.ai;

import top.spco.kiko.KikoExternalBridge;
import top.spco.kiko.KikoFabric;
import top.spco.kiko.KikoPlayer;
import top.spco.kiko.config.KikoAiConfig;
import top.spco.kiko.config.KikoTelemetry;
import top.spco.kiko.session.KikoJob;
import top.spco.kiko.tool.KikoTools;
import top.spco.kiko.tool.SkillCatalog;
import top.spco.kiko.world.KikoBlockInteract;
import top.spco.kiko.world.KikoConsume;
import top.spco.kiko.world.KikoNavigator;
import top.spco.kiko.world.KikoSchematics;
import top.spco.kiko.world.KikoVillagers;
import top.spco.kiko.world.KikoWorld;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mojang.logging.LogUtils;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.Vec3;
import org.slf4j.Logger;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/**
 * 并行工作分身（{@code Kiko_<tag>}）全生命周期调度器（{@code dispatch_workers} 工具）。
 *
 * <p>负责控制全服并发分身名额、在主麦泽附近安全选点生成分身实体、从主麦泽同步 LuckPerms 权限组、
 * 并发驱动各分身独立完成跑腿与存取合成，并在任务结束或异常中断时将残留背包物品自动归还主麦泽或持久化安全掉落。
 */
public final class KikoWorkers {
    public static final double EMERGENCY_RETURN_RADIUS = 6.0;
    private static final Logger LOG = LogUtils.getLogger();

    private static final Object SLOT_LOCK = new Object();
    private static int activeWorkersCount = 0;

    private static final int[][] SPAWN_OFFSETS = {
        {1, 0}, {-1, 0}, {0, 1}, {0, -1},
        {1, 1}, {1, -1}, {-1, 1}, {-1, -1},
        {2, 0}, {-2, 0}, {0, 2}, {0, -2}
    };

    private KikoWorkers() {}

    public record WorkerSpec(String tag, String workerName, String task) {}

    public record EvacuationSummary(Map<String, Integer> returnedToKiko,
                                    Map<String, Integer> droppedOnGround,
                                    Map<String, Integer> retained,
                                    List<Integer> dropPosition,
                                    String dimension) {
        public boolean hadItems() {
            return !returnedToKiko.isEmpty() || !droppedOnGround.isEmpty() || !retained.isEmpty();
        }
    }

    public static String sanitizeWorkerName(String rawTag, int index, Set<String> takenLowerNames) {
        String cleaned = rawTag == null ? "" : rawTag.replaceAll("[^A-Za-z0-9_]", "");
        if (cleaned.regionMatches(true, 0, KikoPlayer.WORKER_PREFIX, 0, KikoPlayer.WORKER_PREFIX.length())) {
            cleaned = cleaned.substring(KikoPlayer.WORKER_PREFIX.length());
        }
        while (cleaned.startsWith("_")) {
            cleaned = cleaned.substring(1);
        }
        if (cleaned.isEmpty()) {
            cleaned = "w" + (index + 1);
        }
        if (cleaned.length() > 11) {
            cleaned = cleaned.substring(0, 11);
        }
        String candidate = KikoPlayer.WORKER_PREFIX + cleaned;
        if (takenLowerNames != null && !takenLowerNames.contains(candidate.toLowerCase(Locale.ROOT))) {
            takenLowerNames.add(candidate.toLowerCase(Locale.ROOT));
            return candidate;
        }
        for (int suffix = 2; suffix < 1000; suffix++) {
            String tail = "_" + suffix;
            int maxBase = Math.max(1, 11 - tail.length());
            String base = cleaned.length() > maxBase ? cleaned.substring(0, maxBase) : cleaned;
            String next = KikoPlayer.WORKER_PREFIX + base + tail;
            if (takenLowerNames == null || !takenLowerNames.contains(next.toLowerCase(Locale.ROOT))) {
                if (takenLowerNames != null) takenLowerNames.add(next.toLowerCase(Locale.ROOT));
                return next;
            }
        }
        return KikoPlayer.WORKER_PREFIX + "w" + (index + 1);
    }

    public static EvacuationSummary evacuateInventory(Container workerInv,
                                                      ItemStack carriedStack,
                                                      Container mainInvOrNull,
                                                      int mainStorageSlots,
                                                      List<Integer> dropPosition,
                                                      String dimension,
                                                      Predicate<ItemStack> dropCallback) {
        var returned = new LinkedHashMap<String, Integer>();
        var dropped = new LinkedHashMap<String, Integer>();
        var retained = new LinkedHashMap<String, Integer>();
        int dstLimit = mainInvOrNull == null ? 0 : Math.min(Math.max(0, mainStorageSlots), mainInvOrNull.getContainerSize());

        for (int slot = 0; slot < workerInv.getContainerSize(); slot++) {
            ItemStack stack = workerInv.getItem(slot);
            if (stack.isEmpty()) continue;
            evacuateStack(stack, mainInvOrNull, dstLimit, returned, dropped, retained, dropCallback);
            if (stack.isEmpty()) {
                workerInv.setItem(slot, ItemStack.EMPTY);
            }
        }
        if (carriedStack != null && !carriedStack.isEmpty()) {
            evacuateStack(carriedStack, mainInvOrNull, dstLimit, returned, dropped, retained, dropCallback);
        }
        if (!returned.isEmpty() || !dropped.isEmpty()) {
            workerInv.setChanged();
            if (mainInvOrNull != null && !returned.isEmpty()) {
                mainInvOrNull.setChanged();
            }
        }
        return new EvacuationSummary(
            Map.copyOf(returned),
            Map.copyOf(dropped),
            Map.copyOf(retained),
            dropped.isEmpty() ? null : dropPosition,
            dimension
        );
    }

    private static void evacuateStack(ItemStack stack,
                                      Container mainInvOrNull,
                                      int dstLimit,
                                      Map<String, Integer> returned,
                                      Map<String, Integer> dropped,
                                      Map<String, Integer> retained,
                                      Predicate<ItemStack> dropCallback) {
        String id = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
        if (mainInvOrNull != null && dstLimit > 0) {
            int moved = KikoWorld.Containers.insert(mainInvOrNull, dstLimit, stack, stack.getCount());
            if (moved > 0) {
                stack.shrink(moved);
                returned.merge(id, moved, Integer::sum);
            }
        }
        if (!stack.isEmpty()) {
            int left = stack.getCount();
            if (dropCallback != null && dropCallback.test(stack.copy())) {
                stack.setCount(0);
                dropped.merge(id, left, Integer::sum);
            } else {
                retained.merge(id, left, Integer::sum);
            }
        }
    }

    public static EvacuationSummary evacuateAndDespawn(MinecraftServer server, KikoPlayer worker) {
        if (worker == null) {
            return new EvacuationSummary(Map.of(), Map.of(), Map.of(), null, "");
        }
        KikoConsume.cancel(worker);
        KikoVillagers.cancel(worker);
        KikoBlockInteract.cancel(worker);
        KikoNavigator.cancel(worker);
        worker.stopNavigationInput();

        KikoPlayer main = KikoPlayer.online(server);
        boolean canReturnToMain = main != null && !main.isDeadOrDying()
            && !worker.isRemoved() && worker.level() == main.level()
            && worker.position().distanceTo(main.position()) <= EMERGENCY_RETURN_RADIUS;

        var mainInv = canReturnToMain ? main.getInventory() : null;
        int mainStorage = canReturnToMain ? mainInv.getNonEquipmentItems().size() : 0;
        BlockPos dropBlock = worker.blockPosition();
        List<Integer> dropCoords = List.of(dropBlock.getX(), dropBlock.getY(), dropBlock.getZ());
        String dim = worker.level().dimension().identifier().toString();

        ItemStack carried = worker.containerMenu != null ? worker.containerMenu.getCarried() : ItemStack.EMPTY;
        EvacuationSummary summary = evacuateInventory(
            worker.getInventory(),
            carried,
            mainInv,
            mainStorage,
            dropCoords,
            dim,
            stack -> WorkerDrops.spawn(worker.level(), dropBlock, stack)
        );
        if (!summary.retained().isEmpty()) {
            for (int slot = 0; slot < worker.getInventory().getContainerSize(); slot++) {
                var stack = worker.getInventory().getItem(slot);
                if (!stack.isEmpty()) WorkerDrops.keep(worker.level().getDataStorage(), dropBlock, stack);
            }
            if (carried != null && !carried.isEmpty()) WorkerDrops.keep(worker.level().getDataStorage(), dropBlock, carried);
        }
        if (carried != null && carried.isEmpty() && worker.containerMenu != null) {
            worker.containerMenu.setCarried(ItemStack.EMPTY);
        }
        if (canReturnToMain && !summary.returnedToKiko().isEmpty()) {
            main.containerMenu.broadcastChanges();
        }
        worker.leave();
        return summary;
    }

    public static void evacuateAllOnlineWorkers(MinecraftServer server) {
        if (server == null) return;
        for (KikoPlayer worker : KikoPlayer.onlineWorkers(server)) {
            try {
                evacuateAndDespawn(server, worker);
            } catch (RuntimeException failure) {
                LOG.warn("回收工作分身 {} 时出现异常", worker.getGameProfile().name(), failure);
            }
        }
    }

    public static Object run(JsonObject args,
                             CommandSourceStack source,
                             KikoJob<?> parentJob,
                             String fallbackModel,
                             KikoAiConfig config,
                             SkillCatalog catalog,
                             Path memory,
                             BooleanSupplier isCancelled,
                             OpenAi.Transport transport) throws Exception {
        int maxWorkers = config.maxWorkers();
        if (maxWorkers <= 0) {
            return Map.of("error", "当前已在 ai.toml 中停用工作分身（max_workers = 0）。");
        }
        if (args == null || !args.has("workers") || !args.get("workers").isJsonArray()) {
            return Map.of("error", "workers 参数必须为非空数组。");
        }
        JsonArray arr = args.getAsJsonArray("workers");
        if (arr.isEmpty()) {
            return Map.of("error", "请至少指定 1 名要派出的工作分身。");
        }
        if (arr.size() > maxWorkers) {
            return Map.of("error", "单次最多同时派出 " + maxWorkers + " 名工作分身，请合并或分批执行。");
        }

        var specs = new ArrayList<WorkerSpec>(arr.size());
        var reservedNames = new HashSet<String>();
        reservedNames.add(KikoPlayer.NAME.toLowerCase(Locale.ROOT));
        for (int i = 0; i < arr.size(); i++) {
            JsonElement elem = arr.get(i);
            if (!elem.isJsonObject()) return Map.of("error", "workers 第 " + (i + 1) + " 项格式无效。");
            JsonObject obj = elem.getAsJsonObject();
            String rawTag = obj.has("tag") && obj.get("tag").isJsonPrimitive() ? obj.get("tag").getAsString().strip() : "";
            String task = obj.has("task") && obj.get("task").isJsonPrimitive() ? obj.get("task").getAsString().strip() : "";
            if (task.isEmpty()) {
                return Map.of("error", "分身 #" + (i + 1) + " 的任务说明 task 不能为空。");
            }
            String workerName = sanitizeWorkerName(rawTag, i, reservedNames);
            specs.add(new WorkerSpec(rawTag, workerName, task));
        }

        int requestedCount = specs.size();
        synchronized (SLOT_LOCK) {
            int available = maxWorkers - activeWorkersCount;
            if (requestedCount > available) {
                return Map.of("error", "当前全服可用分身名额不足（请求 " + requestedCount + " 名，当前空闲 "
                    + Math.max(0, available) + "/" + maxWorkers + " 名），请减少数量或稍后再试。");
            }
            activeWorkersCount += requestedCount;
        }

        var server = source.getServer();
        var spawnedWorkers = new ArrayList<KikoPlayer>(requestedCount);
        var workerIds = new ArrayList<UUID>(requestedCount);
        for (int i = 0; i < requestedCount; i++) {
            UUID id;
            do {
                id = UUID.randomUUID();
            } while (id.equals(KikoPlayer.ID) || workerIds.contains(id));
            workerIds.add(id);
        }
        var lpCleanups = new ArrayList<Runnable>();
        String mainSummaryPos;
        try {
            if (FabricLoader.getInstance().isModLoaded("luckperms")) {
                lpCleanups.addAll(LpBridge.preload(workerIds));
            }
            record SpawnBatch(List<KikoPlayer> workers, String mainPos, String error) {}
            CompletableFuture<SpawnBatch> spawnFuture = server.submit(() -> {
                if (isCancelled.getAsBoolean()) {
                    return new SpawnBatch(List.of(), "", "任务已取消。");
                }
                KikoPlayer main = KikoPlayer.online(server);
                if (main == null || main.isDeadOrDying()) {
                    return new SpawnBatch(List.of(), "", "主麦泽尚未就位，无法召唤工作分身。");
                }
                for (ServerPlayer existing : server.getPlayerList().getPlayers()) {
                    reservedNames.add(existing.getGameProfile().name().toLowerCase(Locale.ROOT));
                }
                var created = new ArrayList<KikoPlayer>(requestedCount);
                try {
                    for (int i = 0; i < specs.size(); i++) {
                        WorkerSpec spec = specs.get(i);
                        String finalName = server.getPlayerList().getPlayerByName(spec.workerName()) == null
                            ? spec.workerName()
                            : sanitizeWorkerName(spec.tag(), i, reservedNames);
                        if (!finalName.equals(spec.workerName())) {
                            specs.set(i, new WorkerSpec(spec.tag(), finalName, spec.task()));
                        }
                        Vec3 pos = findWorkerSpawnPos(main, i);
                        created.add(KikoPlayer.spawnWorker(server, workerIds.get(i), finalName, main.level(), pos, main.getYRot(), main.getXRot()));
                    }
                    String mp = String.format(Locale.ROOT, "%s (%d, %d, %d)",
                        main.level().dimension().identifier(),
                        main.getBlockX(), main.getBlockY(), main.getBlockZ());
                    return new SpawnBatch(created, mp, null);
                } catch (IOException | RuntimeException spawnErr) {
                    for (KikoPlayer partial : created) {
                        evacuateAndDespawn(server, partial);
                    }
                    return new SpawnBatch(List.of(), "", "召唤工作分身失败：" + spawnErr.getMessage());
                }
            });
            // 生成任务一旦提交至主线程，即便中途并发取消也需等待结果返回，确保已生成的分身实体必定被清理。
            SpawnBatch spawned = spawnFuture.join();
            if (spawned.error() != null) {
                return Map.of("error", spawned.error());
            }
            spawnedWorkers.addAll(spawned.workers());
            if (Thread.interrupted() || isCancelled.getAsBoolean()) throw new InterruptedException();
            mainSummaryPos = spawned.mainPos();

            boolean externalRestricted = (parentJob != null && parentJob.externalPlatform != null && !parentJob.externalPlatform.isBlank())
                || KikoExternalBridge.lookup(source) != null;
            List<String> configuredModels = config.subagentModels();
            var workerJobs = new ArrayList<KikoJob<CommandSourceStack>>(requestedCount);
            for (int i = 0; i < requestedCount; i++) {
                var wj = new KikoJob<>(specs.get(i).workerName(), specs.get(i).task(), source);
                wj.config = config;
                if (parentJob != null) {
                    wj.externalPlatform = parentJob.externalPlatform;
                    wj.externalUserName = parentJob.externalUserName;
                }
                workerJobs.add(wj);
            }

            if (parentJob != null) {
                List<String> names = specs.stream().map(WorkerSpec::workerName).toList();
                parentJob.activity = "分身协作中（" + String.join("、", names) + "）";
            }

            record RawOutcome(String status, String report, String modelUsed) {}
            var rawOutcomes = new ArrayList<RawOutcome>(requestedCount);
            try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
                List<Future<RawOutcome>> futures = new ArrayList<>(requestedCount);
                try {
                    for (int i = 0; i < requestedCount; i++) {
                        final int idx = i;
                        final WorkerSpec spec = specs.get(i);
                        final KikoPlayer actor = spawnedWorkers.get(i);
                        final KikoJob<CommandSourceStack> workerJob = workerJobs.get(i);
                        String chosenModel = idx < configuredModels.size() && !configuredModels.get(idx).isEmpty()
                            ? configuredModels.get(idx)
                            : (config.defaultModel().isEmpty() ? fallbackModel : config.defaultModel());
                        workerJob.model = chosenModel;
                        KikoTelemetry subTelemetry = parentJob == null ? null
                            : parentJob.telemetry.withSource("worker:" + spec.workerName());

                        KikoTools.LiveTool workerLive = (toolName, toolArgs) -> {
                            if (isCancelled.getAsBoolean()) return Map.of("error", "父任务已取消。");
                            if (KikoSchematics.isFileQuery(toolName)) {
                                return KikoSchematics.query(server, toolName, toolArgs,
                                    () -> !isCancelled.getAsBoolean());
                            }
                            var call = server.submit(() -> {
                                if (isCancelled.getAsBoolean()) return Map.of("error", "父任务已取消。");
                                if (actor.isRemoved() || actor.isDeadOrDying()) {
                                    return Map.of("error", "工作分身 " + spec.workerName() + " 已离线或死亡。");
                                }
                                return top.spco.kiko.session.AgentRuntime.world(parentJob, source, actor, toolName, toolArgs);
                            });
                            return workerJob.awaitWorldTool(toolName, call, subTelemetry != null ? subTelemetry : workerJob.telemetry);
                        };

                        String workerPrompt = "【当前执行身份：工作分身 " + spec.workerName() + "】\n"
                            + "你是主麦泽（Kiko，召唤你时位于 " + mainSummaryPos + "）派出的专属工作分身，拥有独立背包并遵守自身 4 格交互半径。\n"
                            + "请严格完成下方分配给你的子任务。注意：\n"
                            + "1. get_kiko_inventory 查看的是你（" + spec.workerName() + "）自己的背包；\n"
                            + "2. 任务结束前必须把取得的材料存入指定目标容器，或用 kiko_walk_to 走回主麦泽 4 格内调用 handover_to_kiko（传 {\"items\":[]} 可一键交接全部背包物品）移交给主麦泽，确保下线前清空背包；\n"
                            + "3. 完成后简明汇报实拿、合成与交付结果。\n\n"
                            + "【分配任务】\n" + spec.task();

                        futures.add(pool.submit(() -> {
                            try (var workerTools = KikoTools.forWorker(memory, config, workerLive, catalog, spec.workerName(), externalRestricted)) {
                                if (parentJob != null) workerTools.disableTools(parentJob.disabledTools);
                                String reply = KikoAgent.run(workerPrompt, chosenModel, config, workerTools,
                                    transport, new JsonArray(), workerJob, false, subTelemetry);
                                return new RawOutcome("completed", reply, workerJob.model);
                            }
                        }));
                    }

                    for (int i = 0; i < futures.size(); i++) {
                        Future<RawOutcome> future = futures.get(i);
                        WorkerSpec spec = specs.get(i);
                        try {
                            rawOutcomes.add(future.get());
                        } catch (CancellationException cancelled) {
                            rawOutcomes.add(new RawOutcome("cancelled",
                                "工作分身 " + spec.workerName() + " 已取消。", workerJobs.get(i).model));
                        } catch (ExecutionException exec) {
                            if (exec.getCause() instanceof Error err) throw err;
                            String msg = exec.getCause() != null && exec.getCause().getMessage() != null
                                ? exec.getCause().getMessage() : "子代理执行失败";
                            rawOutcomes.add(new RawOutcome("error",
                                "工作分身 " + spec.workerName() + " 执行出错：" + msg, workerJobs.get(i).model));
                        }
                    }
                } finally {
                    futures.forEach(f -> f.cancel(true));
                }
            }

            List<EvacuationSummary> evacuations = cleanupWorkersOnServer(server, spawnedWorkers);
            spawnedWorkers.clear();

            var results = new ArrayList<Map<String, Object>>(requestedCount);
            for (int i = 0; i < requestedCount; i++) {
                WorkerSpec spec = specs.get(i);
                RawOutcome outcome = i < rawOutcomes.size()
                    ? rawOutcomes.get(i)
                    : new RawOutcome("cancelled", "分身未完成执行。", "");
                EvacuationSummary evac = i < evacuations.size()
                    ? evacuations.get(i)
                    : new EvacuationSummary(Map.of(), Map.of(), Map.of(), null, "");

                var item = new LinkedHashMap<String, Object>();
                item.put("worker", spec.workerName());
                item.put("status", outcome.status());
                item.put("model", outcome.modelUsed());
                item.put("report", outcome.report());
                if (!evac.returnedToKiko().isEmpty()) {
                    item.put("auto_returned_to_kiko", evac.returnedToKiko());
                }
                if (!evac.droppedOnGround().isEmpty()) {
                    item.put("dropped_on_ground", evac.droppedOnGround());
                    item.put("drop_dimension", evac.dimension());
                    item.put("drop_position", evac.dropPosition());
                }
                if (!evac.retained().isEmpty()) {
                    item.put("pending_ground_drops", evac.retained());
                }
                results.add(item);
            }
            return Map.of("workers_dispatched", requestedCount, "results", results);
        } finally {
            try {
                if (!spawnedWorkers.isEmpty()) cleanupWorkersOnServer(server, spawnedWorkers);
            } finally {
                for (Runnable cleanup : lpCleanups) {
                    try { cleanup.run(); } catch (RuntimeException ignored) {}
                }
                synchronized (SLOT_LOCK) {
                    activeWorkersCount -= requestedCount;
                }
            }
        }
    }

    public record GroupSyncPlan<T>(List<T> dataToRemove,
                                   List<T> dataToAdd,
                                   List<T> transientToRemove,
                                   List<T> transientToAdd,
                                   String newPrimaryGroup) {
        public boolean hasChanges() {
            return !dataToRemove.isEmpty()
                || !dataToAdd.isEmpty()
                || !transientToRemove.isEmpty()
                || !transientToAdd.isEmpty()
                || newPrimaryGroup != null;
        }
    }

    public static <T> GroupSyncPlan<T> computeGroupSyncPlan(Collection<T> mainData,
                                                            Collection<T> workerData,
                                                            Collection<T> mainTransient,
                                                            Collection<T> workerTransient,
                                                            String mainPrimary,
                                                            String workerPrimary) {
        if ((mainData == null || mainData.isEmpty()) && (mainTransient == null || mainTransient.isEmpty())) {
            return new GroupSyncPlan<>(List.of(), List.of(), List.of(), List.of(), null);
        }
        Set<T> desiredData = mainData == null ? Set.of() : new LinkedHashSet<>(mainData);
        Set<T> currentData = workerData == null ? Set.of() : new LinkedHashSet<>(workerData);
        List<T> dataToRemove = currentData.stream().filter(n -> !desiredData.contains(n)).toList();
        List<T> dataToAdd = desiredData.stream().filter(n -> !currentData.contains(n)).toList();

        Set<T> desiredTransient = mainTransient == null ? Set.of() : new LinkedHashSet<>(mainTransient);
        Set<T> currentTransient = workerTransient == null ? Set.of() : new LinkedHashSet<>(workerTransient);
        List<T> transientToRemove = currentTransient.stream().filter(n -> !desiredTransient.contains(n)).toList();
        List<T> transientToAdd = desiredTransient.stream().filter(n -> !currentTransient.contains(n)).toList();

        String normalizedMainPrimary = mainPrimary == null ? "" : mainPrimary.strip();
        String normalizedWorkerPrimary = workerPrimary == null ? "" : workerPrimary.strip();
        String newPrimary = !normalizedMainPrimary.isEmpty()
            && !normalizedMainPrimary.equalsIgnoreCase(normalizedWorkerPrimary)
            ? normalizedMainPrimary
            : null;

        return new GroupSyncPlan<>(dataToRemove, dataToAdd, transientToRemove, transientToAdd, newPrimary);
    }

    public static void syncOnlineWorkerGroups(MinecraftServer server) {
        if (!FabricLoader.getInstance().isModLoaded("luckperms")) return;
        List<KikoPlayer> workers = KikoPlayer.onlineWorkers(server);
        if (workers.isEmpty()) return;
        List<UUID> ids = workers.stream().map(KikoPlayer::getUUID).toList();
        LpBridge.resyncLoadedWorkers(ids);
    }

    /**
     * 隔离 LuckPerms 可选依赖的分身权限组同步逻辑（内部保留全限定类名，避免未安装 LuckPerms 时触发类加载错误）。
     */
    private static final class LpBridge {
        static List<Runnable> preload(List<UUID> ids) {
            var cleanups = new ArrayList<Runnable>(ids.size());
            try {
                var users = net.luckperms.api.LuckPermsProvider.get().getUserManager();
                var mainUser = users.getUser(KikoPlayer.ID);
                if (mainUser == null) {
                    mainUser = users.loadUser(KikoPlayer.ID).get(3, TimeUnit.SECONDS);
                }
                final var sourceMain = mainUser;
                var futures = new ArrayList<CompletableFuture<Runnable>>(ids.size());
                for (UUID workerId : ids) {
                    futures.add(users.loadUser(workerId)
                        .thenApply(workerUser -> {
                            syncWorkerGroupsFromMain(sourceMain, workerUser);
                            return (Runnable) () -> users.cleanupUser(workerUser);
                        }));
                }
                for (var f : futures) {
                    cleanups.add(f.get(3, TimeUnit.SECONDS));
                }
            } catch (Exception ignored) {
            }
            return cleanups;
        }

        static void resyncLoadedWorkers(List<UUID> workerIds) {
            try {
                var users = net.luckperms.api.LuckPermsProvider.get().getUserManager();
                var mainUser = users.getUser(KikoPlayer.ID);
                if (mainUser == null) return;
                for (UUID id : workerIds) {
                    var workerUser = users.getUser(id);
                    if (workerUser != null) {
                        syncWorkerGroupsFromMain(mainUser, workerUser);
                    }
                }
            } catch (Throwable ignored) {
            }
        }

        static boolean syncWorkerGroupsFromMain(net.luckperms.api.model.user.User mainUser,
                                                net.luckperms.api.model.user.User workerUser) {
            if (mainUser == null || workerUser == null) return false;
            var predicate = net.luckperms.api.node.NodeType.INHERITANCE.predicate();
            var mainDataGroups = mainUser.data().toCollection().stream().filter(predicate).toList();
            var workerDataGroups = workerUser.data().toCollection().stream().filter(predicate).toList();
            var mainTransientGroups = mainUser.transientData().toCollection().stream().filter(predicate).toList();
            var workerTransientGroups = workerUser.transientData().toCollection().stream().filter(predicate).toList();

            var plan = computeGroupSyncPlan(
                mainDataGroups, workerDataGroups,
                mainTransientGroups, workerTransientGroups,
                mainUser.getPrimaryGroup(), workerUser.getPrimaryGroup()
            );
            if (!plan.hasChanges()) return false;

            for (var node : plan.dataToAdd()) {
                workerUser.data().add(node);
            }
            for (var node : plan.transientToAdd()) {
                workerUser.transientData().add(node);
            }
            if (plan.newPrimaryGroup() != null) {
                workerUser.setPrimaryGroup(plan.newPrimaryGroup());
            }
            for (var node : plan.dataToRemove()) {
                workerUser.data().remove(node);
            }
            for (var node : plan.transientToRemove()) {
                workerUser.transientData().remove(node);
            }
            return true;
        }
    }

    private static List<EvacuationSummary> cleanupWorkersOnServer(MinecraftServer server, List<KikoPlayer> workers) {
        return server.submit(() -> {
            var summaries = new ArrayList<EvacuationSummary>(workers.size());
            for (KikoPlayer worker : workers) summaries.add(evacuateAndDespawn(server, worker));
            return List.copyOf(summaries);
        }).join();
    }

    private static Vec3 findWorkerSpawnPos(KikoPlayer main, int index) {
        var level = main.level();
        Vec3 base = main.position();
        int total = SPAWN_OFFSETS.length;
        for (int step = 0; step < total; step++) {
            int[] offset = SPAWN_OFFSETS[(index + step) % total];
            Vec3 candidate = new Vec3(Math.floor(base.x) + 0.5 + offset[0], Math.floor(base.y), Math.floor(base.z) + 0.5 + offset[1]);
            BlockPos blockPos = BlockPos.containing(candidate);
            BlockPos floor = blockPos.below();
            var standingBox = main.getDefaultDimensions(Pose.STANDING).makeBoundingBox(candidate);
            if (level.isLoaded(floor)
                && level.getWorldBorder().isWithinBounds(blockPos)
                && level.getBlockState(floor).isFaceSturdy(level, floor, Direction.UP)
                && KikoNavigator.classifyBlock(level, floor, level.getBlockState(floor)) != KikoNavigator.Cell.HAZARD
                && KikoNavigator.classifyBlock(level, blockPos, level.getBlockState(blockPos)) == KikoNavigator.Cell.PASSABLE
                && KikoNavigator.classifyBlock(level, blockPos.above(), level.getBlockState(blockPos.above())) == KikoNavigator.Cell.PASSABLE
                && level.noCollision(main, standingBox)) {
                return candidate;
            }
        }
        return base;
    }
}
