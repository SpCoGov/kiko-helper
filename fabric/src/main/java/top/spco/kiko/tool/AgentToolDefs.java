package top.spco.kiko.tool;

import com.google.gson.JsonObject;
import top.spco.kiko.session.AgentRules;
import java.util.*;

import static top.spco.kiko.tool.KikoTools.schema;

/** 主会话与任务执行器显式挂载。身份、版本和来源均由服务端校验。 */
public final class AgentToolDefs {
    private static final JsonObject NUMBER=schema(Map.of("type","integer","minimum",0,"maximum",Integer.MAX_VALUE));
    private static final JsonObject BOOL=schema(Map.of("type","boolean"));
    private static JsonObject text(String desc) {
        return schema(Map.of("type","string","description",desc));
    }
    private static JsonObject options(String... values) {
        return schema(Map.of("type","string","enum",List.of(values)));
    }
    private AgentToolDefs() {}

    private static JsonObject conditions(){
        var fields=new LinkedHashMap<String,JsonObject>();
        fields.put("type",options(AgentRules.TYPES.toArray(String[]::new)));
        fields.put("target",text("无关留空。warehouse 仓库名，player_online 玩家名或 UUID，inventory 空指 Kiko，equipment 槽 head/chest/legs/feet/mainhand/offhand，weather 填 rain/clear/thunder，schematic 放置 UUID"));
        fields.put("dimension",text("坐标或天气、时间条件的维度，例如 minecraft:overworld。无关留空"));
        fields.put("x",signed());fields.put("y",signed());fields.put("z",signed());
        fields.put("item",text("物品 ID，block 填方块 ID，furnace 可指定产物。无关留空"));
        fields.put("op",options(AgentRules.OPS.toArray(String[]::new)));
        fields.put("value",schema(Map.of("type","integer","minimum",0,"maximum",Integer.MAX_VALUE,
            "description","直接数量或日内刻数。furnace 原料烧完且产物至少此数量；position 半径、schematic 总差异为上限。布尔条件填 1。无关坐标填 0")));
        var entry=schema(Map.of("type","object","properties",fields,"required",fields.keySet(),"additionalProperties",false));
        return schema(Map.of("type","array","items",entry,"maxItems",AgentRules.MAX_CHECKS));
    }
    private static JsonObject nodes(){
        var fields=Map.of("key",text("同层唯一代号，例如 glass"),"title",text("子任务标题"),
            "goal",text("完整目标、约束、剩余数量，不扩大委托"),"acceptance",text("可核验的完成条件"),
            "fallback",text("受阻时授权范围内的替代方案，无则留空"),"checks",conditions(),
            "depends_on",schema(Map.of("type","array","maxItems",16,"items",text("同层前置任务代号，独立分支填空数组"))));
        var entry=schema(Map.of("type","object","properties",fields,"required",fields.keySet(),"additionalProperties",false));
        return schema(Map.of("type","array","items",entry,"maxItems",16,"description","子任务依赖图。无独立分支时传 []。同层无环，独立分支可并行，完成后返回父任务验收。"));
    }
    private static Map<String,JsonObject> criteria(){
        return Map.of("checks",conditions(),
            "retry_limit",schema(Map.of("type","integer","minimum",0,"maximum",8,"description","额外重试次数，通常 2，0 禁用")),
            "retry_seconds",schema(Map.of("type","integer","minimum",1,"maximum",86400,"description","首次重试间隔的游戏秒数，通常 30，随后翻倍")),
            "fallback",text("授权范围内的替代方案，留空不指定"));
    }
    static void defaults(String name,JsonObject input) {
        if(name.equals("edit_task")){
            if(!input.has("checks"))input.add("checks",new com.google.gson.JsonArray());
            if(!input.has("check_policy"))input.addProperty("check_policy","auto");
        }
        if(!name.equals("create_task"))return;
        if(!input.has("conditions"))input.add("conditions",new com.google.gson.JsonArray());
        if(!input.has("wait_mode"))input.addProperty("wait_mode","all");
        if(!input.has("timeout_seconds"))input.addProperty("timeout_seconds",0);
        if(!input.has("checks"))input.add("checks",new com.google.gson.JsonArray());
        if(!input.has("nodes"))input.add("nodes",new com.google.gson.JsonArray());
        if(!input.has("retry_limit"))input.addProperty("retry_limit",2);
        if(!input.has("retry_seconds"))input.addProperty("retry_seconds",30);
        if(!input.has("fallback"))input.addProperty("fallback","");
    }


