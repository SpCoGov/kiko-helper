package top.spco.kiko.world;

import top.spco.kiko.ai.OpenAi;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mojang.serialization.Dynamic;
import net.minecraft.SharedConstants;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.ByteArrayTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntArrayTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.NumericTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.permissions.Permissions;
import net.minecraft.util.ProblemReporter;
import net.minecraft.util.datafix.DataFixers;
import net.minecraft.util.datafix.fixes.References;
import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.EntityBlock;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.level.block.entity.BannerBlockEntity;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.block.entity.BaseContainerBlockEntity;
import net.minecraft.world.level.block.entity.BeehiveBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BrewingStandBlockEntity;
import net.minecraft.world.level.block.entity.CampfireBlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.ChiseledBookShelfBlockEntity;
import net.minecraft.world.level.block.entity.CommandBlockEntity;
import net.minecraft.world.level.block.entity.ComparatorBlockEntity;
import net.minecraft.world.level.block.entity.CrafterBlockEntity;
import net.minecraft.world.level.block.entity.DecoratedPotBlockEntity;
import net.minecraft.world.level.block.entity.JukeboxBlockEntity;
import net.minecraft.world.level.block.entity.LecternBlockEntity;
import net.minecraft.world.level.block.entity.RandomizableContainerBlockEntity;
import net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity;
import net.minecraft.world.level.block.entity.SignBlockEntity;
import net.minecraft.world.level.block.entity.SignText;
import net.minecraft.world.level.block.entity.SignTextSlot;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.storage.TagValueInput;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import java.util.PriorityQueue;
import java.util.concurrent.CompletableFuture;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * 世界方块状态与方块实体数据只读查询器：支持按离散坐标列表（{@code positions}）或三维区域（{@code region}）
 * 分步扫描方块状态属性及告示牌、讲台、比较器、蜂巢、熔炉、命令方块等方块实体详情，并对未生成战利品和上锁容器做脱敏保护。
 */
public final class KikoBlockData {
    public static final int MAX_POSITIONS = 64;
    public static final int MAX_FILTER_BLOCKS = 32;
    public static final int MAX_LIMIT = 150;
    public static final int MAX_BE_REGION_SPAN = 128;
    public static final int MAX_BLOCK_SCAN_VOLUME = 32_768;
    public static final int MAX_RESPONSE_CHARS = 18_000;
    public static final int MAX_GENERIC_NBT_CHARS = 1_000;
    public static final int MAX_BOOK_PAGE_PREVIEW_CHARS = 500;
    private static final String DEDICATED_CONTAINER_HINT =
        "箱子、大箱子、木桶和潜影盒库存请优先使用专用工具 read_container / read_containers / read_warehouse 读取。";

    private KikoBlockData() {}

    /**
     * 读取指定坐标列表或三维区域内的方块状态与方块实体数据（区域模式通过 {@link WorldReadQueue} 分帧执行，不强制加载区块）。
     */
    public static Object readBlockData(CommandSourceStack source, JsonObject args) {
        var server = source.getServer();
        ServerLevel level = source.getLevel();
        String dimension = KikoWorldJson.stringArg(args, "dimension");
        if (dimension == null) return Map.of("error", "dimension 参数必须为字符串。");
        if (!dimension.isEmpty()) {
            var dimId = Identifier.tryParse(dimension);
            level = dimId == null ? null : server.getLevel(ResourceKey.create(Registries.DIMENSION, dimId));
            if (level == null) return Map.of("error", "找不到这个已加载的维度。");
        }

        Query query;
        try {
            query = parseQuery(args);
        } catch (IllegalArgumentException invalid) {
            return Map.of("error", invalid.getMessage());
        }
        boolean allowCommandText = source.permissions().hasPermission(Permissions.COMMANDS_ADMIN);
        String dimName = level.dimension().identifier().toString();
        if (!query.positions().isEmpty()) {
            var rows = new BlockRows(query.limit());
            var unloaded = new ArrayList<List<Integer>>();
            for (BlockPos pos : query.positions()) {
                if (!level.isLoaded(pos)) {
                    unloaded.add(List.of(pos.getX(), pos.getY(), pos.getZ()));
                    continue;
                }
                BlockState state = level.getBlockState(pos);
                if (!query.filter().isEmpty() && !query.filter().contains(state.getBlock())) continue;
                rows.count(state.getBlock());
                if (rows.details.size() < query.limit()) rows.details.add(describeBlock(pos, state,
                    level.getBlockEntity(pos), level.registryAccess(), allowCommandText));
            }

            var result = new LinkedHashMap<String, Object>();
            result.put("dimension", dimName);
            result.put("mode", "positions");
            result.put("requested", query.positions().size());
            if (!unloaded.isEmpty()) result.put("unloaded_positions", unloaded);
            return CompletableFuture.supplyAsync(() -> rows.finish(result));
        }

        if (!level.isInWorldBounds(query.min()) || !level.isInWorldBounds(query.max())) {
            return Map.of("error", "查询范围超出当前维度的世界边界或建造高度。");
        }
        var scan = new RegionRead(level, query.min(), query.max(), query.filter(), query.entitiesOnly(), allowCommandText, query.limit());
        var capture = WorldReadQueue.submit(scan::step);
        var result = capture.thenApplyAsync(scan.rows::finish);
        result.whenComplete((value, error) -> {
            if (result.isCancelled()) capture.cancel(false);
        });
        return result;
    }

