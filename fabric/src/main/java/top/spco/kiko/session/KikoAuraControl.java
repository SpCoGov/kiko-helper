package top.spco.kiko.session;

import com.google.gson.JsonObject;
import top.spco.kiko.KikoPlayer;
import top.spco.kiko.world.AuraRules;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.LongSupplier;

/** 仅服务端主线程读写。光环独立于背包、移动租约，模型推理或计时期间都不阻塞其他任务。 */
final class KikoAuraControl {
    /** 主世界累计游戏刻。空服暂停或冻结时限时控制权随倒计时一起保留。 */
    private final LongSupplier gameClock;
    // 在受伤后才切入反击也能找回目标。只存 UUID，离开范围或卸载区块不清除。
    private final Set<UUID> attackers = new HashSet<>();
    private long revision;
    private boolean decided;
    private AuraRules rules;
    private KikoJob<?> writer;
    private long timedChat;
    private long deadlineTick;

    KikoAuraControl(LongSupplier gameClock) {
        this.gameClock = gameClock;
    }

    AuraRules current() {
        expire(gameClock.getAsLong());
        return rules;
    }

    void tick(KikoPlayer player) {
        var active = current();
        if (player != null) player.aura().tick(active, attackers);
    }

    void damagedBy(UUID attacker) {
        attackers.add(attacker);
    }

    void forget(UUID attacker) {
        attackers.remove(attacker);
    }

    private void expire(long now) {
        if (timedChat != 0 && now >= deadlineTick) stop();
    }

    void reset() {
        stop();
        attackers.clear();
        decided = false;
    }

    void stop() {
        override(null);
    }

    // 管理员切换预设或关闭时同时解除限时占用，使旧任务的读快照失效。
    void override(AuraRules next) {
        revision++;
        decided = true;
        rules = next;
        timedChat = 0;
        deadlineTick = 0;
        writer = null;
    }

    void finish(KikoJob<?> job, boolean success) {
        if (writer != job) return;
        writer = null;
        if (!success) stop();
    }

    private boolean locked(KikoJob<?> job) {
        return (writer != null && writer != job) || (timedChat != 0 && timedChat != job.chatId);
    }

    Map<String, Object> call(KikoJob<?> job, String tool, JsonObject args) {
        long now = gameClock.getAsLong();
        expire(now);
        if (job.cancelled || job.chatId <= 0) return Map.of("error", "当前任务已取消或尚未登记对话。");
        if ("get_aura_status".equals(tool)) {
            job.auraRevision = locked(job) ? -1 : revision;
            return status(job, now);
        }
        if (locked(job)) return Map.of("error", "其他对话正在控制杀戮光环，未做改动。", "code", "busy",
            "remaining_seconds", remaining(now));
        // 即使上个写入者已经结束，旧查询也不能覆盖期间发生的修改、到期或管理员操作。
        if (job.auraRevision != revision) {
            return Map.of("error", "请先用 get_aura_status 核实最新状态，重新判断是否需要修改。", "code", "stale");
        }
        if ("set_aura".equals(tool) || "set_aura_preset".equals(tool)) {
            int seconds = args.get("duration_seconds").getAsInt();
            if (seconds < 0) return Map.of("error", "持续时间不能为负数。");
            try {
                rules = "set_aura_preset".equals(tool) ? AuraRules.preset(args.get("preset").getAsString())
                    : new AuraRules(args.get("auto_weapon").getAsBoolean(), args.get("switch_back").getAsBoolean(),
                        list(args, "categories"), list(args, "types"), list(args, "exclude"));
            } catch (IllegalArgumentException invalid) {
                return Map.of("error", invalid.getMessage());
            }
            decided = true;
            timedChat = seconds == 0 ? 0 : job.chatId;
            deadlineTick = GameTicks.target(now, seconds);
            revision++;
        } else if ("stop_aura".equals(tool)) {
            stop();
        } else {
            return Map.of("error", "未知的光环操作。");
        }
        writer = job;
        job.auraRevision = revision;
        return status(job, now);
    }

    private static List<String> list(JsonObject args, String key) {
        return args.getAsJsonArray(key).asList().stream().map(value -> value.getAsString()).toList();
    }

    private long remaining(long now) {
        return timedChat == 0 ? 0 : Math.ceilDiv(deadlineTick - now, GameTicks.PER_SECOND);
    }

    private Map<String, Object> status(KikoJob<?> job, long now) {
        var result = new LinkedHashMap<String, Object>();
        result.put("status", !decided ? "unset" : rules == null ? "off" : timedChat == 0 ? "continuous" : "timed");
        result.put("revision", revision);
        result.put("can_modify", !locked(job));
        result.put("tracked_attackers", attackers.size());
        if (timedChat != 0) {
            result.put("remaining_ticks", deadlineTick - now);
            result.put("remaining_seconds", remaining(now));
        }
        if (rules != null) result.put("rules", rules);
        result.put("summary", describe(now));
        return result;
    }

    String describe() {
        long now = gameClock.getAsLong();
        expire(now);
        return describe(now);
    }

    private String describe(long now) {
        if (!decided) return "杀戮光环尚未设置。";
        if (rules == null) return "杀戮光环已关闭。";
        var mode = "杀戮光环" + (timedChat == 0 ? "持续开启" : " · " + GameTicks.remaining(deadlineTick, now));
        if (rules.equals(AuraRules.DEFENSE)) return mode + " · 主动防御 · 怪物，排除已命名、乘客和未激怒的中立生物 · 自动换剑并切回";
        if (rules.equals(AuraRules.RETALIATE)) return mode + " · 主动反击 · 已记录 " + attackers.size() + " 个伤害来源 · 自动换剑并切回";
        return mode + " · 分类 " + rules.categories() + " · 类型 " + rules.types() + " · 排除 " + rules.exclude()
            + " · " + (!rules.auto_weapon() ? "使用主手" : rules.switch_back() ? "自动换武器并切回" : "自动换武器");
    }
}
