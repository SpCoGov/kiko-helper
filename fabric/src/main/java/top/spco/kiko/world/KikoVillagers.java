package top.spco.kiko.world;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.npc.villager.AbstractVillager;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.npc.villager.VillagerData;
import net.minecraft.world.entity.npc.wanderingtrader.WanderingTrader;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.alchemy.Potion;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.trading.MerchantOffer;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import top.spco.kiko.KikoPlayer;
import top.spco.kiko.ai.OpenAi;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * 村民与流浪商人检索、多刻原版交易、Visible Traders 未来等级预览及交易刷新统一门面。
 * <p>具体职责拆分至 {@link KikoVillagerPreview}、{@link KikoVillagerMatcher}、
 * {@link KikoVillagerValidator}、{@link KikoVillagerTradeSession} 与 {@link KikoVillagerCycleSession}。
 */
public final class KikoVillagers {
    public static final double INTERACT_RADIUS = 4.0;
    public static final double ACTIVE_HOLD_RADIUS = 4.75;
    public static final int MAX_BOX_AXIS = 256;
    public static final double MAX_RADIUS = 128.0;
    public static final int MAX_SEARCH_LIMIT = 150;
    public static final int MAX_TRADE_TIMES = 64;
    public static final int MAX_EXPRESSIONS = 8;
    public static final int MAX_CYCLE_ATTEMPTS = 500;
    public static final int MAX_RESPONSE_CHARS = 22_000;

    private static final long CYCLE_TICK_BUDGET_NANOS = 12_000_000L;
    private static final Map<KikoPlayer, ActiveSession> ACTIVE_SESSIONS = new LinkedHashMap<>();

    private KikoVillagers() {}

    /** 附魔等级约束（0 代表不限对应下界或上界）。 */
    public record EnchantConstraint(Identifier id, int minLevel, int maxLevel) {}

    /** 村民交易筛选表达式（支持买入产物或卖出原料两种方向）。 */
    public record TradeExpression(
        String direction,
        Identifier item,
        int minCount,
        int maxCount,
        Identifier paymentItem,
        int minPrice,
        int maxPrice,
        boolean useBasePrice,
        int maxTier,
        List<EnchantConstraint> enchantments,
        Identifier potion,
        Identifier stewEffect
    ) {}

    /** 单条村民交易快照（已解锁槽位序号为 {@code 0..N-1}，未解锁未来等级预览为 {@code -1}）。 */
    public record OfferSnapshot(
        int offerIndex,
        int tier,
        boolean unlocked,
        ItemStack baseCostA,
        ItemStack effectiveCostA,
        ItemStack costB,
        ItemStack result,
        int uses,
        int maxUses,
        boolean outOfStock,
        int xp
    ) {}

    /** 村民职业交易池可达性校验结果。 */
    public record ValidationResult(boolean possible, String reason, int minPossiblePrice, int maxPossiblePrice, List<Integer> matchingTiers) {
        public static ValidationResult ok(int minPrice, int maxPrice, List<Integer> tiers) {
            return new ValidationResult(true, null, minPrice, maxPrice, List.copyOf(tiers));
        }

        public static ValidationResult fail(String reason) {
            return new ValidationResult(false, reason, 0, 0, List.of());
        }
    }

    /** 交易表达式解析结果。 */
    public record ParsedExpression(TradeExpression expr, String error) {}

    record CandidateCheck(boolean itemMatched, boolean attributesAndPriceMatched,
                          int minPrice, int maxPrice, String failureReason) {}

    sealed interface ActiveSession permits KikoVillagerTradeSession, KikoVillagerCycleSession {
        KikoPlayer actor();
        CompletableFuture<Map<String, Object>> future();
        boolean tick(long deadline);
        void cleanup(String cancelReason);
    }

    /** 交易快照匹配逻辑门面（继承自 {@link KikoVillagerMatcher}）。 */
    public static final class Logic extends KikoVillagerMatcher {
        private Logic() {}
    }

    // ======================== 生命周期与服务端每刻调度 ========================