    record Query(int limit, Set<Block> filter, List<BlockPos> positions, BlockPos min, BlockPos max, boolean entitiesOnly) {}

    /** 世界与投影使用相同的坐标去重、方块过滤和范围校验。 */
    static Query parseQuery(JsonObject args) {
        String mode = KikoWorldJson.stringArg(args, "mode");
        if (mode == null || (!mode.equals("positions") && !mode.equals("region"))) {
            throw new IllegalArgumentException("mode 参数无效，应为 positions 或 region。");
        }

        Integer limitVal = KikoWorldJson.intArg(args, "limit");
        if (limitVal == null || limitVal < 1 || limitVal > MAX_LIMIT) {
            throw new IllegalArgumentException("limit 必须在 1 到 " + MAX_LIMIT + " 之间。");
        }
        int limit = limitVal;

        Set<Block> filterBlocks = new HashSet<>();
        if (args.has("filter_blocks") && !args.get("filter_blocks").isJsonNull()) {
            if (!args.get("filter_blocks").isJsonArray()) {
                throw new IllegalArgumentException("filter_blocks 必须是字符串数组。");
            }
            JsonArray arr = args.getAsJsonArray("filter_blocks");
            if (arr.size() > MAX_FILTER_BLOCKS) {
                throw new IllegalArgumentException("单次最多指定 " + MAX_FILTER_BLOCKS + " 种过滤方块 ID。");
            }
            for (JsonElement elem : arr) {
                if (!elem.isJsonPrimitive() || !elem.getAsJsonPrimitive().isString()) {
                    throw new IllegalArgumentException("filter_blocks 包含无效元素。");
                }
                String raw = elem.getAsString().strip();
                var id = Identifier.tryParse(raw);
                if (id == null || !BuiltInRegistries.BLOCK.containsKey(id)) {
                    throw new IllegalArgumentException("未知方块 ID：" + raw);
                }
                filterBlocks.add(BuiltInRegistries.BLOCK.getValue(id));
            }
        }

        if (mode.equals("positions")) {
            if (!args.has("positions") || !args.get("positions").isJsonArray()) {
                throw new IllegalArgumentException("positions 模式下 positions 必须是非空数组。");
            }
            JsonArray posArr = args.getAsJsonArray("positions");
            if (posArr.isEmpty()) throw new IllegalArgumentException("positions 列表不能为空。");
            if (posArr.size() > MAX_POSITIONS) {
                throw new IllegalArgumentException("单次最多查询 " + MAX_POSITIONS + " 个方块坐标。");
            }
            var uniquePositions = new LinkedHashSet<BlockPos>();
            for (JsonElement elem : posArr) {
                if (!elem.isJsonObject()) throw new IllegalArgumentException("positions 条目格式无效。");
                JsonObject obj = elem.getAsJsonObject();
                Integer x = KikoWorldJson.intArg(obj, "x");
                Integer y = KikoWorldJson.intArg(obj, "y");
                Integer z = KikoWorldJson.intArg(obj, "z");
                if (x == null || y == null || z == null) {
                    throw new IllegalArgumentException("positions 条目需要有效的整数 x/y/z。");
                }
                uniquePositions.add(new BlockPos(x, y, z));
            }

            return new Query(limit, filterBlocks, List.copyOf(uniquePositions), null, null, false);
        }

        // 区域扫描模式（region）
        Integer x1 = KikoWorldJson.intArg(args, "x1");
        Integer y1 = KikoWorldJson.intArg(args, "y1");
        Integer z1 = KikoWorldJson.intArg(args, "z1");
        Integer x2 = KikoWorldJson.intArg(args, "x2");
        Integer y2 = KikoWorldJson.intArg(args, "y2");
        Integer z2 = KikoWorldJson.intArg(args, "z2");
        if (x1 == null || y1 == null || z1 == null || x2 == null || y2 == null || z2 == null) {
            throw new IllegalArgumentException("region 模式需要有效的整数坐标 x1/y1/z1/x2/y2/z2。");
        }
        int minX = Math.min(x1, x2), maxX = Math.max(x1, x2);
        int minY = Math.min(y1, y2), maxY = Math.max(y1, y2);
        int minZ = Math.min(z1, z2), maxZ = Math.max(z1, z2);
        boolean onlyBlockEntities = KikoWorldJson.boolArg(args, "only_block_entities", false);

        String rangeErr = Logic.validateRegion(minX, minY, minZ, maxX, maxY, maxZ, onlyBlockEntities);
        if (rangeErr != null) throw new IllegalArgumentException(rangeErr);
        return new Query(limit, filterBlocks, List.of(), new BlockPos(minX, minY, minZ),
            new BlockPos(maxX, maxY, maxZ), onlyBlockEntities);
    }

