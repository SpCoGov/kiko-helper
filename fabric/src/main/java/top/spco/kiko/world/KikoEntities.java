package top.spco.kiko.world;

import top.spco.kiko.KikoPlayer;
import top.spco.kiko.ai.OpenAi;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.AgeableMob;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.Leashable;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.OwnableEntity;
import net.minecraft.world.entity.TamableAnimal;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.animal.equine.AbstractChestedHorse;
import net.minecraft.world.entity.animal.equine.AbstractHorse;
import net.minecraft.world.entity.animal.sheep.Sheep;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.item.PrimedTnt;
import net.minecraft.world.entity.npc.villager.AbstractVillager;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.npc.wanderingtrader.WanderingTrader;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.entity.vehicle.ContainerEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/**
 * 世界实体周边检索与批量详情读取器：支持围绕麦泽、在线玩家或指定坐标列出半径内实体概要（{@code listNearbyEntities}），
 * 以及按 UUID 批量检视生命体属性、装备、药水效果、村民预生成交易表、矿车/船容器与掉落物详情（{@code getEntitiesInfo}）。
 */
public final class KikoEntities {
    public static final double MAX_RADIUS = 128.0;
    public static final int MAX_LIST_LIMIT = 150;
    public static final int MAX_FILTER_IDS = 32;
    public static final int MAX_BATCH_UUIDS = 50;
    public static final int MAX_RESPONSE_CHARS = 18_000;

    private KikoEntities() {}

    public static Map<String, Object> listNearbyEntities(CommandSourceStack source, JsonObject args) {
        return listNearbyEntities(source, KikoPlayer.online(source.getServer()), args);
    }

