package top.spco.kiko.ai;

import top.spco.kiko.config.KikoAiConfig;
import top.spco.kiko.config.KikoTelemetry;
import top.spco.kiko.tool.KikoTools;
import top.spco.kiko.tool.SkillCatalog;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 并行只读调查子代理调度器（{@code parallel_research} 工具）。
 *
 * <p>在虚拟线程池中同时启动两路仅挂载只读查询工具的子代理，按总限时 90 秒有序收集核查结论。
 */
public final class KikoResearch {
    private KikoResearch() {}

    public static List<String> run(JsonObject args, String model, KikoAiConfig config, KikoTools.LiveTool live, SkillCatalog catalog,
                                   Path memory, OpenAi.Transport transport)
        throws Exception {
        return run(args, model, config, live, catalog, memory, transport, null);
    }

    public static List<String> run(JsonObject args, String model, KikoAiConfig config, KikoTools.LiveTool live, SkillCatalog catalog,
                                   Path memory, OpenAi.Transport transport, KikoTelemetry telemetry)
        throws Exception {
        return run(args, model, config, live, catalog, memory, transport, telemetry, Set.of());
    }

    public static List<String> run(JsonObject args, String model, KikoAiConfig config, KikoTools.LiveTool live, SkillCatalog catalog,
                                   Path memory, OpenAi.Transport transport, KikoTelemetry telemetry, Set<String> disabledTools)
        throws Exception {
        List<String> configured = config.subagentModels();
        var subTelemetry = telemetry == null ? null : telemetry.withSource("subagent");
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            // 并行提交与按序汇总子代理结果的执行结构改编自 DevoxxGenie ParallelExploreToolExecutor (MIT)。
            List<String> queries = List.of(args.get("first").getAsString(), args.get("second").getAsString());
            List<Future<String>> futures = new ArrayList<>(queries.size());
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90);
            try {
                for (int i = 0; i < queries.size(); i++) {
                    String selected = i < configured.size() && !configured.get(i).isEmpty() ? configured.get(i) : model;
                    String query = queries.get(i);
                    futures.add(pool.submit(() -> {
                        try (var tools = new KikoTools(memory, null, live, false, catalog)) {
                            tools.disableTools(disabledTools);
                            return KikoAgent.run(query, selected, config, tools, transport, new JsonArray(),
                                null, false, subTelemetry);
                        }
                    }));
                }
                List<String> results = new ArrayList<>(queries.size());
                for (int i = 0; i < futures.size(); i++) {
                    Future<String> future = futures.get(i);
                    try {
                        results.add(future.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS));
                    } catch (TimeoutException e) {
                        future.cancel(true);
                        results.add("子代理 #" + (i + 1) + " 查询超时。");
                    } catch (CancellationException e) {
                        results.add("子代理 #" + (i + 1) + " 查询已取消。");
                    } catch (ExecutionException e) {
                        if (e.getCause() instanceof Error error) throw error;
                        results.add("子代理 #" + (i + 1) + " 查询失败。");
                    }
                }
                return results;
            } finally {
                futures.forEach(f -> f.cancel(true));
            }
        }
    }
}