    static final class BlockRows {
        final int limit;
        final Object2IntOpenHashMap<Block> counts = new Object2IntOpenHashMap<>();
        final List<Map<String, Object>> details = new ArrayList<>();
        int total;

        BlockRows(int limit) { this.limit = limit; }

        void count(Block block) {
            counts.addTo(block, 1);
            total++;
        }

        Map<String, Object> finish(Map<String, Object> result) {
            var byId = new TreeMap<String, Integer>();
            counts.forEach((block, n) -> byId.put(BuiltInRegistries.BLOCK.getKey(block).toString(), n));
            result.putAll(Logic.packBlocks(details, byId, total, limit, MAX_RESPONSE_CHARS));
            return result;
        }
    }

    private static final class RegionRead {
        private record Match(BlockPos pos, BlockState state) {}
        private static final Comparator<Match> ORDER = Comparator.comparingInt((Match m) -> m.pos.getY())
            .thenComparingInt(m -> m.pos.getZ()).thenComparingInt(m -> m.pos.getX());
        final ServerLevel level;
        final BlockPos min, max;
        final Set<Block> filter;
        final boolean entitiesOnly, commandText;
        final BlockRows rows;
        final PriorityQueue<Match> first = new PriorityQueue<>(ORDER.reversed());
        final Set<Long> unloaded = new HashSet<>();
        final BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
        int x, y, z, cx, cz, skipped;
        boolean done;

        RegionRead(ServerLevel level, BlockPos min, BlockPos max, Set<Block> filter, boolean entitiesOnly,
                   boolean commandText, int limit) {
            this.level = level;
            this.min = min;
            this.max = max;
            this.filter = filter;
            this.entitiesOnly = entitiesOnly;
            this.commandText = commandText;
            rows = new BlockRows(limit);
            x = min.getX(); y = min.getY(); z = min.getZ();
            cx = x >> 4; cz = z >> 4;
        }

        Map<String, Object> step() {
            if (!done) {
                if (entitiesOnly) scanChunkEntities();
                else scanBlocks();
                return null;
            }
            if (!first.isEmpty()) {
                Match m = first.remove();
                var chunk = level.getChunkSource().getChunkNow(m.pos.getX() >> 4, m.pos.getZ() >> 4);
                var entity = chunk != null && chunk.getBlockState(m.pos) == m.state ? chunk.getBlockEntity(m.pos) : null;
                rows.details.add(describeBlock(m.pos, m.state, entity, level.registryAccess(), commandText));
                return null;
            }
            if (entitiesOnly) Collections.reverse(rows.details);
            var result = new LinkedHashMap<String, Object>();
            result.put("dimension", level.dimension().identifier().toString());
            result.put("mode", "region");
            result.put("from", List.of(min.getX(), min.getY(), min.getZ()));
            result.put("to", List.of(max.getX(), max.getY(), max.getZ()));
            result.put("only_block_entities", entitiesOnly);
            if (skipped > 0) {
                result.put("skipped_dedicated_containers", skipped);
                result.put("dedicated_tool_hint", DEDICATED_CONTAINER_HINT);
            }
            if (!unloaded.isEmpty()) result.put("unloaded_chunks", unloaded.size());
            return result;
        }

        private LevelChunk loadedChunk(int chunkX, int chunkZ) {
            var chunk = level.getChunkSource().getChunkNow(chunkX, chunkZ);
            if (chunk == null) unloaded.add(((long) chunkX << 32) ^ (chunkZ & 0xffffffffL));
            return chunk;
        }