    /**
     * 按距离与类型统计并列出搜索中心球形半径内的存活实体概要。
     */
    public static Map<String, Object> listNearbyEntities(CommandSourceStack source, KikoPlayer kikoActor, JsonObject args) {
        var server = source.getServer();
        String center = KikoWorldJson.stringArg(args, "center");
        if (center == null || center.isEmpty()) {
            return Map.of("error", "center 参数无效，应为 kiko、player 或 coords。");
        }
        Double radiusVal = KikoWorldJson.doubleArg(args, "radius");
        if (radiusVal == null || radiusVal < 1.0 || radiusVal > MAX_RADIUS) {
            return Map.of("error", "搜索半径必须在 1 到 " + (int) MAX_RADIUS + " 格之间。");
        }
        double radius = radiusVal;
        Integer limitVal = KikoWorldJson.intArg(args, "limit");
        if (limitVal == null || limitVal < 1 || limitVal > MAX_LIST_LIMIT) {
            return Map.of("error", "limit 必须在 1 到 " + MAX_LIST_LIMIT + " 之间。");
        }
        int limit = limitVal;

        Set<EntityType<?>> filterTypes = new HashSet<>();
        if (args.has("filter_ids") && !args.get("filter_ids").isJsonNull()) {
            if (!args.get("filter_ids").isJsonArray()) {
                return Map.of("error", "filter_ids 必须是字符串数组。");
            }
            JsonArray arr = args.getAsJsonArray("filter_ids");
            if (arr.size() > MAX_FILTER_IDS) {
                return Map.of("error", "单次最多指定 " + MAX_FILTER_IDS + " 种过滤实体 ID。");
            }
            for (JsonElement elem : arr) {
                if (!elem.isJsonPrimitive() || !elem.getAsJsonPrimitive().isString()) {
                    return Map.of("error", "filter_ids 中包含无效的实体 ID。");
                }
                String raw = elem.getAsString().strip();
                var id = Identifier.tryParse(raw);
                if (id == null || !BuiltInRegistries.ENTITY_TYPE.containsKey(id)) {
                    return Map.of("error", "未知实体 ID：" + raw);
                }
                filterTypes.add(BuiltInRegistries.ENTITY_TYPE.getValue(id));
            }
        }

        ServerLevel level;
        Vec3 centerPos;
        Entity excludeEntity;
        String anchorLabel = null;

        switch (center) {
            case "kiko" -> {
                var kiko = kikoActor;
                if (kiko == null) return Map.of("error", "麦泽尚未就位。");
                level = kiko.level();
                centerPos = kiko.position();
                excludeEntity = kiko;
                anchorLabel = kiko.getGameProfile().name();
            }
            case "player" -> {
                String playerName = KikoWorldJson.stringArg(args, "player");
                if (playerName == null) return Map.of("error", "player 参数必须为字符串。");
                var players = server.getPlayerList();
                boolean self = playerName.isEmpty() || playerName.equals("@s");
                if (self && source.getPlayer() == null) return Map.of("error", "请指定要作为中心的在线玩家名。");
                var target = self ? players.getPlayer(source.getPlayer().getUUID()) : players.getPlayerByName(playerName);
                if (target == null) return Map.of("error", "找不到这名在线玩家。");
                level = target.level();
                centerPos = target.position();
                excludeEntity = target;
                anchorLabel = target.getGameProfile().name();
            }
            case "coords" -> {
                level = source.getLevel();
                String dimension = KikoWorldJson.stringArg(args, "dimension");
                if (dimension == null) return Map.of("error", "dimension 参数必须为字符串。");
                if (!dimension.isEmpty()) {
                    var dimId = Identifier.tryParse(dimension);
                    level = dimId == null ? null : server.getLevel(ResourceKey.create(Registries.DIMENSION, dimId));
                    if (level == null) return Map.of("error", "找不到这个已加载的维度。");
                }
                Integer x = KikoWorldJson.intArg(args, "x");
                Integer y = KikoWorldJson.intArg(args, "y");
                Integer z = KikoWorldJson.intArg(args, "z");
                if (x == null || y == null || z == null) {
                    return Map.of("error", "coords 模式需要有效的整数坐标 x/y/z。");
                }
                centerPos = new Vec3(x + 0.5, y + 0.5, z + 0.5);
                excludeEntity = null;
            }
            default -> {
                return Map.of("error", "不支持的 center 模式：" + center);
            }
        }

        double radiusSqr = radius * radius;
        AABB searchBox = new AABB(
            centerPos.x - radius, centerPos.y - radius, centerPos.z - radius,
            centerPos.x + radius, centerPos.y + radius, centerPos.z + radius);
        List<Entity> matched = level.getEntities(excludeEntity, searchBox, entity ->
            !entity.isRemoved()
                && entity.position().distanceToSqr(centerPos) <= radiusSqr
                && (filterTypes.isEmpty() || filterTypes.contains(entity.getType())));

        var snapshots = new ArrayList<Logic.NearbyEntry>(matched.size());
        for (Entity entity : matched) {
            String entityId = BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString();
            String displayName = null;
            if (entity instanceof ServerPlayer p) {
                displayName = p.getGameProfile().name();
            } else if (entity.hasCustomName() && entity.getCustomName() != null) {
                displayName = entity.getCustomName().getString();
            }
            snapshots.add(new Logic.NearbyEntry(
                entity.getStringUUID(),
                entityId,
                entity.getX(),
                entity.getY(),
                entity.getZ(),
                entity.position().distanceTo(centerPos),
                displayName));
        }

        var result = Logic.formatNearby(
            level.dimension().identifier().toString(),
            center,
            anchorLabel,
            centerPos.x, centerPos.y, centerPos.z,
            radius,
            limit,
            MAX_RESPONSE_CHARS,
            snapshots);
        return result;
    }

    /**
     * 按 UUID 列表跨已加载维度或指定维度批量提取实体详细状态属性。
     */
    public static Map<String, Object> getEntitiesInfo(CommandSourceStack source, JsonObject args) {
        var server = source.getServer();
        if (args == null || !args.has("uuids") || !args.get("uuids").isJsonArray()) {
            return Map.of("error", "uuids 参数必须是非空字符串数组。");
        }
        JsonArray arr = args.getAsJsonArray("uuids");
        if (arr.isEmpty()) {
            return Map.of("error", "请至少提供一个实体 UUID。");
        }
        if (arr.size() > MAX_BATCH_UUIDS) {
            return Map.of("error", "单次最多批量查询 " + MAX_BATCH_UUIDS + " 个实体。");
        }
        var rawUuids = new ArrayList<String>(arr.size());
        for (JsonElement elem : arr) {
            if (!elem.isJsonPrimitive() || !elem.getAsJsonPrimitive().isString()) {
                return Map.of("error", "uuids 列表中包含非字符串元素。");
            }
            rawUuids.add(elem.getAsString());
        }

        ServerLevel specificLevel = null;
        String dimension = KikoWorldJson.stringArg(args, "dimension");
        if (dimension == null) return Map.of("error", "dimension 参数必须为字符串。");
        if (!dimension.isEmpty()) {
            var dimId = Identifier.tryParse(dimension);
            specificLevel = dimId == null ? null : server.getLevel(ResourceKey.create(Registries.DIMENSION, dimId));
            if (specificLevel == null) return Map.of("error", "找不到这个已加载的维度。");
        }

        var parsed = Logic.parseUuids(rawUuids);
        var foundEntities = new ArrayList<Map<String, Object>>();
        var notFound = new ArrayList<String>();
        for (UUID uuid : parsed.valid()) {
            Entity entity = specificLevel != null
                ? specificLevel.getEntity(uuid)
                : findAcrossLevels(server, source.getLevel(), uuid);
            if (entity == null || entity.isRemoved()) {
                notFound.add(uuid.toString());
            } else {
                foundEntities.add(describeEntity(entity));
            }
        }

        return Logic.packBatch(parsed.valid().size() + parsed.invalid().size(),
            foundEntities, notFound, parsed.invalid(), MAX_RESPONSE_CHARS);
    }