    public static void tick(MinecraftServer server) {
        if (ACTIVE_SESSIONS.isEmpty()) return;
        long deadline = System.nanoTime() + CYCLE_TICK_BUDGET_NANOS;
        var entries = new ArrayList<>(ACTIVE_SESSIONS.entrySet());
        for (var entry : entries) {
            KikoPlayer actor = entry.getKey();
            ActiveSession session = entry.getValue();
            if (ACTIVE_SESSIONS.get(actor) != session) continue;
            if (session.future().isDone()) {
                session.cleanup(null);
                ACTIVE_SESSIONS.remove(actor, session);
                continue;
            }
            boolean finished;
            try {
                if (session instanceof KikoVillagerCycleSession && System.nanoTime() >= deadline) continue;
                finished = session.tick(deadline);
            } catch (RuntimeException failure) {
                session.cleanup(null);
                ACTIVE_SESSIONS.remove(actor, session);
                session.future().complete(Map.of("error", "村民交互执行异常：" + failure.getMessage()));
                continue;
            }
            if (finished) {
                session.cleanup(null);
                ACTIVE_SESSIONS.remove(actor, session);
            } else if (session instanceof KikoVillagerCycleSession && ACTIVE_SESSIONS.remove(actor, session)) {
                // 将本刻已分配过刷新时间预算的会话移至队尾，公平轮转多个并发刷新请求
                ACTIVE_SESSIONS.put(actor, session);
            }
        }
    }

    static boolean active(KikoPlayer actor) {
        return ACTIVE_SESSIONS.containsKey(actor);
    }

    public static boolean cancel(KikoPlayer actor) {
        if (actor == null) return false;
        ActiveSession existing = ACTIVE_SESSIONS.remove(actor);
        if (existing == null) return false;
        existing.cleanup("交易或刷新已被取消。");
        existing.future().cancel(false);
        return true;
    }

    public static void close() {
        for (ActiveSession session : new ArrayList<>(ACTIVE_SESSIONS.values())) {
            try {
                session.cleanup("服务端正在关闭。");
                session.future().cancel(false);
            } catch (RuntimeException ignored) {
            }
        }
        ACTIVE_SESSIONS.clear();
    }

    // ======================== 预览、匹配与可达性校验委托方法 ========================

    public static boolean hasTradeableProfession(Villager villager) {
        return KikoVillagerPreview.hasTradeableProfession(villager);
    }

    public static boolean isUntraded(Villager villager) {
        return KikoVillagerPreview.isUntraded(villager);
    }

    public static boolean hasValidJobSite(ServerLevel level, Villager villager) {
        return KikoVillagerPreview.hasValidJobSite(level, villager);
    }

    public static boolean canCycle(ServerLevel level, Villager villager) {
        return KikoVillagerPreview.canCycle(level, villager);
    }

    public static void ensurePreviewOffers(ServerLevel level, Villager villager) {
        KikoVillagerPreview.ensurePreviewOffers(level, villager);
    }

    public static void rerollAllOffers(ServerLevel level, Villager villager) {
        KikoVillagerPreview.rerollAllOffers(level, villager);
    }

    public static ItemStack computeEffectiveCostA(AbstractVillager merchant, Player viewer, MerchantOffer offer) {
        return KikoVillagerPreview.computeEffectiveCostA(merchant, viewer, offer);
    }

    public static int computeSpecialPriceDiff(Villager villager, Player viewer, MerchantOffer offer) {
        return KikoVillagerPreview.computeSpecialPriceDiff(villager, viewer, offer);
    }

    public static List<OfferSnapshot> snapshotAllOffers(ServerLevel level, AbstractVillager merchant,
                                                        Player viewer, boolean includeLocked) {
        return KikoVillagerPreview.snapshotAllOffers(level, merchant, viewer, includeLocked);
    }

    public static Map<String, Object> formatOfferSnapshot(OfferSnapshot snap) {
        return KikoVillagerPreview.formatOfferSnapshot(snap);
    }

    public static ParsedExpression parseExpression(JsonObject obj, String direction, boolean allowItemlessEnchantSearch) {
        return KikoVillagerMatcher.parseExpression(obj, direction, allowItemlessEnchantSearch);
    }

    public static Identifier normalizeId(String raw) {
        return KikoVillagerMatcher.normalizeId(raw);
    }

    public static ValidationResult validateExpressionForVillager(ServerLevel level, Villager villager,
                                                                 Player viewer, TradeExpression expr) {
        return KikoVillagerValidator.validateExpressionForVillager(level, villager, viewer, expr);
    }

