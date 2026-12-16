package top.spco.kiko.world;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.entity.ai.attributes.DefaultAttributes;

import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/** 常规目标按分类、类型取并集，反击只认实际伤害来源。玩家不能被 misc 连带选中。 */
public record AuraRules(boolean auto_weapon, boolean switch_back,
                        List<String> categories, List<String> types, List<String> exclude, String preset) {
    public static final List<String> CATEGORIES = Arrays.stream(MobCategory.values())
        .map(MobCategory::getSerializedName).toList();
    public static final List<String> EXCLUSIONS = List.of("named", "armored", "neutral", "passenger", "baby");

    public static final AuraRules DEFENSE = new AuraRules(true, true, List.of("monster"), List.of(),
        List.of("named", "passenger", "neutral"), "defense");
    public static final AuraRules RETALIATE = new AuraRules(true, true, List.of(), List.of(), List.of(), "retaliate");
    public static final List<String> PRESETS = List.of(DEFENSE.preset(), RETALIATE.preset());

    public static AuraRules preset(String name) {
        return switch (name) {
            case "defense" -> DEFENSE;
            case "retaliate" -> RETALIATE;
            default -> throw new IllegalArgumentException("未知的杀戮光环预设。");
        };
    }

    public AuraRules(boolean autoWeapon, boolean switchBack, List<String> categories, List<String> types, List<String> exclude) {
        this(autoWeapon, switchBack, categories, types, exclude, "custom");
    }

    public AuraRules {
        if (categories.isEmpty() && types.isEmpty() && !"retaliate".equals(preset))
            throw new IllegalArgumentException("请明确选择目标分类或生物类型。");
        categories = categories.stream().distinct().sorted().toList();
        exclude = exclude.stream().distinct().sorted().toList();
        if (!CATEGORIES.containsAll(categories)) throw new IllegalArgumentException("杀戮光环包含未知生物分类。");
        if (!EXCLUSIONS.containsAll(exclude)) throw new IllegalArgumentException("杀戮光环包含未知排除条件。");
        types = types.stream().map(AuraRules::checkedType).distinct().sorted().toList();
    }

    private static String checkedType(String value) {
        var id = Identifier.tryParse(value.strip());
        var registry = BuiltInRegistries.ENTITY_TYPE;
        if (id == null || !registry.containsKey(id) || !selectable(registry.getValue(id)))
            throw new IllegalArgumentException("请选择可直接攻击的生物类型，无法选择 " + value);
        return id.toString();
    }

    private static boolean selectable(EntityType<?> type) {
        // 末影龙须命中独立部位，本体不能直接选中。排除装饰实体及无生命属性的实体。
        return type != EntityTypes.ARMOR_STAND && type != EntityTypes.MANNEQUIN && type != EntityTypes.ENDER_DRAGON
            && DefaultAttributes.hasSupplier(type);
    }

    public boolean matches(EntityType<?> type, UUID id, Set<UUID> attackers) {
        return retaliating() ? attackers.contains(id) && selectable(type) : matches(type);
    }

    public boolean matches(EntityType<?> type) {
        return selectable(type) && ((type != EntityTypes.PLAYER && categories.contains(type.getCategory().getSerializedName()))
            || types.contains(EntityType.getKey(type).toString()));
    }

    public boolean retaliating() {
        return "retaliate".equals(preset);
    }

    public boolean swordsOnly() {
        return !"custom".equals(preset);
    }
}