    private static Entity findAcrossLevels(MinecraftServer server, ServerLevel preferred, UUID uuid) {
        if (preferred != null) {
            Entity direct = preferred.getEntity(uuid);
            if (direct != null) return direct;
        }
        for (ServerLevel level : server.getAllLevels()) {
            if (level == preferred) continue;
            Entity found = level.getEntity(uuid);
            if (found != null) return found;
        }
        return null;
    }

    /**
     * 提取单个实体的通用空间姿态、生命装备、AI 归属、村民交易及特殊实体（掉落物/展示框/容器实体等）字段。
     */
    private static Map<String, Object> describeEntity(Entity entity) {
        var info = new LinkedHashMap<String, Object>();
        info.put("uuid", entity.getStringUUID());
        info.put("id", BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString());
        info.put("name", entity.getName().getString());
        if (entity.hasCustomName() && entity.getCustomName() != null) {
            info.put("custom_name", entity.getCustomName().getString());
        }
        info.put("dimension", entity.level().dimension().identifier().toString());
        info.put("position", List.of(round2(entity.getX()), round2(entity.getY()), round2(entity.getZ())));
        float yaw = Mth.wrapDegrees(entity.getYRot());
        float pitch = Mth.clamp(entity.getXRot(), -90.0F, 90.0F);
        info.put("yaw", round1(yaw));
        info.put("pitch", round1(pitch));
        info.put("facing", KikoItemDrop.Logic.cardinalFacing(yaw));

        Vec3 vel = entity.getDeltaMovement();
        if (vel.lengthSqr() > 1.0E-6) {
            info.put("velocity", List.of(round3(vel.x), round3(vel.y), round3(vel.z)));
        }

        var flags = new ArrayList<String>();
        if (entity.onGround()) flags.add("on_ground");
        if (entity.isInWater()) flags.add("in_water");
        if (entity.isOnFire()) flags.add("on_fire");
        if (entity.isSilent()) flags.add("silent");
        if (entity.isNoGravity()) flags.add("no_gravity");
        if (entity.isInvulnerable()) flags.add("invulnerable");
        if (entity.isInvisible()) flags.add("invisible");
        if (!flags.isEmpty()) info.put("flags", flags);

        Set<String> tags = entity.entityTags();
        if (!tags.isEmpty()) {
            info.put("tags", tags.stream().sorted().toList());
        }
        if (entity.getVehicle() != null) {
            info.put("vehicle_uuid", entity.getVehicle().getStringUUID());
        }
        if (!entity.getPassengers().isEmpty()) {
            info.put("passengers", entity.getPassengers().stream().map(Entity::getStringUUID).toList());
        }

        if (entity instanceof ServerPlayer player) {
            info.put("player_name", player.getGameProfile().name());
            info.put("game_mode", player.gameMode().getName());
            info.put("food_level", player.getFoodData().getFoodLevel());
            info.put("experience_level", player.experienceLevel);
            info.put("fake_player", KikoWorld.isCarpetFakePlayer(player));
            info.put("kiko_assistant", player instanceof KikoPlayer);
        }

        if (entity instanceof LivingEntity living) {
            info.put("health", round2(living.getHealth()));
            if (living.isFallFlying()) info.put("fall_flying", true);
            info.put("max_health", round2(living.getMaxHealth()));
            if (living.getAbsorptionAmount() > 0.0F) {
                info.put("absorption", round2(living.getAbsorptionAmount()));
            }
            if (living.getArmorValue() > 0) {
                info.put("armor", living.getArmorValue());
            }
            if (living.isBaby()) {
                info.put("is_baby", true);
            }
            if (living.isDeadOrDying()) {
                info.put("dead", true);
            }
            var equipment = new LinkedHashMap<String, Object>();
            for (EquipmentSlot slot : EquipmentSlot.VALUES) {
                ItemStack stack = living.getItemBySlot(slot);
                if (!stack.isEmpty()) {
                    equipment.put(slot.getName(), Logic.summarizeItemStack(stack));
                }
            }
            if (!equipment.isEmpty()) {
                info.put("equipment", equipment);
            }
            var effects = living.getActiveEffects();
            if (!effects.isEmpty()) {
                var effectList = new ArrayList<Map<String, Object>>(effects.size());
                for (var eff : effects) {
                    var row = new LinkedHashMap<String, Object>();
                    row.put("id", eff.getEffect().getRegisteredName());
                    row.put("level", eff.getAmplifier() + 1);
                    row.put("duration_ticks", eff.getDuration());
                    effectList.add(row);
                }
                info.put("effects", effectList);
            }
        }

        if (entity instanceof Mob mob) {
            if (mob.isNoAi()) info.put("no_ai", true);
            if (mob.isPersistenceRequired()) info.put("persistent", true);
            if (mob.getTarget() != null) info.put("target_uuid", mob.getTarget().getStringUUID());
        }

        if (entity instanceof Leashable leashable && leashable.isLeashed()) {
            info.put("leashed", true);
            Entity holder = leashable.getLeashHolder();
            if (holder != null) info.put("leash_holder_uuid", holder.getStringUUID());
        }

        if (entity instanceof OwnableEntity ownable) {
            var ownerRef = ownable.getOwnerReference();
            if (ownerRef != null) {
                info.put("owner_uuid", ownerRef.getUUID().toString());
            }
        }

        if (entity instanceof TamableAnimal tamable) {
            info.put("tamed", tamable.isTame());
            info.put("sitting", tamable.isOrderedToSit());
        }

        if (entity instanceof AbstractHorse horse) {
            info.put("tamed", horse.isTamed());
            info.put("movement_speed", round3(horse.getAttributeValue(Attributes.MOVEMENT_SPEED)));
            info.put("jump_strength", round3(horse.getAttributeValue(Attributes.JUMP_STRENGTH)));
            if (horse instanceof AbstractChestedHorse chested) {
                info.put("has_chest", chested.hasChest());
            }
        }

        if (entity instanceof Sheep sheep) {
            info.put("color", sheep.getColor().getName());
            info.put("sheared", sheep.isSheared());
        }

        if (entity instanceof AgeableMob ageable && !(entity instanceof AbstractVillager)) {
            int age = ageable.getAge();
            if (age != 0) info.put("age_ticks", age);
        }

        if (entity instanceof Villager villager) {
            var data = villager.getVillagerData();
            info.put("villager_type", data.type().getRegisteredName());
            info.put("profession", data.profession().getRegisteredName());
            info.put("villager_level", data.level());
            info.put("villager_xp", villager.getVillagerXp());
            info.put("is_trading", villager.isTrading());
            ServerLevel vLevel = villager.level() instanceof ServerLevel sl ? sl : null;
            info.put("can_cycle", KikoVillagers.canCycle(vLevel, villager));
            addMerchantOffers(info, villager);
        } else if (entity instanceof WanderingTrader trader) {
            info.put("despawn_delay", trader.getDespawnDelay());
            info.put("is_trading", trader.isTrading());
            addMerchantOffers(info, trader);
        }

        if (entity instanceof ItemEntity itemEntity) {
            info.put("item", Logic.summarizeItemStack(itemEntity.getItem()));
            info.put("age_ticks", itemEntity.getAge());
            if (itemEntity.hasPickUpDelay()) info.put("has_pickup_delay", true);
        }

        if (entity instanceof ContainerEntity containerEntity) {
            info.put("container_slots", containerEntity.getContainerSize());
            if (containerEntity.getContainerLootTable() != null) {
                info.put("loot_ungenerated", true);
            } else {
                info.putAll(KikoWorld.Containers.summarize(containerEntity));
            }
        }

        if (entity instanceof ItemFrame frame) {
            ItemStack framed = frame.getItem();
            if (!framed.isEmpty()) {
                info.put("framed_item", Logic.summarizeItemStack(framed));
            }
            info.put("rotation", frame.getRotation());
        }

        if (entity instanceof ArmorStand stand) {
            if (stand.isSmall()) info.put("small", true);
            if (stand.showArms()) info.put("show_arms", true);
            if (stand.isMarker()) info.put("marker", true);
        }

        if (entity instanceof PrimedTnt tnt) {
            info.put("fuse_ticks", tnt.getFuse());
        }

        if (entity instanceof ExperienceOrb orb) {
            info.put("xp_value", orb.getValue());
        }

        if (entity instanceof Projectile projectile && projectile.getOwner() != null) {
            info.put("owner_uuid", projectile.getOwner().getStringUUID());
        }

        return info;
    }