        private void scanChunkEntities() {
            var chunk = loadedChunk(cx, cz);
            if (chunk != null) {
                for (var be : chunk.getBlockEntities().values()) {
                    var pos = be.getBlockPos();
                    if (pos.getX() < min.getX() || pos.getX() > max.getX() || pos.getY() < min.getY()
                        || pos.getY() > max.getY() || pos.getZ() < min.getZ() || pos.getZ() > max.getZ()) continue;
                    if (filter.isEmpty() && isDedicatedContainerBlockEntity(be)) { skipped++; continue; }
                    var state = chunk.getBlockState(pos);
                    if (!filter.isEmpty() && !filter.contains(state.getBlock())) continue;
                    rows.count(state.getBlock());
                    var match = new Match(pos, state);
                    if (first.size() < rows.limit) first.add(match);
                    else if (ORDER.compare(match, first.element()) < 0) { first.remove(); first.add(match); }
                }
            }
            if (++cz > (max.getZ() >> 4)) {
                cz = min.getZ() >> 4;
                done = ++cx > (max.getX() >> 4);
            }
        }

        private void scanBlocks() {
            // 按 Y/Z/X 顺序每次扫描单个区块内的一段 X 行，跨刻期间也绝不触发区块加载。
            var chunk = loadedChunk(x >> 4, z >> 4);
            int last = Math.min(max.getX(), x | 15);
            if (chunk != null) {
                for (; x <= last; x++) {
                    cursor.set(x, y, z);
                    var state = chunk.getBlockState(cursor);
                    if (filter.isEmpty() ? state.isAir() : !filter.contains(state.getBlock())) continue;
                    var be = state.hasBlockEntity() ? chunk.getBlockEntity(cursor) : null;
                    if (filter.isEmpty() && be != null && isDedicatedContainerBlockEntity(be)) { skipped++; continue; }
                    rows.count(state.getBlock());
                    if (rows.details.size() < rows.limit)
                        rows.details.add(describeBlock(cursor.immutable(), state, be, level.registryAccess(), commandText));
                }
            }
            x = last + 1;
            if (x > max.getX()) {
                x = min.getX();
                if (++z > max.getZ()) { z = min.getZ(); done = ++y > max.getY(); }
            }
        }
    }

    private static boolean isDedicatedContainerBlockEntity(BlockEntity be) {
        return be instanceof ChestBlockEntity
            || be instanceof BarrelBlockEntity
            || be instanceof ShulkerBoxBlockEntity;
    }

    private static Map<String, Object> describeBlock(BlockPos pos, BlockState state, BlockEntity be,
                                                     HolderLookup.Provider registries, boolean allowCommandText) {
        var row = blockRow(pos, state);
        if (be != null) {
            row.put("block_entity", describeBlockEntity(be, registries, allowCommandText, false));
        }
        return row;
    }

    static Map<String, Object> blockRow(BlockPos pos, BlockState state) {
        var row = new LinkedHashMap<String, Object>();
        row.put("position", List.of(pos.getX(), pos.getY(), pos.getZ()));
        row.put("block", BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString());
        Map<String, Object> props = Logic.extractBlockStateProperties(state);
        if (!props.isEmpty()) {
            row.put("state", props);
        }
        return row;
    }

    /** 用图纸方块创建独立实例，仅反序列化保存的数据。绝不绑定世界、开箱、生成战利品或执行命令。 */
    static Map<String, Object> describeSchematic(BlockPos pos, BlockState state, CompoundTag saved,
                                                  HolderLookup.Provider registries, int dataVersion) {
        var row = blockRow(pos, state);
        if (!(state.getBlock() instanceof EntityBlock factory)) return row;
        row.put("block_entity", schematicBlockEntity(pos, state, factory, saved, registries, dataVersion, null));
        return row;
    }

