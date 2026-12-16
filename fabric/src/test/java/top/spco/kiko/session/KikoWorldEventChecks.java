package top.spco.kiko.session;

import static top.spco.kiko.KikoChecks.AI;
import static top.spco.kiko.KikoChecks.result;

import com.google.gson.JsonArray;
import com.google.gson.JsonParser;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import top.spco.kiko.KikoPlayer;
import top.spco.kiko.ai.KikoAgent;
import top.spco.kiko.config.EventSubscriptions;
import top.spco.kiko.tool.KikoTools;
import top.spco.kiko.tool.SkillCatalog;

public final class KikoWorldEventChecks {
    private static final String TOOL = "manage_event_subscriptions";

    public static void check(Path memory) throws Exception {
        var defaults = EventSubscriptions.DEFAULT;
        assert defaults.attack() && defaults.hunger().equals("below") && defaults.threshold() == 15;
        for (int previous = 0; previous <= 20; previous++) {
            for (int current = 0; current <= 20; current++) {
                assert defaults.notifyHunger(previous, current) == (previous >= 15 && current < 15);
                assert defaults.update("hunger_any", 0).notifyHunger(previous, current) == (current < previous);
                assert !defaults.update("hunger_off", 0).notifyHunger(previous, current);
            }
        }
        for (int invalid : List.of(-1, 0, 21)) {
            try {
                defaults.update("hunger_below", invalid);
                throw new AssertionError("invalid threshold " + invalid);
            } catch (IllegalArgumentException expected) {
                assert expected.getMessage().contains("阈值");
            }
        }
        var rules = defaults.update("attack_off", 0).update("hunger_below", 10);
        assert !rules.attack() && rules.notifyHunger(10, 9) && !rules.notifyHunger(11, 10);
        var events = new KikoWorldEvents();
        events.foodLevel(12);
        events.foodLevel(11);
        events.foodLevel(15);
        assert events.poll(0) == null;
        events.foodLevel(14);
        events.foodLevel(13);
        events.foodLevel(18);
        events.foodLevel(7);
        var drops = batch(events.poll(1));
        assert drops.size() == 2;
        assert drops.get(0).getAsJsonObject().get("previousFoodLevel").getAsInt() == 15;
        assert drops.get(1).getAsJsonObject().get("foodLevel").getAsInt() == 7;
        var attacker = UUID.randomUUID();
        var hit = new KikoPlayer.Attack(attacker, "minecraft:skeleton", null, 3.5f, "minecraft:arrow",
            5f, 2f, 1.5f, UUID.randomUUID(), "minecraft:arrow");
        events.attacked(hit);
        assert events.poll(2) == null;
        var received = batch(events.poll(41)).get(0).getAsJsonObject();
        assert received.get("event").getAsString().equals("attacked");
        assert received.get("occurred_at").getAsLong() > 0;
        assert received.get("attacker_uuid").getAsString().equals(attacker.toString());
        assert received.get("attacker_type").getAsString().equals("minecraft:skeleton");
        assert received.get("damage_type").getAsString().equals("minecraft:arrow");
        assert received.get("damage").getAsFloat() == 3.5f;
        events.attacked(hit);
        events.configure(rules);
        events.attacked(hit);
        events.baseline(20);
        events.foodLevel(10);
        assert events.poll(90) == null;
        events.foodLevel(9);
        events.configure(rules.update("hunger_any", 0));
        events.foodLevel(8);
        events.foodLevel(6);
        assert batch(events.poll(100)).size() == 2;
        events.reset();
        events.configure(defaults);
        events.foodLevel(9);
        assert events.poll(0) == null;
        events.foodLevel(16);
        events.foodLevel(12);
        for (int n = 0; n < 70; n++) events.attacked(hit);
        var overflow = JsonParser.parseString(events.poll(1).prompt()).getAsJsonObject();
        assert overflow.get("omitted").getAsInt() == 7;
        assert overflow.getAsJsonArray("events").get(0).getAsJsonObject().has("foodLevel");
        assert events.poll(100) == null;

        var split = new EventSubscriptions(true, "any", 15, List.of(" Execute_Command ", "execute_command"),
            List.of("send_public_chat"));
        events.configure(split);
        events.attacked(hit);
        events.foodLevel(10);
        events.attacked(hit);
        var attacks = events.poll(101);
        assert attacks.disabledTools().equals(Set.of("execute_command")) && batch(attacks).size() == 2;
        assert events.poll(102) == null;
        events.attacked(hit);
        var hunger = events.poll(141);
        assert hunger.disabledTools().equals(Set.of("send_public_chat")) && batch(hunger).size() == 1;
        assert JsonParser.parseString(hunger.prompt()).getAsJsonObject().get("public_chat_disabled").getAsBoolean();
        assert batch(hunger).get(0).getAsJsonObject().get("foodLevel").getAsInt() == 10;
        assert batch(events.poll(181)).size() == 1;
        assert events.poll(221) == null;
        events.configure(defaults);
        events.foodLevel(20);
        events.foodLevel(11);
        events.attacked(hit);
        var combined = events.poll(222);
        assert combined.disabledTools().isEmpty() && batch(combined).size() == 2;

        KikoTools.LiveTool live = (name, args) -> Map.of("name", name, "args", args);
        var job = new KikoJob<>(KikoWorldEvents.OWNER, "{}", null, KikoJob.Kind.WORLD_EVENT);
        job.startWork = () -> {};
        String args = "{\"action\":\"hunger_below\",\"threshold\":10}";
        try (var primary = new KikoTools(memory, AI, live, true, null);
             var event = KikoTools.forWorldEvents(memory, AI, live, null, job.disabledTools);
             var research = new KikoTools(memory, AI, live, false);
             var worker = KikoTools.forWorker(memory, AI, live, SkillCatalog.load(null), "Kiko_test");
             var external = KikoTools.forExternalCaller(memory, AI, live, null)) {
            for (var tools : List.of(primary, event)) {
                assert result(tools.call(TOOL, args)).get("name").getAsString().equals(TOOL);
                assert result(tools.call(TOOL, args.replace("10", "21"))).has("error");
                assert result(tools.call(TOOL, args.replace("hunger_below", "other"))).has("error");
            }
            for (var denied : List.of(research, worker, external))
                assert result(denied.call(TOOL, args)).has("error");
            var allowed = event.definitions(job).stream().map(d -> d.get("name").getAsString()).collect(Collectors.toSet());
            assert primary.definitions(job).stream().allMatch(d -> allowed.contains(d.get("name").getAsString()));
            assert allowed.containsAll(Set.of(TOOL, "get_kiko_status", "send_public_chat", "kiko_walk_to",
                "consume_item", "manage_special_slot", "execute_command"));
            assert !result(event.call("execute_command", "{\"command\":\"list\"}", job)).has("error");
            assert !result(event.call("send_public_chat", "{\"message\":\"怎么啦？\"}", job)).has("error");
            assert result(event.call("send_public_chat", "{\"message\":\"  \"}", job)).has("error");
            assert result(event.call("get_kiko_status", "{}")).getAsJsonObject("args").get("name").getAsString().equals("Kiko");
            var body = KikoAgent.request(AI.defaultModel(), AI, event, job, new JsonArray(), true, 10);
            assert body.getAsJsonArray("tools").toString().contains("\"name\":\"manage_kiko\"");
            assert body.getAsJsonArray("tools").toString().contains("\"type\":\"web_search\"");
            assert body.get("instructions").getAsString().contains("send_public_chat");
            var disabled = Set.of("send_public_chat", "consume_item", "execute_command", "read_chat", "parallel_research",
                "dispatch_workers", "web_search", "manage_kiko", "escalate_task", TOOL);
            var blocked = new KikoJob<>(KikoWorldEvents.OWNER, "{}", null, KikoJob.Kind.WORLD_EVENT, false, disabled);
            blocked.startWork = () -> {};
            try (var limited = KikoTools.forWorldEvents(memory, AI, live, null, blocked.disabledTools)) {
                limited.enableChatReading(live);
                limited.enableResearch(live);
                limited.enableWorkers(3, live);
                limited.enableModelRouting(AI);
                var unlocked = result(limited.call("enable_toolset", "{\"toolsets\":[\"logistics_action\"]}"));
                assert unlocked.toString().contains("kiko_walk_to") && !unlocked.toString().contains("consume_item");
                var filtered = KikoAgent.request(AI.defaultModel(), AI, limited, blocked, new JsonArray(), true, 10);
                String defs = filtered.getAsJsonArray("tools").toString();
                for (var name : disabled) {
                    assert !defs.contains("\"name\":\"" + name + "\"") : name;
                    assert !defs.contains("(" + name + ")") : name;
                    assert limited.definitions(blocked).stream().noneMatch(d -> d.get("name").getAsString().equals(name));
                }
                assert !defs.contains("\"type\":\"web_search\"");
                assert result(limited.call("send_public_chat", "{\"message\":\"test\"}", blocked)).has("error");
                assert result(limited.call("consume_item", "{\"slot\":1,\"item\":\"minecraft:bread\"}", blocked)).has("error");
                assert result(limited.call(TOOL, args, blocked)).has("error");
                assert result(limited.call("execute_command", "{\"command\":\"list\"}", blocked)).has("error");
            }
            assert !result(primary.call(TOOL, args)).has("error");
            assert !result(event.call("send_public_chat", "{\"message\":\"仍然可以发言\"}", job)).has("error");
        }
    }

    private static JsonArray batch(KikoWorldEvents.Batch payload) {
        return JsonParser.parseString(payload.prompt()).getAsJsonObject().getAsJsonArray("events");
    }
}