    private static void addMerchantOffers(Map<String, Object> info, AbstractVillager merchant) {
        ServerLevel level = merchant.level() instanceof ServerLevel sl ? sl : null;
        KikoPlayer viewer = level != null && level.getServer() != null ? KikoPlayer.online(level.getServer()) : null;
        var snaps = KikoVillagers.snapshotAllOffers(level, merchant, viewer, true);
        if (snaps.isEmpty()) return;
        var rows = new ArrayList<Map<String, Object>>(snaps.size());
        for (KikoVillagers.OfferSnapshot snap : snaps) {
            rows.add(KikoVillagers.formatOfferSnapshot(snap));
        }
        info.put("offers", rows);
    }

    private static double round1(double v) { return Math.round(v * 10.0) / 10.0; }
    private static double round2(double v) { return Math.round(v * 100.0) / 100.0; }
    private static double round3(double v) { return Math.round(v * 1000.0) / 1000.0; }

    /**
     * 实体结果排序、字符预算截断与物品堆组件摘要纯逻辑工具类。
     */
    public static final class Logic {
        private Logic() {}

        public record NearbyEntry(String uuid, String id, double x, double y, double z, double distance, String name) {}

        public record ParsedUuids(List<UUID> valid, List<String> invalid) {}

        public static ParsedUuids parseUuids(List<String> rawList) {
            var valid = new LinkedHashSet<UUID>();
            var invalid = new ArrayList<String>();
            for (String raw : rawList) {
                String trimmed = raw == null ? "" : raw.strip();
                if (trimmed.isEmpty()) {
                    invalid.add(trimmed);
                    continue;
                }
                try {
                    valid.add(UUID.fromString(trimmed));
                } catch (IllegalArgumentException bad) {
                    invalid.add(trimmed);
                }
            }
            return new ParsedUuids(List.copyOf(valid), List.copyOf(invalid));
        }