    static CandidateCheck evaluateTradeJson(JsonObject json,
                                            TradeExpression expr,
                                            HolderLookup.RegistryLookup<Enchantment> enchantRegistry,
                                            HolderLookup.RegistryLookup<Potion> potionRegistry,
                                            int playerReputation,
                                            Integer heroAmplifier) {
        return KikoVillagerValidator.evaluateTradeJson(json, expr, enchantRegistry, potionRegistry, playerReputation, heroAmplifier);
    }

    // ======================== 1. 搜索村民与交易项 ========================

    public static Map<String, Object> searchVillagers(CommandSourceStack source, KikoPlayer actor, JsonObject args) {
        MinecraftServer server = source.getServer();
        String areaMode = KikoWorldJson.stringArg(args, "area_mode");
        if (!"box".equals(areaMode) && !"radius".equals(areaMode)) {
            return Map.of("error", "area_mode 必须为 box（矩形区域）或 radius（球形半径）。");
        }

        String rawDimension = KikoWorldJson.stringArg(args, "dimension");
        if (rawDimension == null) return Map.of("error", "dimension 参数必须为字符串。");
        ServerLevel level = actor != null && rawDimension.isEmpty() ? actor.level() : source.getLevel();
        if (!rawDimension.isEmpty()) {
            Identifier dimId = normalizeId(rawDimension);
            level = dimId == null ? null : server.getLevel(ResourceKey.create(Registries.DIMENSION, dimId));
            if (level == null) return Map.of("error", "找不到已加载的维度：" + rawDimension);
        }

        String rawProfession = KikoWorldJson.stringArg(args, "profession");
        Identifier professionFilter = null;
        if (rawProfession != null && !rawProfession.isEmpty()) {
            professionFilter = normalizeId(rawProfession);
            if (professionFilter == null || !BuiltInRegistries.VILLAGER_PROFESSION.containsKey(professionFilter)) {
                return Map.of("error", "未知村民职业 ID：" + rawProfession);
            }
        }

        boolean includeWandering = KikoWorldJson.boolArg(args, "include_wandering_traders", false);
        boolean includeLocked = KikoWorldJson.boolArg(args, "include_locked", true);
        boolean excludeOutOfStock = KikoWorldJson.boolArg(args, "exclude_out_of_stock", false);
        Integer limitVal = KikoWorldJson.intArg(args, "limit");
        int limit = limitVal == null ? 50 : Mth.clamp(limitVal, 1, MAX_SEARCH_LIMIT);

        String tradeFilter = KikoWorldJson.stringArg(args, "trade_filter");
        if (tradeFilter == null || tradeFilter.isEmpty()) tradeFilter = "none";
        if (!"none".equals(tradeFilter) && !"buy".equals(tradeFilter) && !"sell".equals(tradeFilter)) {
            return Map.of("error", "trade_filter 必须为 none（列出全部村民）、buy（筛选麦泽向村民买入的商品）或 sell（筛选麦泽向村民卖出的商品）。");
        }

        TradeExpression filterExpr = null;
        if (!"none".equals(tradeFilter)) {
            var parsedExpr = parseExpression(args, tradeFilter, true);
            if (parsedExpr.error() != null) return Map.of("error", parsedExpr.error());
            filterExpr = parsedExpr.expr();
        }

        AABB searchBox;
        Vec3 refCenter;
        double radiusSqr = Double.POSITIVE_INFINITY;

        if ("box".equals(areaMode)) {
            Integer x1 = KikoWorldJson.intArg(args, "x1"), y1 = KikoWorldJson.intArg(args, "y1"), z1 = KikoWorldJson.intArg(args, "z1");
            Integer x2 = KikoWorldJson.intArg(args, "x2"), y2 = KikoWorldJson.intArg(args, "y2"), z2 = KikoWorldJson.intArg(args, "z2");
            if (x1 == null || y1 == null || z1 == null || x2 == null || y2 == null || z2 == null) {
                return Map.of("error", "area_mode 为 box 时必须提供整数坐标 x1、y1、z1、x2、y2、z2。");
            }
            int minX = Math.min(x1, x2), maxX = Math.max(x1, x2);
            int minY = Math.min(y1, y2), maxY = Math.max(y1, y2);
            int minZ = Math.min(z1, z2), maxZ = Math.max(z1, z2);
            if ((long) maxX - minX + 1 > MAX_BOX_AXIS
                || (long) maxY - minY + 1 > MAX_BOX_AXIS
                || (long) maxZ - minZ + 1 > MAX_BOX_AXIS) {
                return Map.of("error", "box 单轴跨度不能超过 " + MAX_BOX_AXIS + " 格。");
            }
            searchBox = new AABB(minX, minY, minZ, maxX + 1.0, maxY + 1.0, maxZ + 1.0);
            refCenter = actor != null && actor.level() == level
                ? actor.position()
                : new Vec3((minX + maxX + 1.0) * 0.5, (minY + maxY + 1.0) * 0.5, (minZ + maxZ + 1.0) * 0.5);
        } else {
            String centerMode = KikoWorldJson.stringArg(args, "center");
            if (centerMode == null || centerMode.isEmpty()) centerMode = "kiko";
            Double radiusVal = KikoWorldJson.doubleArg(args, "radius");
            if (radiusVal == null || radiusVal < 1.0 || radiusVal > MAX_RADIUS) {
                return Map.of("error", "radius 必须在 1 到 " + (int) MAX_RADIUS + " 格之间。");
            }
            switch (centerMode) {
                case "kiko" -> {
                    if (actor == null) return Map.of("error", "麦泽尚未就位。");
                    if (!rawDimension.isEmpty() && level != actor.level()) {
                        return Map.of("error", "麦泽当前不在维度 " + rawDimension + "，请改用 center=\"coords\" 指定中心坐标。");
                    }
                    level = actor.level();
                    refCenter = actor.position();
                }
                case "player" -> {
                    String playerName = KikoWorldJson.stringArg(args, "player");
                    if (playerName == null) return Map.of("error", "player 参数必须为字符串。");
                    boolean self = playerName.isEmpty() || "@s".equals(playerName);
                    ServerPlayer target = self ? source.getPlayer() : server.getPlayerList().getPlayerByName(playerName);
                    if (target == null) return Map.of("error", "找不到指定的在线玩家。");
                    if (!rawDimension.isEmpty() && level != target.level()) {
                        return Map.of("error", "目标玩家当前不在维度 " + rawDimension + "，请改用 center=\"coords\" 指定中心坐标。");
                    }
                    level = target.level();
                    refCenter = target.position();
                }
                case "coords" -> {
                    Integer cx = KikoWorldJson.intArg(args, "x1"), cy = KikoWorldJson.intArg(args, "y1"), cz = KikoWorldJson.intArg(args, "z1");
                    if (cx == null || cy == null || cz == null) {
                        return Map.of("error", "center 为 coords 时请在 x1、y1、z1 填写中心整数坐标。");
                    }
                    refCenter = new Vec3(cx + 0.5, cy + 0.5, cz + 0.5);
                }
                default -> {
                    return Map.of("error", "center 必须为 kiko、player 或 coords。");
                }
            }
            double r = radiusVal;
            radiusSqr = r * r;
            searchBox = new AABB(
                refCenter.x - r, refCenter.y - r, refCenter.z - r,
                refCenter.x + r, refCenter.y + r, refCenter.z + r);
        }

        final ServerLevel scanLevel = level;
        final Vec3 sortAnchor = refCenter;
        final double maxDistSqr = radiusSqr;
        final Identifier profFilterFinal = professionFilter;

        List<AbstractVillager> found = scanLevel.getEntitiesOfClass(AbstractVillager.class, searchBox, entity -> {
            if (entity.isRemoved() || !entity.isAlive()) return false;
            if (entity.position().distanceToSqr(sortAnchor) > maxDistSqr) return false;
            if (entity instanceof WanderingTrader) {
                return includeWandering && profFilterFinal == null;
            }
            if (entity instanceof Villager v) {
                if (profFilterFinal != null) {
                    String profName = v.getVillagerData().profession().getRegisteredName();
                    return profFilterFinal.toString().equals(profName);
                }
                return true;
            }
            return false;
        });

        found.sort(Comparator.comparingDouble(e -> e.position().distanceToSqr(sortAnchor)));

        String dimName = scanLevel.dimension().identifier().toString();
        if (filterExpr == null) {
            var profCounts = new TreeMap<String, Integer>();
            var rows = new ArrayList<Map<String, Object>>();
            int approxChars = 200;
            boolean truncated = false;

            for (AbstractVillager merchant : found) {
                String profKey = merchant instanceof Villager v
                    ? v.getVillagerData().profession().getRegisteredName()
                    : "minecraft:wandering_trader";
                profCounts.merge(profKey, 1, Integer::sum);
                if (rows.size() >= limit) {
                    truncated = true;
                    continue;
                }
                var row = describeMerchantSummary(scanLevel, merchant, actor, sortAnchor, includeLocked, excludeOutOfStock);
                int rowChars = OpenAi.JSON.toJson(row).length() + 2;
                if (!rows.isEmpty() && approxChars + rowChars > MAX_RESPONSE_CHARS) {
                    truncated = true;
                    continue;
                }
                rows.add(row);
                approxChars += rowChars;
            }

            var out = new LinkedHashMap<String, Object>();
            out.put("dimension", dimName);
            out.put("total_villagers", found.size());
            out.put("returned", rows.size());
            if (truncated) out.put("truncated", true);
            out.put("profession_counts", profCounts);
            out.put("villagers", rows);
            return out;
        }

        // 按交易表达式筛选交易项并附带所属村民与位置信息
        record MatchedRow(OfferSnapshot snap, AbstractVillager merchant, double distance, int sortPrice) {}
        var matches = new ArrayList<MatchedRow>();

        for (AbstractVillager merchant : found) {
            if (merchant.isBaby()) continue;
            List<OfferSnapshot> snaps = snapshotAllOffers(scanLevel, merchant, actor, includeLocked);
            double dist = merchant.position().distanceTo(sortAnchor);
            for (OfferSnapshot snap : snaps) {
                if (excludeOutOfStock && snap.outOfStock()) continue;
                if (Logic.matchesOffer(snap, filterExpr)) {
                    int sortPrice = "buy".equals(filterExpr.direction())
                        ? snap.effectiveCostA().getCount()
                        : KikoVillagerPreview.matchingSellCostCount(snap, filterExpr.item());
                    matches.add(new MatchedRow(snap, merchant, dist, sortPrice));
                }
            }
        }

        matches.sort(Comparator
            .comparing((MatchedRow m) -> !m.snap().unlocked())
            .thenComparing(m -> m.snap().outOfStock())
            .thenComparingInt(MatchedRow::sortPrice)
            .thenComparingDouble(MatchedRow::distance));

        var outOffers = new ArrayList<Map<String, Object>>();
        int approxChars = 220;
        boolean truncated = false;
        for (MatchedRow m : matches) {
            if (outOffers.size() >= limit) {
                truncated = true;
                break;
            }
            var item = new LinkedHashMap<String, Object>();
            item.putAll(formatOfferSnapshot(m.snap()));
            item.put("price_summary", KikoVillagerPreview.summarizePrice(m.snap()));
            item.put("villager_uuid", m.merchant().getStringUUID());
            if (m.merchant() instanceof Villager v) {
                item.put("profession", v.getVillagerData().profession().getRegisteredName());
                item.put("villager_type", v.getVillagerData().type().getRegisteredName());
                item.put("villager_level", v.getVillagerData().level());
                item.put("villager_xp", v.getVillagerXp());
                item.put("can_cycle", canCycle(scanLevel, v));
            } else {
                item.put("profession", "minecraft:wandering_trader");
            }
            if (m.merchant().hasCustomName() && m.merchant().getCustomName() != null) {
                item.put("custom_name", m.merchant().getCustomName().getString());
            }
            item.put("is_trading", m.merchant().isTrading());
            item.put("dimension", dimName);
            item.put("position", List.of(round2(m.merchant().getX()), round2(m.merchant().getY()), round2(m.merchant().getZ())));
            item.put("distance", round2(m.distance()));

            int itemChars = OpenAi.JSON.toJson(item).length() + 2;
            if (!outOffers.isEmpty() && approxChars + itemChars > MAX_RESPONSE_CHARS) {
                truncated = true;
                break;
            }
            outOffers.add(item);
            approxChars += itemChars;
        }

        var out = new LinkedHashMap<String, Object>();
        out.put("dimension", dimName);
        out.put("scanned_villagers", found.size());
        out.put("total_matched_offers", matches.size());
        out.put("returned", outOffers.size());
        if (truncated) out.put("truncated", true);
        out.put("matched_offers", outOffers);
        return out;
    }

