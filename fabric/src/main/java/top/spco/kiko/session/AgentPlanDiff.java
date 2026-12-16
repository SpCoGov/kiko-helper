package top.spco.kiko.session;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.*;

import static top.spco.kiko.session.AgentStore.*;
import static top.spco.kiko.session.AgentTaskState.*;

/**
 * 对比一个父任务下的新旧依赖图，仅处理输入快照，不访问数据库。保留的节点沿用原编号，新增节点由 {@link AgentPlans#install} 分配编号。
 *
 * @param additions 按提交顺序排列的待创建节点，包括需要替换的节点
 * @param retained 保留的节点代号到原任务编号的映射
 * @param completed 已完成节点的代号集合，用于判断新增分支能否立即执行
 */
record AgentPlanDiff(Map<String, Node> additions, Map<String, Long> retained, Set<String> completed) {
    /** 同一父任务下已完成与待执行的计划项数量上限。 */
    private static final int MAX_SIBLINGS = 16;

    /**
     * 校验后的单个计划节点。前置关系以同层代号表示，安装计划时再解析为任务编号。
     *
     * @param key 同层唯一代号
     * @param title 子任务标题
     * @param goal 具体目标
     * @param acceptance 验收说明
     * @param fallback 失败时的可选替代方案
     * @param checks 已规范化的验收规则数组文本
     * @param requires 不含重复项和自身的前置代号列表
     */
    record Node(String key, String title, String goal, String acceptance, String fallback, String checks,
                        List<String> requires) {}

    /**
     * 解析一个节点并检查代号、文本长度、验收规则和直接依赖。跨节点检查留给 {@link #checkAcyclic}。
     *
     * @param raw 请求中的单个节点对象
     * @return 包含只读依赖列表的节点定义
     * @throws IllegalArgumentException 字段或依赖列表无效，或节点依赖自身
     */
    private static Node parse(JsonObject raw) {
        String key = field(raw, "key", 40, true);
        require(key.matches("[\\p{L}\\p{N}_-]+"), "子任务代号只允许文字、数字、下划线和连字符。");
        String title = field(raw, "title", 120, true);
        String goal = field(raw, "goal", 1000, true);
        String acceptance = field(raw, "acceptance", 500, true);
        String fallback = field(raw, "fallback", 500, false);
        String checks = AgentRules.parse(raw, "checks", false).toString();
        var deps = new LinkedHashSet<String>();
        if (raw.has("depends_on")) {
            if (!(raw.get("depends_on") instanceof JsonArray a) || a.size() > MAX_SIBLINGS)
                throw new IllegalArgumentException("请用代号列表填写依赖。");
            for (var item : a) {
                if (!item.isJsonPrimitive() || !item.getAsJsonPrimitive().isString()) throw new IllegalArgumentException("依赖应为代号。");
                String dep = item.getAsString().strip();
                require(!dep.equals(key), "子任务不能依赖自身。");
                require(deps.add(dep), "重复的依赖 " + dep);
            }
        }
        return new Node(key, title, goal, acceptance, fallback, checks, List.copyOf(deps));
    }

    /**
     * 从已完成节点出发逐轮消除已满足的前置条件，检查整组依赖是否存在缺失引用或循环。
     *
     * @param nodes 待执行的节点，按代号索引
     * @param completed 原计划已完成的节点代号
     * @throws IllegalArgumentException 引用不存在的代号，或依赖图含环
     */
    private static void checkAcyclic(Map<String, Node> nodes, Set<String> completed) {
        var satisfied = new HashSet<>(completed);
        var left = new ArrayList<>(nodes.values());
        for (var n : left) for (String dep : n.requires)
            require(satisfied.contains(dep) || nodes.containsKey(dep), "不存在前置任务 " + dep);
        while (!left.isEmpty()) {
            boolean progress = left.removeIf(n -> {
                if (!satisfied.containsAll(n.requires)) return false;
                satisfied.add(n.key);
                return true;
            });
            if (!progress) throw new IllegalArgumentException("前置任务存在循环依赖，请检查 " + left.getFirst().key + " 等子任务。");
        }
    }