    static Map<String, Object> schematicBlockEntity(BlockPos pos, BlockState state, EntityBlock factory, CompoundTag saved,
                                                     HolderLookup.Provider registries, int dataVersion, List<ItemStack> stacks) {
        var status = new LinkedHashMap<String, Object>();
        status.put("status", saved == null ? "missing" : "invalid");
        try {
            var be = factory.newBlockEntity(pos, state);
            if (be == null) return status;
            var type = BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(be.getType());
            status.put("type", type.toString());
            if (be instanceof BaseContainerBlockEntity) {
                status.put("inventory_status", saved == null ? "missing" : "invalid");
                status.put("inventory_completeness", "unknown");
            }
            if (saved == null) return status;
            boolean locked = saved.contains("lock") || (saved.contains("Lock") && !saved.getStringOr("Lock", "?").isEmpty());
            if (saved.contains("LootTable") || locked) {
                status.put("status", "protected");
                status.put(saved.contains("LootTable") ? "loot_ungenerated" : "locked", true);
                if (be instanceof BaseContainerBlockEntity) status.put("inventory_status", "protected");
                return status;
            }
            var tag = saved;
            int currentVersion = SharedConstants.getCurrentVersion().dataVersion().version();
            if (dataVersion > 0 && dataVersion < currentVersion) {
                var fixed = DataFixers.getDataFixer().update(References.BLOCK_ENTITY,
                    new Dynamic<>(NbtOps.INSTANCE, saved.copy()), dataVersion, currentVersion);
                if (!(fixed.getValue() instanceof CompoundTag updated)) return status;
                tag = updated;
            }
            if (!type.equals(Identifier.tryParse(tag.getStringOr("id", type.toString())))) return status;
            var problems = new ProblemReporter.Collector();
            be.loadWithComponents(TagValueInput.create(problems, registries, tag));
            if (!problems.isEmpty()) return status;
            var data = describeBlockEntity(be, registries, false, true);
            if (be instanceof BaseContainerBlockEntity container) {
                var items = tag.getList("Items");
                if (data.containsKey("locked") || data.containsKey("loot_ungenerated")) {
                    status.put("inventory_status", "protected");
                } else if (!tag.contains("Items")) {
                    data.remove("items");
                    status.put("inventory_status", "missing");
                } else {
                    int slotCount = data.get("slots") instanceof Map<?, ?> slots ? slots.size() : 0;
                    if (items.isEmpty() || items.get().size() != slotCount) return status;
                    status.put("inventory_status", slotCount == 0 ? "empty" : "present");
                }
                if (stacks != null && !"protected".equals(status.get("inventory_status"))) {
                    for (int i = 0; i < container.getContainerSize(); i++) stacks.add(container.getItem(i));
                }
            }
            status.put("status", "read");
            status.putAll(data);
        } catch (RuntimeException invalid) {
            // 单个损坏的方块实体保留 invalid 状态，不影响同次扫描的其余方块。
        }
        return status;
    }