    private static Map<String, Object> describeMerchantSummary(ServerLevel level, AbstractVillager merchant,
                                                               Player viewer, Vec3 anchor,
                                                               boolean includeLocked, boolean excludeOutOfStock) {
        var row = new LinkedHashMap<String, Object>();
        row.put("uuid", merchant.getStringUUID());
        if (merchant instanceof Villager v) {
            VillagerData data = v.getVillagerData();
            row.put("profession", data.profession().getRegisteredName());
            row.put("villager_type", data.type().getRegisteredName());
            row.put("level", data.level());
            row.put("xp", v.getVillagerXp());
            row.put("can_cycle", canCycle(level, v));
        } else {
            row.put("profession", "minecraft:wandering_trader");
            if (merchant instanceof WanderingTrader wt) {
                row.put("despawn_delay", wt.getDespawnDelay());
            }
        }
        if (merchant.hasCustomName() && merchant.getCustomName() != null) {
            row.put("custom_name", merchant.getCustomName().getString());
        }
        if (merchant.isBaby()) row.put("is_baby", true);
        row.put("is_trading", merchant.isTrading());
        row.put("position", List.of(round2(merchant.getX()), round2(merchant.getY()), round2(merchant.getZ())));
        row.put("distance", round2(merchant.position().distanceTo(anchor)));

        if (!merchant.isBaby()) {
            List<OfferSnapshot> snaps = snapshotAllOffers(level, merchant, viewer, includeLocked);
            var offerRows = new ArrayList<Map<String, Object>>(snaps.size());
            for (OfferSnapshot s : snaps) {
                if (excludeOutOfStock && s.outOfStock()) continue;
                offerRows.add(formatOfferSnapshot(s));
            }
            row.put("offers", offerRows);
        }
        return row;
    }