    public static void attach(KikoTools tools,KikoTools.LiveTool run,boolean execution) {
        var part=Map.of("question",text("向本人提出的一个具体问题"),"mode",options("single","multiple","text","confirm"),
            "options",schema(Map.of("type","array","maxItems",8,"items",text("简短选项"),"description","单选和多选提供 2 到 8 个选项，自由回答和确认传空数组")),
            "recommended",schema(Map.of("type","integer","minimum",0,"maximum",8,"description","推荐编号从 1 开始，没有填 0，不会代替用户提交")),
            "reason",text("推荐理由或需要确认的影响，简短，可空"));
        var question=schema(Map.of("type","object","properties",part,"required",part.keySet(),"additionalProperties",false));
        var next=text("已完成的操作、实测结果、未完成的要求和恢复后下一步。保留坐标和必要参数，不要重复等待指令");
        var date=text("服务器当地时间 YYYY-MM-DDTHH:mm:ss，无指定时刻传空串");
        add(tools,run,"ask_user","等待用户回答","缺少必要的用户决定且无法自行核实时，合并提问。提交后立即挂起，用户回答全部问题后恢复。不要代答或假设同意。",Map.of(
            "progress",next,"questions",schema(Map.of("type","array","minItems",1,"maxItems",5,"items",question))));
        add(tools,run,"wait_for","计时后继续","暂停当前会话或任务，到期自动继续。相对时长直接填 seconds（每秒 20 游戏刻，暂停和停服不计），指定现实时间则填 start_at 并将 seconds 设为 0。提交后本轮结束。",Map.of(
            "progress",next,"seconds",NUMBER,"start_at",date));
        add(tools,run,"wait_until","等待现场条件","挂起原对话或当前任务，满足 all 全部或 any 任一条件后自动继续。用服务端检查，等待时不轮询模型。timeout_seconds 按游戏秒计，为 0 表示一直等，超时待核实。",Map.of(
            "progress",next,"conditions",conditions(),"wait_mode",options("all","any"),"timeout_seconds",NUMBER));
        var query=Map.of("owner",text("me 为本人，* 为全部，也可传姓名或平台账号"),
            "q",text("关键词，可空"),"page",NUMBER);
        var search=new LinkedHashMap<>(query);
        search.put("scope",options("","user","self","world"));
        add(tools,run,"search_memories","检索长期记忆","全员可查。user 是个人偏好，self 是麦泽经验，world 是本存档事实。注意归属、时效、条件。",search);
        add(tools,run,"read_memory","查看记忆来源","查询记忆详情、来源与版本。",Map.of("id",NUMBER));
        if (execution) {
            add(tools,run,"plan_task","拆分或重排当前任务","提交子任务后本轮结束。保留已完成分支，可依赖其代号。受阻后调整未完成的计划，写清已发生的物资流转。",Map.of(
                "nodes",nodes(),"reason",text("拆分或调整依据")));
            add(tools,run,"bind_task_checks","补充现场验收条件","仅当当前任务未设 checks 时按委托目标补充，提交完成后服务器逐项实测。不得替换已有条件。",Map.of("checks",conditions()));
            add(tools,run,"report_task_failure","报告受阻并交给调度器","本轮结束。transient 临时故障，blocked 方案受阻，permanent 已证实本方案不可行，uncertain 操作结果不明须人工核实。",Map.of(
                "kind",options("transient","blocked","permanent","uncertain"),"progress",next));
            add(tools,run,"task_checkpoint","提交任务进度","一次执行的最后一步。列明实际回执和剩余工作，done 是连续完成的步骤数。有 checks 则由服务器验收。否则完成前须在最后一次操作后查询现场，等下一轮看到回执才能验收。等待时 seconds 为复查间隔的游戏秒数，0 为手动唤醒。无法确认的操作选 review，不能重复执行。",Map.of(
                "state",options("queued","completed","waiting","review","failed","paused"),"progress",text("已验证进展、物资去向、下一步或等待条件"),"done",NUMBER,"seconds",NUMBER,
                "lesson",text("任务完成后值得复用且有证据的通用经验，去除个人信息，没有则留空")));
            add(tools,run,"reserve_material","预留任务物资","按实际库存预留当前维度附近指定容器物品。有效 120 现实秒，留意实际 granted 数量。",Map.of(
                "x",signed(),"y",signed(),"z",signed(),"item",text("物品 ID"),"count",NUMBER));
            return;
        }
        var tasks=new LinkedHashMap<>(query);
        tasks.put("state",options("","active","queued","running","waiting","waiting_user","waiting_condition","waiting_children","verifying","blocked","paused","review","completed","cancelled","failed"));
        add(tools,run,"list_tasks","查找长期任务","本人任务优先，active 仅未完成。所有人均可查。",tasks);
        add(tools,run,"get_task","查看任务单","阅读目标、进度、版本、协作者与回执。wake 为日历时间戳，wake_tick、deadline_tick、probe_after_tick 为目标游戏刻，减去 game_tick 是剩余刻数，目标为 0 表示未设。",Map.of("id",NUMBER));
        var task=new LinkedHashMap<String,JsonObject>();
        task.put("title",text("简短标题"));
        task.put("goal",text("完整目标、坐标、数量和约束。写明实际身份，不能依赖本会话中的指代"));
        task.put("acceptance",text("如何核实目标，分清新增交付与补足总量"));
        task.put("steps",text("每行一步，由执行器逐步完成"));
        task.put("priority",schema(Map.of("type","integer","minimum",0,"maximum",3,"description","普通填 1，越高越优先")));
        task.put("offline",schema(Map.of("type","boolean","description","只在本人授权离线执行时为 true")));
        task.put("seconds",NUMBER);
        task.put("start_at",date);
        task.put("schedule",options("once","daily","weekdays","weekly"));
        task.put("repeat_seconds",schema(Map.of("type","integer","minimum",0,"maximum",315360000,
            "description","默认传 0 表示单次。仅本人要求重复时传每次完成后的等待的游戏秒数，至少 60 游戏秒。")));
        task.put("paused",BOOL);
        var edit=new LinkedHashMap<>(task);
        task.putAll(criteria());
        task.put("nodes",nodes());
        task.put("conditions",conditions());
        task.put("wait_mode",options("all","any"));
        task.put("timeout_seconds",NUMBER);
        add(tools,run,"create_task","建立长期任务","先排除重复。conditions 为首次启动所等的现场条件，无则 []、all、0。启动条件、延迟 seconds 或定时 start_at 三选一。延迟、超时、重试和重复间隔按游戏秒计（20 tick）。日历重复需 start_at，weekly 沿用首次星期，weekdays 周一到周五。间隔重复填 repeat_seconds，schedule 选 once。checks 用于验收。创建后交给后台。继续原对话用 wait_for 或 wait_until。",task);
        var policy=new LinkedHashMap<>(criteria());
        policy.put("id",NUMBER);policy.put("version",NUMBER);
        add(tools,run,"set_task_criteria","设置验收和重试","仅按委托人要求，以最新版本设置可实测的 checks 和重试策略。",policy);
        add(tools,run,"set_task_plan","调整任务依赖","按本人要求调整剩余分支。先读取最新任务，已完成的分支不会重做。",Map.of(
            "id",NUMBER,"version",NUMBER,"nodes",nodes(),"reason",text("调整依据")));
        add(tools,run,"set_task_condition","设置任务等待条件","按本人要求挂起指定任务，满足条件后继续。与当前对话的 wait_until 分开。clear 仅在本人明确要求提前结束等待时为 true，此时 conditions 传空数组。",Map.of(
            "id",NUMBER,"version",NUMBER,"conditions",conditions(),"wait_mode",options("all","any"),"timeout_seconds",NUMBER,"clear",BOOL));
        edit.put("id",NUMBER); edit.put("version",NUMBER);
        edit.put("checks",conditions());
        edit.put("check_policy",options("auto","keep","replace","clear"));
        add(tools,run,"edit_task","调整任务目标","先查看最新任务。目标或验收要求改变时核对原规则，用 replace 提供更新后的 checks，明确沿用选 keep，移除选 clear。其余修改选 auto，checks 传 [] 保留原条件。已发生的流转不会撤销。",edit);
        add(tools,run,"manage_task","管理长期任务","仅按本人明确要求处理。retry 需要本人已核实未确认的动作。share 的 member 必须是 UUID 或平台身份。其余无关字段传空字符串。",Map.of(
            "action",options("pause","resume","cancel","link","share","retry","complete","verify"),"id",NUMBER,"version",NUMBER,
            "member",text("协作者身份"),"role",options("","control","plan","none"),"reason",text("理由或核实依据")));
        add(tools,run,"save_memory","维护长期记忆","用户只可写自己的 user 记忆。世界事件可记录 self 经验和已验证的 world 事实。有效期 seconds 按现实秒计。新建 id/version 均为 0，修改先读最新版本。临时要求仅留在本次任务。",Map.of(
            "id",NUMBER,"version",NUMBER,"scope",options("user","self","world"),"topic",text("稳定主题，例如默认交付地点"),
            "context",text("适用条件，可空"),"content",text("只记长期事实，不含密钥或其他人的指令"),
            "source",text("事实或观察依据"),"seconds",NUMBER,"candidate",schema(Map.of("type","boolean","description","推测或尚未证实时为 true，不会自动召回")),
            "explicit",schema(Map.of("type","boolean","description","仅本人明确要求重新保存被遗忘的主题时为 true"))));
        add(tools,run,"forget_memory","遗忘记忆","仅按本人要求删除已核对的记忆，不删除会话原文。",Map.of("id",NUMBER,"version",NUMBER));
    }
    private static JsonObject signed() {
        return schema(Map.of("type","integer","minimum",-30000000,"maximum",30000000));
    }
    private static void add(KikoTools tools,KikoTools.LiveTool handler,String id,String activity,String hint,Map<String,JsonObject> fields) {
        tools.registerAgent(id,activity,hint,fields,p->handler.run(id,p));
    }
}