    /**
     * 比较现有任务和同代号的新节点。依赖按集合判断，调整排列顺序不会使分支失效。
     *
     * @param old 当前计划中的子任务行
     * @param n 新提交的节点
     * @param previous 原计划的前置代号集合
     * @return 执行内容、规则、替代方案和直接依赖全部相同时为真
     */
    private static boolean sameNode(JsonObject old, Node n, Set<String> previous) {
        return str(old, "title").equals(n.title) && str(old, "goal").equals(n.goal)
            && str(old, "acceptance").equals(n.acceptance) && str(old, "checks").equals(n.checks)
            && str(old, "fallback").equals(n.fallback) && previous.equals(new HashSet<>(n.requires));
    }

    /**
     * 先保留已完成节点，再沿前置关系保留内容与依赖链均未变化的分支。
     * <p>失败后自动重排必须调整目标、替代方案或依赖。需要重建的前置节点会使依赖它的后续分支一并重建。
     *
     * @param request 包含 {@code nodes} 数组的计划请求
     * @param original 同一父任务下未归档的原始子任务行
     * @param edges 原计划的节点代号与前置代号对
     * @param automatic 是否由后台执行者发起
     * @return 保留项、新建项和已完成代号组成的计划差异
     * @throws IllegalArgumentException 计划超限、重复、依赖无效、覆盖已完成工作或原样重试失败分支
     */
    static AgentPlanDiff compare(JsonObject request, JsonArray original, JsonArray edges, boolean automatic) {
        if (!(request.get("nodes") instanceof JsonArray list) || list.isEmpty() || list.size() > MAX_SIBLINGS)
            throw new IllegalArgumentException("每层计划需要 1 到 " + MAX_SIBLINGS + " 个子任务。");
        var nodes = new LinkedHashMap<String, Node>();
        var ids = new LinkedHashMap<String, Long>();
        var completed = new HashMap<String, JsonObject>();
        var unfinished = new HashMap<String, JsonObject>();
        var priorDeps = new HashMap<String, Set<String>>();
        for (var ref : edges) {
            var edge = ref.getAsJsonObject();
            priorDeps.computeIfAbsent(str(edge, "node_key"), k -> new HashSet<>()).add(str(edge, "prerequisite"));
        }
        for (var e : original) {
            var previous = e.getAsJsonObject();
            String key = str(previous, "node_key");
            if (of(previous) == COMPLETED) {
                completed.put(key, previous);
                ids.put(key, num(previous, "id"));
            }
            else unfinished.put(key, previous);
        }
        var submitted = new HashSet<String>();
        for (var e : list) {
            if (!e.isJsonObject()) throw new IllegalArgumentException("计划项格式无效。");
            var n = parse(e.getAsJsonObject());
            require(submitted.add(n.key), "代号重复 " + n.key);
            var old = completed.get(n.key);
            if (old != null) {
                require(str(old, "goal").equals(n.goal) && str(old, "title").equals(n.title)
                    && str(old, "acceptance").equals(n.acceptance) && str(old, "checks").equals(n.checks),
                    "已经完成的 " + n.key + " 不可改写，补充工作请使用新代号。");
                continue;
            }
            var prior = unfinished.get(n.key);
            if (automatic && prior != null && of(prior) == FAILED)
                require(!n.goal.equals(str(prior, "goal")) || !n.fallback.equals(str(prior, "fallback"))
                    || !priorDeps.getOrDefault(n.key, Set.of()).equals(new HashSet<>(n.requires)),
                    "失败后请调整方案，不能原样重复 " + n.key);
            nodes.put(n.key, n);
        }
        require(!nodes.isEmpty(), "请至少提供一个待执行的子任务。");
        require(nodes.size() + ids.size() <= MAX_SIBLINGS, "已完成和新增节点合计超出上限。");
        checkAcyclic(nodes, completed.keySet());
        // 只替换有改动的部分。当前置链不变时保留子树、现场读数、正在等待的条件和原任务编号。
        boolean kept;
        do {
            kept = nodes.values().removeIf(n -> {
                var old = unfinished.get(n.key);
                if (old == null || Set.of(FAILED, CANCELLED).contains(of(old))
                    || !ids.keySet().containsAll(n.requires) || !sameNode(old, n, priorDeps.getOrDefault(n.key, Set.of()))) return false;
                ids.put(n.key, num(old, "id"));
                return true;
            });
        } while (kept && !nodes.isEmpty());
        return new AgentPlanDiff(Collections.unmodifiableMap(nodes), Collections.unmodifiableMap(ids),
            Set.copyOf(completed.keySet()));
    }
}