    // ======================== 2. 与村民/流浪商人交易 ========================

    public static Object tradeWithVillager(CommandSourceStack source, KikoPlayer actor, JsonObject args) {
        MinecraftServer server = source.getServer();
        var requester = source.getPlayer();
        if (requester != null && server.getPlayerList().getPlayer(requester.getUUID()) == null) {
            return Map.of("error", "提问者已离线。");
        }
        if (actor == null || actor.isDeadOrDying() || actor.isRemoved()) {
            return Map.of("error", "麦泽尚未就位。");
        }

        UUID uuid = parseUuid(KikoWorldJson.stringArg(args, "uuid"));
        if (uuid == null) {
            return Map.of("error", "请提供有效的村民或流浪商人实体 UUID（可先用 search_villagers 查询）。");
        }
        Integer offerIndexVal = KikoWorldJson.intArg(args, "offer_index");
        if (offerIndexVal == null || offerIndexVal < -1) {
            return Map.of("error", "offer_index 必须为 -1（自动按物品匹配）或非负整数槽位序号。");
        }
        int offerIndex = offerIndexVal;

        String rawResultItem = KikoWorldJson.stringArg(args, "result_item");
        String rawCostItem = KikoWorldJson.stringArg(args, "cost_item");
        Identifier resultItem = null;
        Identifier costItem = null;
        if (rawResultItem != null && !rawResultItem.isEmpty()) {
            resultItem = normalizeId(rawResultItem);
            if (resultItem == null || !BuiltInRegistries.ITEM.containsKey(resultItem)) {
                return Map.of("error", "未知产物物品 ID：" + rawResultItem);
            }
        }
        if (rawCostItem != null && !rawCostItem.isEmpty()) {
            costItem = normalizeId(rawCostItem);
            if (costItem == null || !BuiltInRegistries.ITEM.containsKey(costItem)) {
                return Map.of("error", "未知付出物品 ID：" + rawCostItem);
            }
        }
        if (offerIndex == -1 && resultItem == null && costItem == null) {
            return Map.of("error", "当 offer_index 为 -1 时，请至少指定 result_item 或 cost_item 以匹配交易项。");
        }

        Integer timesVal = KikoWorldJson.intArg(args, "times");
        if (timesVal == null || timesVal < 1 || timesVal > MAX_TRADE_TIMES) {
            return Map.of("error", "times 必须在 1 到 " + MAX_TRADE_TIMES + " 之间。");
        }
        boolean autoWalk = KikoWorldJson.boolArg(args, "auto_walk", true);

        Entity entity = actor.level().getEntity(uuid);
        if (!(entity instanceof AbstractVillager merchant) || entity.isRemoved() || !merchant.isAlive()) {
            return Map.of("error", "在麦泽当前维度未找到该存活的村民或流浪商人（UUID: " + uuid + "）。");
        }
        if (merchant.isBaby()) return Map.of("error", "幼年村民无法交易。");
        if (merchant.isSleeping()) return Map.of("error", "该村民正在睡觉，当前无法交易。");
        if (merchant.isTrading()) return Map.of("error", "该村民当前正处于交易状态（isTrading=true），麦泽无法与其交易。");
        if (merchant instanceof Villager v) ensurePreviewOffers(actor.level(), v);
        if (merchant.getOffers().isEmpty()) return Map.of("error", "该村民当前没有任何可用交易项（无业或傻子）。");
        if (!withinReach(actor, merchant, INTERACT_RADIUS) && !autoWalk) {
            return Map.of(
                "error", "麦泽距离该村民超过 4 格，请先靠近或开启 auto_walk。",
                "villager_position", List.of(round2(merchant.getX()), round2(merchant.getY()), round2(merchant.getZ()))
            );
        }

        cancel(actor);
        KikoBlockInteract.cancel(actor);

        var session = new KikoVillagerTradeSession(actor, merchant, offerIndex, resultItem, costItem, timesVal, autoWalk);
        return registerSession(server, actor, session);
    }

