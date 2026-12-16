package top.spco.kiko.session;

import com.google.gson.JsonObject;
import top.spco.kiko.ai.KikoAgent;
import top.spco.kiko.tool.KikoTools;
import top.spco.kiko.tool.SkillCatalog;
import top.spco.kiko.world.AuraRules;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static top.spco.kiko.KikoChecks.AI;
import static top.spco.kiko.KikoChecks.result;

public final class KikoAuraControlChecks {
    private static final String PRESET = """
        {"duration_seconds":15,"preset":"retaliate"}
        """;
    private static final String SET = """
        {"duration_seconds":30,"types":["cow"],"categories":["monster"],"exclude":["named","neutral"],
         "auto_weapon":true,"switch_back":true}
        """;

    private static KikoJob<String> job(long chat) {
        var job = new KikoJob<>("caller", "测试", "");
        job.chatId = chat;
        return job;
    }

    public static void check(Path memory) throws Exception {
        var ticks = new AtomicLong();
        var aura = new KikoAuraControl(ticks::get);
        var first = job(41);
        var other = job(42);
        var follow = job(41);
        var empty = new JsonObject();
        KikoTools.LiveTool live = (name, args) -> aura.call(first, name, args);
        try (var tools = new KikoTools(memory, AI, live, true, null);
             var events = KikoTools.forWorldEvents(memory, AI, live, null, Set.of());
             var blocked = KikoTools.forWorldEvents(memory, AI, live, null, Set.of("set_aura"));
             var research = new KikoTools(memory, AI, live, false, null);
             var worker = KikoTools.forWorker(memory, AI, live, SkillCatalog.load(null), "Kiko_test");
             var external = KikoTools.forExternalCaller(memory, AI, live, null)) {
            assert KikoAgent.isReadOnlyTool("get_aura_status") && !KikoAgent.isReadOnlyTool("stop_aura");
            assert !KikoAgent.isReadOnlyTool("set_aura") && !KikoEntityLease.requiresBodyLease("set_aura");
            assert !KikoAgent.isReadOnlyTool("set_aura_preset") && !KikoEntityLease.requiresBodyLease("set_aura_preset");
            for (var name : List.of("get_aura_status", "set_aura", "set_aura_preset", "stop_aura")) {
                var args = name.equals("set_aura") ? SET : name.equals("set_aura_preset") ? PRESET : "{}";
                assert events.coreDefinitions(first).stream().anyMatch(d -> d.get("name").getAsString().equals(name));
                for (var denied : List.of(research, worker, external)) assert result(denied.call(name, args)).has("error");
            }
            assert result(blocked.call("set_aura", SET)).has("error");
            assert result(blocked.call("set_aura_preset", PRESET)).has("error");
            assert result(tools.call("set_aura_preset", PRESET)).get("code").getAsString().equals("stale");
            assert result(tools.call("set_aura", SET)).get("code").getAsString().equals("stale");
            var initial = result(tools.call("get_aura_status", "{}"));
            assert initial.get("status").getAsString().equals("unset") && !initial.has("rules");
            assert result(tools.call("set_aura_preset", PRESET.replace("retaliate", "unknown"))).has("error");
            assert result(tools.call("set_aura_preset", PRESET.replace("15", "-1"))).has("error");
            for (var bad : List.of(SET.replace("30", "-1"), SET.replace("30", "1.5"),
                SET.replace("cow", "item"), SET.replace("cow", "missing_entity"), SET.replace("monster", "all"),
                SET.replace("neutral", "unknown"), SET.replace("\"cow\"", "").replace("\"monster\"", ""),
                SET.replace(",\"switch_back\":true", ""))) {
                assert result(tools.call("set_aura", bad)).has("error") : bad;
                assert aura.current() == null;
            }
            assert (boolean) aura.call(other, "get_aura_status", empty).get("can_modify");
            var on = result(tools.call("set_aura", SET));
            assert on.get("status").getAsString().equals("timed") && on.get("remaining_seconds").getAsInt() == 30;
            assert aura.current().types().equals(List.of("minecraft:cow"));
            assert aura.call(other, "stop_aura", empty).get("code").equals("busy");
            aura.finish(first, true);
            assert !(boolean) aura.call(other, "get_aura_status", empty).get("can_modify");
            assert aura.call(other, "stop_aura", empty).get("code").equals("busy");
            assert (boolean) aura.call(follow, "get_aura_status", empty).get("can_modify");
            assert on.get("remaining_ticks").getAsLong() == 600;
            ticks.set(599);
            assert aura.call(follow, "get_aura_status", empty).get("remaining_ticks").equals(1L);
            assert aura.describe().contains("0.05 游戏秒");
            assert aura.call(follow, "get_aura_status", empty).get("remaining_seconds").equals(1L);
            ticks.incrementAndGet();
            assert aura.current() == null;
            assert aura.call(follow, "stop_aura", empty).get("code").equals("stale");
            assert result(tools.call("get_aura_status", "{}")).get("status").getAsString().equals("off");
            aura.call(other, "get_aura_status", empty);
            assert result(events.call("set_aura", SET.replace("30", "0"))).get("status").getAsString().equals("continuous");
            assert aura.call(other, "stop_aura", empty).get("code").equals("busy");
            aura.finish(first, true);
            ticks.addAndGet(5L * 86400 * 20);
            assert aura.current() != null && aura.call(other, "stop_aura", empty).get("code").equals("stale");
            assert (boolean) aura.call(other, "get_aura_status", empty).get("can_modify");
            assert aura.call(other, "stop_aura", empty).get("status").equals("off");
            aura.finish(other, true);
            tools.call("get_aura_status", "{}");
            tools.call("set_aura", SET);
            aura.finish(first, false);
            assert aura.current() == null;
            tools.call("get_aura_status", "{}");
            tools.call("set_aura", SET);
            aura.stop();
            assert result(tools.call("set_aura", SET)).get("code").getAsString().equals("stale");
            aura.reset();
            assert result(tools.call("get_aura_status", "{}")).get("status").getAsString().equals("unset");
            var attacker = UUID.randomUUID();
            aura.damagedBy(attacker);
            aura.damagedBy(attacker);
            var retaliation = result(events.call("set_aura_preset", PRESET));
            assert retaliation.get("tracked_attackers").getAsInt() == 1;
            assert retaliation.getAsJsonObject("rules").get("preset").getAsString().equals("retaliate");
            assert aura.current().equals(AuraRules.RETALIATE) && aura.describe().contains("主动反击");
            assert aura.call(other, "stop_aura", empty).get("code").equals("busy");
            aura.override(AuraRules.DEFENSE);
            aura.finish(first, false);
            ticks.addAndGet(320);
            assert aura.current().equals(AuraRules.DEFENSE) && aura.describe().contains("主动防御");
            assert result(tools.call("set_aura_preset", PRESET)).get("code").getAsString().equals("stale");
            aura.stop();
            assert result(tools.call("get_aura_status", "{}")).get("tracked_attackers").getAsInt() == 1;
            aura.forget(attacker);
            var defense = result(tools.call("set_aura_preset", PRESET.replace("retaliate", "defense")));
            assert defense.get("tracked_attackers").getAsInt() == 0 && defense.get("remaining_seconds").getAsInt() == 15;
            aura.finish(first, true);
            ticks.addAndGet(300);
            assert aura.current() == null;
            aura.damagedBy(attacker);
            aura.reset();
            assert result(tools.call("get_aura_status", "{}")).get("tracked_attackers").getAsInt() == 0;
        }
    }
}