    private static Map<String, Object> describeBlockEntity(BlockEntity be, HolderLookup.Provider registries,
                                                           boolean allowCommandText, boolean schematic) {
        var data = new LinkedHashMap<String, Object>();
        var typeKey = BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(be.getType());
        if (typeKey != null) {
            data.put("type", typeKey.toString());
        }

        // 已有专用库存工具的容器方块实体（箱子、木桶、潜影盒）：不直接倾倒物品，也不绕过开箱阻挡/上锁/未生成战利品检查。
        if (!schematic && isDedicatedContainerBlockEntity(be)) {
            if (be instanceof BaseContainerBlockEntity container) {
                if (container.getCustomName() != null) {
                    data.put("custom_name", container.getCustomName().getString());
                }
                if (container.isLocked()) data.put("locked", true);
            }
            if (be instanceof RandomizableContainerBlockEntity rand && rand.getLootTable() != null) {
                data.put("loot_ungenerated", true);
            }
            data.put("use_dedicated_tool", DEDICATED_CONTAINER_HINT);
            return data;
        }

        if (be instanceof SignBlockEntity sign) {
            data.put("is_waxed", sign.isWaxed());
            Map<String, Object> front = describeSignSide(sign.getText(SignTextSlot.FRONT));
            if (front != null) data.put("front_text", front);
            Map<String, Object> back = describeSignSide(sign.getText(SignTextSlot.BACK));
            if (back != null) data.put("back_text", back);
            return data;
        }

        if (be instanceof LecternBlockEntity lectern) {
            data.put("has_book", lectern.hasBook());
            if (lectern.hasBook()) {
                data.put("page", lectern.getPage() + 1);
                data.put("book", describeBookStack(lectern.getBook(), lectern.getPage()));
            }
            return data;
        }

        if (be instanceof ComparatorBlockEntity comparator) {
            data.put("output_signal", comparator.getOutputSignal());
            return data;
        }

        if (be instanceof BeehiveBlockEntity hive) {
            data.put("bee_count", hive.getOccupantCount());
            data.put("is_full", hive.isFull());
            data.put("is_sedated", hive.isSedated());
            return data;
        }

        if (be instanceof JukeboxBlockEntity jukebox) {
            ItemStack record = jukebox.getTheItem();
            if (!record.isEmpty()) {
                data.put("record", KikoEntities.Logic.summarizeItemStack(record));
            }
            data.put("is_playing", jukebox.getSongPlayer().isPlaying());
            return data;
        }

        if (be instanceof CampfireBlockEntity campfire) {
            var cooking = new ArrayList<Map<String, Object>>();
            for (ItemStack stack : campfire.getItems()) {
                if (!stack.isEmpty()) cooking.add(KikoEntities.Logic.summarizeItemStack(stack));
            }
            data.put("cooking_items", cooking);
            return data;
        }

        if (be instanceof DecoratedPotBlockEntity pot) {
            var dec = pot.getDecorations();
            var sherds = new LinkedHashMap<String, String>();
            dec.back().ifPresent(t -> sherds.put("back", BuiltInRegistries.ITEM.getKey(t.item().value()).toString()));
            dec.left().ifPresent(t -> sherds.put("left", BuiltInRegistries.ITEM.getKey(t.item().value()).toString()));
            dec.right().ifPresent(t -> sherds.put("right", BuiltInRegistries.ITEM.getKey(t.item().value()).toString()));
            dec.front().ifPresent(t -> sherds.put("front", BuiltInRegistries.ITEM.getKey(t.item().value()).toString()));
            if (!sherds.isEmpty()) data.put("sherds", sherds);
            if (pot.getLootTable() != null) {
                data.put("loot_ungenerated", true);
            } else if (!pot.getTheItem().isEmpty()) {
                data.put("item", KikoEntities.Logic.summarizeItemStack(pot.getTheItem()));
            }
            return data;
        }

        if (be instanceof ChiseledBookShelfBlockEntity shelf) {
            if (shelf.getLastInteractedSlot() >= 0) {
                data.put("last_interacted_slot", shelf.getLastInteractedSlot());
            }
            var books = new LinkedHashMap<String, Object>();
            for (int i = 0; i < shelf.getContainerSize(); i++) {
                ItemStack book = shelf.getItem(i);
                if (!book.isEmpty()) {
                    books.put("slot_" + i, describeBookStack(book, 0));
                }
            }
            data.put("books", books);
            return data;
        }

        if (be instanceof BannerBlockEntity banner) {
            data.put("base_color", banner.getBaseColor().getName());
            var patterns = new ArrayList<Map<String, Object>>();
            for (var layer : banner.getPatterns().layers()) {
                patterns.add(Map.of(
                    "pattern", layer.pattern().getRegisteredName(),
                    "color", layer.color().getName()));
            }
            if (!patterns.isEmpty()) data.put("patterns", patterns);
            return data;
        }

        if (be instanceof CommandBlockEntity cmd) {
            data.put("auto", cmd.isAutomatic());
            data.put("powered", cmd.isPowered());
            data.put("success_count", cmd.getCommandBlock().getSuccessCount());
            if (allowCommandText) {
                data.put("command", cmd.getCommandBlock().getCommand());
            } else {
                data.put("command_redacted", true);
            }
            return data;
        }

        // 世界中的漏斗、熔炉等，以及图纸中保存的所有普通容器（含箱子、木桶和潜影盒）。
        if (be instanceof BaseContainerBlockEntity container) {
            if (container.getCustomName() != null) {
                data.put("custom_name", container.getCustomName().getString());
            }
            if (be instanceof RandomizableContainerBlockEntity rand && rand.getLootTable() != null) {
                data.put("loot_ungenerated", true);
                return data;
            }
            if (container.isLocked()) {
                data.put("locked", true);
                return data;
            }
            if (be instanceof CrafterBlockEntity crafter) {
                var disabled = new ArrayList<Integer>();
                for (int i = 0; i < 9; i++) {
                    if (crafter.isSlotDisabled(i)) disabled.add(i);
                }
                if (!disabled.isEmpty()) data.put("disabled_slots", disabled);
            }
            if (be instanceof AbstractFurnaceBlockEntity || be instanceof BrewingStandBlockEntity) {
                CompoundTag tag = be.saveWithoutMetadata(registries);
                copyNumericField(tag, data, "lit_time_remaining");
                copyNumericField(tag, data, "cooking_time_spent");
                copyNumericField(tag, data, "cooking_total_time");
                copyNumericField(tag, data, "BrewTime");
                copyNumericField(tag, data, "Fuel");
            }
            addContainerSlots(data, container);
            return data;
        }

        // 其他原版或模组方块实体的通用脱敏 NBT 兜底（刷怪笼、信标、试炼刷怪笼、宝库等）
        CompoundTag raw = be.saveWithoutMetadata(registries);
        Map<String, Object> sanitized = Logic.sanitizeGenericNbt(raw, MAX_GENERIC_NBT_CHARS);
        if (!sanitized.isEmpty()) {
            data.put("nbt", sanitized);
        }
        return data;
    }