        public static Map<String, Object> formatNearby(String dimension, String centerMode, String anchorLabel,
                                                double cx, double cy, double cz, double radius,
                                                int limit, int maxChars, List<NearbyEntry> entries) {
            var sorted = new ArrayList<>(entries);
            sorted.sort(Comparator.comparingDouble(NearbyEntry::distance)
                .thenComparing(NearbyEntry::id)
                .thenComparing(NearbyEntry::uuid));

            var typeCounts = new TreeMap<String, Integer>();
            for (NearbyEntry entry : sorted) {
                typeCounts.merge(entry.id(), 1, Integer::sum);
            }

            var list = new ArrayList<Map<String, Object>>();
            int approxChars = OpenAi.JSON.toJson(typeCounts).length() + 180;
            boolean truncated = false;

            for (NearbyEntry entry : sorted) {
                if (list.size() >= limit) {
                    truncated = true;
                    break;
                }
                var row = new LinkedHashMap<String, Object>();
                row.put("uuid", entry.uuid());
                row.put("id", entry.id());
                row.put("position", List.of(round2(entry.x()), round2(entry.y()), round2(entry.z())));
                row.put("distance", round2(entry.distance()));
                if (entry.name() != null && !entry.name().isEmpty()) {
                    row.put("name", entry.name());
                }
                int rowChars = OpenAi.JSON.toJson(row).length() + 2;
                if (!list.isEmpty() && approxChars + rowChars > maxChars) {
                    truncated = true;
                    break;
                }
                list.add(row);
                approxChars += rowChars;
            }

            var result = new LinkedHashMap<String, Object>();
            result.put("dimension", dimension);
            result.put("center", centerMode);
            if (anchorLabel != null) result.put("anchor", anchorLabel);
            result.put("center_position", List.of(round2(cx), round2(cy), round2(cz)));
            result.put("radius", round2(radius));
            result.put("total_matched", sorted.size());
            result.put("returned", list.size());
            if (truncated) result.put("truncated", true);
            result.put("type_counts", typeCounts);
            result.put("entities", list);
            return result;
        }