    // ======================== 3. 刷新村民交易表 ========================

    public static Object cycleVillagerTrades(CommandSourceStack source, KikoPlayer actor, JsonObject args) {
        MinecraftServer server = source.getServer();
        var requester = source.getPlayer();
        if (requester != null && server.getPlayerList().getPlayer(requester.getUUID()) == null) {
            return Map.of("error", "提问者已离线。");
        }
        if (actor == null || actor.isDeadOrDying() || actor.isRemoved()) {
            return Map.of("error", "麦泽尚未就位。");
        }

        UUID uuid = parseUuid(KikoWorldJson.stringArg(args, "uuid"));
        if (uuid == null) {
            return Map.of("error", "请提供有效的村民实体 UUID（可先用 search_villagers 查询）。");
        }

        String matchMode = KikoWorldJson.stringArg(args, "match_mode");
        if (matchMode == null || matchMode.isEmpty()) matchMode = "any";
        if (!"any".equals(matchMode) && !"all".equals(matchMode)) {
            return Map.of("error", "match_mode 必须为 any（满足任一表达式即停）或 all（同时满足全部表达式）。");
        }

        Integer maxAttemptsVal = KikoWorldJson.intArg(args, "max_attempts");
        if (maxAttemptsVal == null || maxAttemptsVal < 1 || maxAttemptsVal > MAX_CYCLE_ATTEMPTS) {
            return Map.of("error", "max_attempts 必须在 1 到 " + MAX_CYCLE_ATTEMPTS + " 之间。");
        }
        boolean autoWalk = KikoWorldJson.boolArg(args, "auto_walk", true);

        if (args == null || !args.has("expressions") || !args.get("expressions").isJsonArray()) {
            return Map.of("error", "expressions 参数必须为数组（不设筛选条件刷 1 次时传 []）。");
        }
        JsonArray exprArr = args.getAsJsonArray("expressions");
        if (exprArr.size() > MAX_EXPRESSIONS) {
            return Map.of("error", "单次最多提供 " + MAX_EXPRESSIONS + " 条交易项表达式。");
        }

        var expressions = new ArrayList<TradeExpression>(exprArr.size());
        for (int i = 0; i < exprArr.size(); i++) {
            JsonElement elem = exprArr.get(i);
            if (!(elem instanceof JsonObject obj)) {
                return Map.of("error", "expressions 第 " + (i + 1) + " 项必须为 JSON 对象。");
            }
            String dir = KikoWorldJson.stringArg(obj, "direction");
            if (!"buy".equals(dir) && !"sell".equals(dir)) {
                return Map.of("error", "expressions 第 " + (i + 1) + " 项的 direction 必须为 buy 或 sell。");
            }
            var parsed = parseExpression(obj, dir, false);
            if (parsed.error() != null) {
                return Map.of("error", "expressions 第 " + (i + 1) + " 项无效：" + parsed.error());
            }
            expressions.add(parsed.expr());
        }

        Entity entity = actor.level().getEntity(uuid);
        if (!(entity instanceof Villager villager) || entity.isRemoved() || !villager.isAlive()) {
            if (entity instanceof WanderingTrader) {
                return Map.of("error", "流浪商人的交易表固定，不支持刷新交易。");
            }
            return Map.of("error", "在麦泽当前维度未找到该存活村民（UUID: " + uuid + "）。");
        }
        if (villager.isBaby()) return Map.of("error", "幼年村民没有职业与交易表，无法刷新。");
        if (villager.isSleeping()) return Map.of("error", "该村民正在睡觉，无法刷新交易。");
        if (villager.isTrading()) return Map.of("error", "该村民当前正处于交易状态（isTrading=true），无法刷新交易。");
        if (!hasTradeableProfession(villager)) {
            return Map.of("error", "该村民当前无职业或是傻子（"
                + villager.getVillagerData().profession().getRegisteredName() + "），无法刷新交易。");
        }
        if (!isUntraded(villager)) {
            return Map.of("error", "该村民已交易过（等级=" + villager.getVillagerData().level()
                + ", 经验=" + villager.getVillagerXp() + "），交易项已锁定，无法刷新。");
        }
        if (!hasValidJobSite(actor.level(), villager)) {
            return Map.of("error", "该村民尚未绑定有效的工作站点方块（JOB_SITE），请先放置对应职业工作台等待其认领后再刷新交易。");
        }

        // 在寻路或开始刷新前，先对该村民真实职业交易表执行全部表达式静态可达性校验
        for (int i = 0; i < expressions.size(); i++) {
            ValidationResult check = validateExpressionForVillager(actor.level(), villager, actor, expressions.get(i));
            if (!check.possible()) {
                return Map.of(
                    "error", "第 " + (i + 1) + " 条交易表达式超出该村民（"
                        + villager.getVillagerData().profession().getRegisteredName()
                        + "）可刷出的交易表范围：" + check.reason(),
                    "impossible_expression_index", i,
                    "profession", villager.getVillagerData().profession().getRegisteredName(),
                    "villager_type", villager.getVillagerData().type().getRegisteredName()
                );
            }
        }

        if (!withinReach(actor, villager, INTERACT_RADIUS) && !autoWalk) {
            return Map.of(
                "error", "麦泽距离该村民超过 4 格，请先靠近或开启 auto_walk。",
                "villager_position", List.of(round2(villager.getX()), round2(villager.getY()), round2(villager.getZ()))
            );
        }

        cancel(actor);
        KikoBlockInteract.cancel(actor);

        int effectiveMaxAttempts = expressions.isEmpty() ? 1 : maxAttemptsVal;
        var session = new KikoVillagerCycleSession(actor, villager, expressions, "all".equals(matchMode), effectiveMaxAttempts, autoWalk);
        return registerSession(server, actor, session);
    }