    private static Map<String, Object> describeSignSide(SignText text) {
        if (text == null) return null;
        List<Component> messages = text.getMessages(false);
        var lines = new ArrayList<String>(messages.size());
        boolean anyText = false;
        for (Component msg : messages) {
            String s = msg.getString();
            if (!s.isBlank()) anyText = true;
            lines.add(s);
        }
        if (!anyText && !text.hasGlowingText()) return null;
        var side = new LinkedHashMap<String, Object>();
        side.put("lines", lines);
        side.put("color", text.getColor().getName());
        if (text.hasGlowingText()) side.put("glowing", true);
        return side;
    }

    private static Map<String, Object> describeBookStack(ItemStack stack, int currentPageZeroBased) {
        var row = new LinkedHashMap<>(KikoEntities.Logic.summarizeItemStack(stack));
        var written = stack.get(DataComponents.WRITTEN_BOOK_CONTENT);
        if (written != null) {
            row.put("title", written.title().raw());
            row.put("author", written.author());
            var pages = written.getPages(false);
            row.put("page_count", pages.size());
            if (currentPageZeroBased >= 0 && currentPageZeroBased < pages.size()) {
                row.put("current_page_text", clip(pages.get(currentPageZeroBased).getString(), MAX_BOOK_PAGE_PREVIEW_CHARS));
            }
            return row;
        }
        var writable = stack.get(DataComponents.WRITABLE_BOOK_CONTENT);
        if (writable != null) {
            var pages = writable.getPages(false).toList();
            row.put("page_count", pages.size());
            if (currentPageZeroBased >= 0 && currentPageZeroBased < pages.size()) {
                row.put("current_page_text", clip(pages.get(currentPageZeroBased), MAX_BOOK_PAGE_PREVIEW_CHARS));
            }
        }
        return row;
    }

    private static void addContainerSlots(Map<String, Object> data, Container container) {
        var slots = new LinkedHashMap<String, Object>();
        for (int i = 0; i < container.getContainerSize(); i++) {
            ItemStack stack = container.getItem(i);
            if (!stack.isEmpty()) {
                slots.put("slot_" + i, KikoEntities.Logic.summarizeItemStack(stack));
            }
        }
        data.put("container_slots", container.getContainerSize());
        if (!slots.isEmpty()) {
            data.put("slots", slots);
        }
        data.putAll(KikoWorld.Containers.summarize(container));
    }

    private static void copyNumericField(CompoundTag tag, Map<String, Object> target, String key) {
        Tag value = tag.get(key);
        if (value instanceof NumericTag num) {
            long lv = num.longValue();
            if (lv != 0L) target.put(key, num.box());
        }
    }

    private static String clip(String text, int maxChars) {
        if (text == null || text.length() <= maxChars) return text == null ? "" : text;
        return text.substring(0, maxChars) + "…";
    }

    public static final class Logic {
        private static final int MAX_NBT_DEPTH = 5;
        private static final int MAX_NBT_LIST_ITEMS = 16;

        private Logic() {}

        public static String validateRegion(int minX, int minY, int minZ, int maxX, int maxY, int maxZ,
                                     boolean onlyBlockEntities) {
            long sizeX = (long) maxX - minX + 1;
            long sizeY = (long) maxY - minY + 1;
            long sizeZ = (long) maxZ - minZ + 1;
            if (onlyBlockEntities) {
                if (sizeX > MAX_BE_REGION_SPAN || sizeY > MAX_BE_REGION_SPAN || sizeZ > MAX_BE_REGION_SPAN) {
                    return "方块实体区域扫描过大，单轴跨度最多 " + MAX_BE_REGION_SPAN + " 格。";
                }
                return null;
            }
            if (sizeX > MAX_BLOCK_SCAN_VOLUME || sizeY > MAX_BLOCK_SCAN_VOLUME || sizeZ > MAX_BLOCK_SCAN_VOLUME
                || sizeX * sizeY > MAX_BLOCK_SCAN_VOLUME / sizeZ) {
                return "全方块状态扫描范围过大，单次最多扫描 " + MAX_BLOCK_SCAN_VOLUME
                    + " 个方块；若只需读告示牌/熔炉等方块实体，请把 only_block_entities 设为 true。";
            }
            return null;
        }

        public static Map<String, Object> extractBlockStateProperties(BlockState state) {
            var props = new TreeMap<String, Object>();
            state.getValues().forEach(pv -> {
                Object raw = pv.value();
                if (raw instanceof Boolean || raw instanceof Integer) {
                    props.put(pv.property().getName(), raw);
                } else {
                    props.put(pv.property().getName(), pv.valueName());
                }
            });
            return props;
        }

