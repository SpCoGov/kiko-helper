package top.spco.kiko.config;

import java.util.List;
import java.util.Locale;

/** 麦泽本体共享的订阅规则。阈值模式只在从阈值以上（含）降到阈值以下时触发。 */
public record EventSubscriptions(boolean attack, String hunger, int threshold,
                                 List<String> attackDisabledTools, List<String> hungerDisabledTools) {
    public static final EventSubscriptions DEFAULT = new EventSubscriptions(true, "below", 15);

    public EventSubscriptions(boolean attack, String hunger, int threshold) {
        this(attack, hunger, threshold, List.of(), List.of());
    }

    public EventSubscriptions {
        if (!"any".equals(hunger) && !"below".equals(hunger) && !"off".equals(hunger))
            throw new IllegalArgumentException("饥饿度订阅模式需为 any、below 或 off。");
        if (threshold < 1 || threshold > 20) throw new IllegalArgumentException("饥饿度阈值应为 1 到 20。");
        attackDisabledTools = normalize(attackDisabledTools);
        hungerDisabledTools = normalize(hungerDisabledTools);
    }

    private static List<String> normalize(List<String> names) {
        return names.stream().map(name -> name.strip().toLowerCase(Locale.ROOT))
            .filter(name -> !name.isEmpty()).distinct().sorted().toList();
    }

    private EventSubscriptions withRules(boolean enabled, String mode, int value) {
        return new EventSubscriptions(enabled, mode, value, attackDisabledTools, hungerDisabledTools);
    }

    public EventSubscriptions update(String action, int value) {
        return switch (action) {
            case "status" -> this;
            case "attack_on" -> withRules(true, hunger, threshold);
            case "attack_off" -> withRules(false, hunger, threshold);
            case "hunger_off" -> withRules(attack, "off", threshold);
            case "hunger_any" -> withRules(attack, "any", threshold);
            case "hunger_below" -> withRules(attack, "below", value);
            default -> throw new IllegalArgumentException("未知的事件订阅操作。");
        };
    }

    public boolean notifyHunger(int previous, int current) {
        return current < previous && (hunger.equals("any")
            || hunger.equals("below") && previous >= threshold && current < threshold);
    }

    public String describe() {
        return "麦泽事件订阅 · 被攻击" + (attack ? "已开启" : "已关闭") + " · 饥饿度" + switch (hunger) {
            case "any" -> "每次下降都通知";
            case "below" -> "降到 " + threshold + " 以下时通知";
            default -> "已关闭";
        };
    }
}