        public static Map<String, Object> packBatch(int requested, List<Map<String, Object>> foundEntities,
                                             List<String> notFound, List<String> invalidUuids, int maxChars) {
            var included = new ArrayList<Map<String, Object>>(foundEntities.size());
            var omitted = new ArrayList<String>();
            int approxChars = 160 + OpenAi.JSON.toJson(notFound).length() + OpenAi.JSON.toJson(invalidUuids).length();
            boolean truncated = false;

            for (Map<String, Object> entity : foundEntities) {
                int entryChars = OpenAi.JSON.toJson(entity).length() + 2;
                if (!included.isEmpty() && approxChars + entryChars > maxChars) {
                    truncated = true;
                    omitted.add(String.valueOf(entity.get("uuid")));
                } else {
                    included.add(entity);
                    approxChars += entryChars;
                }
            }

            var result = new LinkedHashMap<String, Object>();
            result.put("requested", requested);
            result.put("found", foundEntities.size());
            result.put("returned", included.size());
            result.put("entities", included);
            if (!notFound.isEmpty()) result.put("not_found", List.copyOf(notFound));
            if (!invalidUuids.isEmpty()) result.put("invalid_uuids", List.copyOf(invalidUuids));
            if (truncated) {
                result.put("truncated", true);
                result.put("omitted_uuids", omitted);
            }
            return result;
        }

        /**
         * 提取单个物品堆的注册 ID、数量、自定义名称、附魔、药水/迷之炖菜效果、耐久及内嵌容器/收纳袋统计。
         */
        public static Map<String, Object> summarizeItemStack(ItemStack stack) {
            var row = new LinkedHashMap<String, Object>();
            row.put("id", BuiltInRegistries.ITEM.getKey(stack.getItem()).toString());
            row.put("count", stack.getCount());
            var customName = stack.get(DataComponents.CUSTOM_NAME);
            if (customName != null) {
                row.put("custom_name", customName.getString());
            }
            Map<String, Integer> enchants = readEnchantments(stack.get(DataComponents.ENCHANTMENTS));
            if (!enchants.isEmpty()) {
                row.put("enchantments", enchants);
            }
            Map<String, Integer> stored = readEnchantments(stack.get(DataComponents.STORED_ENCHANTMENTS));
            if (!stored.isEmpty()) {
                row.put("stored_enchantments", stored);
            }
            var potionContents = stack.get(DataComponents.POTION_CONTENTS);
            if (potionContents != null && potionContents.potion().isPresent()) {
                row.put("potion", potionContents.potion().get().getRegisteredName());
            }
            var stewEffects = stack.get(DataComponents.SUSPICIOUS_STEW_EFFECTS);
            if (stewEffects != null && !stewEffects.effects().isEmpty()) {
                row.put("suspicious_stew_effects", stewEffects.effects().stream()
                    .map(e -> e.effect().getRegisteredName())
                    .toList());
            }
            var fireworks = stack.get(DataComponents.FIREWORKS);
            if (fireworks != null) {
                row.put("flight_duration", fireworks.flightDuration());
                row.put("explosions", fireworks.explosions().size());
            }
            if (stack.isDamaged()) {
                row.put("damage", stack.getDamageValue());
                row.put("max_damage", stack.getMaxDamage());
            }
            var nested = new TreeMap<String, Integer>();
            KikoShulkerOps.accumulateNestedItems(stack, nested);
            if (!nested.isEmpty()) {
                row.put("nested_items", nested);
            }
            return row;
        }

        private static Map<String, Integer> readEnchantments(ItemEnchantments enchantments) {
            if (enchantments == null || enchantments.isEmpty()) return Map.of();
            var map = new TreeMap<String, Integer>();
            for (var entry : enchantments.entrySet()) {
                map.put(entry.getKey().getRegisteredName(), entry.getIntValue());
            }
            return map;
        }
    }
}