        public static Map<String, Object> packBlocks(List<Map<String, Object>> records, int limit, int maxChars) {
            var blockCounts = new TreeMap<String, Integer>();
            for (Map<String, Object> rec : records) {
                blockCounts.merge(String.valueOf(rec.get("block")), 1, Integer::sum);
            }

            return packBlocks(records, blockCounts, records.size(), limit, maxChars);
        }

        static Map<String, Object> packBlocks(List<Map<String, Object>> records, Map<String, Integer> blockCounts,
                                              int total, int limit, int maxChars) {
            var included = new ArrayList<Map<String, Object>>();
            int approxChars = 180 + OpenAi.JSON.toJson(blockCounts).length();
            boolean truncated = false;

            for (Map<String, Object> rec : records) {
                if (included.size() >= limit) {
                    truncated = true;
                    break;
                }
                int rowChars = OpenAi.JSON.toJson(rec).length() + 2;
                if (!included.isEmpty() && approxChars + rowChars > maxChars) {
                    truncated = true;
                    break;
                }
                included.add(rec);
                approxChars += rowChars;
            }

            var out = new LinkedHashMap<String, Object>();
            out.put("total_matched", total);
            out.put("returned", included.size());
            if (truncated || total > included.size()) out.put("truncated", true);
            out.put("block_counts", blockCounts);
            out.put("blocks", included);
            return out;
        }

        public static Map<String, Object> sanitizeGenericNbt(CompoundTag tag, int maxChars) {
            if (tag == null || tag.keySet().isEmpty()) return Map.of();
            boolean hasLoot = tag.contains("LootTable");
            boolean hasLock = tag.contains("Lock") || tag.contains("lock");
            var out = new LinkedHashMap<String, Object>();
            if (hasLoot) out.put("loot_ungenerated", true);
            if (hasLock) out.put("locked", true);

            int chars = 32;
            var keys = new ArrayList<>(tag.keySet());
            keys.sort(String::compareTo);
            for (String key : keys) {
                if (key.equals("id") || key.equals("x") || key.equals("y") || key.equals("z")
                    || key.equals("LootTable") || key.equals("LootTableSeed")
                    || key.equals("Lock") || key.equals("lock")) {
                    continue;
                }
                if ((hasLoot || hasLock) && (key.equals("Items") || key.equals("item") || key.equals("RecordItem"))) {
                    continue;
                }
                Tag value = tag.get(key);
                if (value == null) continue;
                Object converted = tagToJson(value, 0);
                int entryChars = key.length() + OpenAi.JSON.toJson(converted).length() + 6;
                if (!out.isEmpty() && chars + entryChars > maxChars) {
                    out.put("_nbt_truncated", true);
                    break;
                }
                out.put(key, converted);
                chars += entryChars;
            }
            return out;
        }

        private static Object tagToJson(Tag tag, int depth) {
            if (tag instanceof NumericTag num) return num.box();
            if (tag instanceof StringTag str) return clip(str.value(), 240);
            if (depth >= MAX_NBT_DEPTH) return "<nested>";
            if (tag instanceof CompoundTag compound) {
                var map = new LinkedHashMap<String, Object>();
                var keys = new ArrayList<>(compound.keySet());
                keys.sort(String::compareTo);
                int count = 0;
                for (String k : keys) {
                    if (k.equals("LootTable") || k.equals("LootTableSeed") || k.equals("Lock") || k.equals("lock")) {
                        continue;
                    }
                    if (count++ >= MAX_NBT_LIST_ITEMS) {
                        map.put("_more_keys", keys.size() - MAX_NBT_LIST_ITEMS);
                        break;
                    }
                    Tag child = compound.get(k);
                    if (child != null) map.put(k, tagToJson(child, depth + 1));
                }
                return map;
            }
            if (tag instanceof ListTag list) {
                var out = new ArrayList<Object>();
                int n = Math.min(list.size(), MAX_NBT_LIST_ITEMS);
                for (int i = 0; i < n; i++) {
                    out.add(tagToJson(list.get(i), depth + 1));
                }
                if (list.size() > MAX_NBT_LIST_ITEMS) {
                    out.add("...(" + (list.size() - MAX_NBT_LIST_ITEMS) + " more)");
                }
                return out;
            }
            if (tag instanceof ByteArrayTag arr) return "<byte[" + arr.size() + "]>";
            if (tag instanceof IntArrayTag arr) return "<int[" + arr.size() + "]>";
            if (tag instanceof LongArrayTag arr) return "<long[" + arr.size() + "]>";
            return tag.toString();
        }
    }
}