    private static CompletableFuture<Map<String, Object>> registerSession(MinecraftServer server, KikoPlayer actor, ActiveSession session) {
        ACTIVE_SESSIONS.put(actor, session);
        session.future().whenComplete((res, err) -> {
            if (session.future().isCancelled()) {
                server.execute(() -> {
                    if (ACTIVE_SESSIONS.remove(actor, session)) {
                        session.cleanup("任务已取消。");
                    }
                });
            }
        });
        return session.future();
    }

    // ======================== 距离与寻路辅助方法 ========================

    static CompletableFuture<?> startWalkToEntity(KikoPlayer actor, Entity target) {
        actor.setShiftKeyDown(false);
        for (int range : new int[]{2, 3, 1}) {
            Object started = KikoNavigator.startWalk(actor, target.blockPosition(), range);
            if (started instanceof CompletableFuture<?> f) {
                return f;
            }
            if (started instanceof Map<?, ?> map && "arrived".equals(map.get("status"))) {
                return CompletableFuture.completedFuture(map);
            }
        }
        return null;
    }

    public static boolean withinReach(Player actor, Entity target, double maxRadius) {
        if (actor == null || target == null || actor.level() != target.level()) return false;
        Vec3 eye = actor.getEyePosition();
        AABB box = target.getBoundingBox();
        double dx = Math.max(0.0, Math.max(box.minX - eye.x, eye.x - box.maxX));
        double dy = Math.max(0.0, Math.max(box.minY - eye.y, eye.y - box.maxY));
        double dz = Math.max(0.0, Math.max(box.minZ - eye.z, eye.z - box.maxZ));
        return dx * dx + dy * dy + dz * dz <= maxRadius * maxRadius;
    }

    private static UUID parseUuid(String raw) {
        if (raw == null || raw.isEmpty()) return null;
        try {
            return UUID.fromString(raw.strip());
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
