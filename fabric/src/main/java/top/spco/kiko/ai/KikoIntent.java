package top.spco.kiko.ai;

import top.spco.kiko.config.KikoAiConfig;
import top.spco.kiko.config.KikoTelemetry;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 玩家消息意图识别与会话控制动作（{@code manage_kiko}）解析器。
 *
 * <p>在空闲首轮识别显式管理命令，并在后台已有运行中任务时对玩家发来的新消息进行中途补充（{@code STEER}）、
 * 进度查询（{@code PROGRESS}）、取消（{@code CANCEL}）与新任务排队（{@code ASK}）分流。
 */
public record KikoIntent(Action action, String argument, long number) {
    public enum Action {
        ASK, STEER, OFF_TOPIC, PROGRESS, QUEUE, CANCEL, HISTORY, TRANSCRIPT, DELETE, NEW, RESUME, MODEL, COMPACT, CONTEXT,
        SCOREBOARD, SKILL_LIST, SKILL_RELOAD, SKILL_ENABLE, SKILL_DISABLE, SKILL_DELETE, SKILL_SCOPE, START, STOP, SPAWNPOINT
    }

    public static final String TOOL = "manage_kiko";

    public static boolean mentionsKiko(String text) {
        return text.contains("麦泽") || text.toLowerCase(Locale.ROOT).contains("kiko");
    }

    public static boolean isAllowedForExternal(Action action, boolean canManageSkills) {
        if (action == null) return false;
        return switch (action) {
            case START, STOP, SPAWNPOINT, SCOREBOARD -> false;
            case SKILL_RELOAD, SKILL_ENABLE, SKILL_DISABLE, SKILL_DELETE, SKILL_SCOPE -> canManageSkills;
            default -> true;
        };
    }

    public static JsonObject definition(boolean busy) {
        var actions = Arrays.stream(Action.values())
            .filter(a -> a != Action.OFF_TOPIC && a != Action.SKILL_LIST && a != Action.SKILL_DELETE && a != Action.SKILL_SCOPE && a != Action.MODEL
                && (busy || (a != Action.ASK && a != Action.STEER && a != Action.PROGRESS && a != Action.QUEUE && a != Action.CANCEL)))
            .map(Enum::name).toList();
        var fields = Map.of(
            "action", Map.of("type", "string", "enum", actions),
            "argument", Map.of("type", "string", "description", "历史搜索词、Skill 名称、侧栏选项（gold/blue/pink/green/on/off，普通切换留空）、或玩家给的出生点三坐标；其余动作留空。"),
            "number", Map.of("type", "integer", "minimum", 0, "description", "玩家指定的对话编号、待办序号或页码；省略填 0。"));
        String modeNote = busy
            ? "PROGRESS 查看任务进度，QUEUE 查看待办，CANCEL 取消自己的任务和待办。"
                + "分清中途补话、问进度、取消与新任务：玩家在任务进行中补充一句、纠正、限定条件或回答提问，默认选 STEER 调整当前任务；问进度选 PROGRESS（简短汇报后继续当前任务）；只有明确取消才选 CANCEL；与当前任务无关的独立新问题、待办或闲聊选 ASK。"
            : "注意：当前处于空闲状态（后台没有正在运行的任务），调用此工具会立即终止本轮游戏操作。若玩家说「继续」「接着做」「继续/重新创建刚才的任务」、询问刚才的任务为什么停了或有没有在运行，或提出任何游戏内操作请求，绝对不要调用此工具（NEW 仅限开启空白新会话，RESUME 仅限按编号切换旧历史会话，绝不用于继续未完成的游戏任务），请直接结合对话记录调用游戏工具核实并继续执行！";
        return OpenAi.JSON.toJsonTree(Map.of("type", "function", "name", TOOL, "strict", true,
            "description", """
                仅在玩家明确要求执行会话切换、界面侧栏或系统设置命令时使用。询问用法、了解状态、询问模型、引用、否定、闲聊、继续上一轮未完成的任务或普通游戏内请求不表示管理操作，不要调用此工具，直接在对话中自然回答或调用游戏工具执行。
                SCOREBOARD 切换自己的侧栏或设置侧栏颜色（gold/blue/pink/green/on/off）。
                NEW 开启全新的空白对话会话，RESUME 按对话编号恢复旧会话或列出历史会话，HISTORY 搜索历史对话，TRANSCRIPT 查看当前文字记录，DELETE 只在玩家明确要求删除具体对话编号时使用。
                COMPACT 手动压缩当前对话，CONTEXT 查看上下文窗口，SKILL_RELOAD/SKILL_ENABLE/SKILL_DISABLE 重载或启停技能（若玩家询问有哪些技能、或要求创建/修改/删除技能内容，不要调用此工具，直接自然回答或调用技能工具处理）。
                START/STOP 是管理员明确要求启停整个麦泽服务。SPAWNPOINT 设置麦泽出生点，此处用空参数，指定位置则传三坐标。
                """ + modeNote,
            "parameters", Map.of("type", "object", "additionalProperties", false, "properties", fields,
                "required", List.of("action", "argument", "number")))).getAsJsonObject();
    }

    public static KikoIntent parse(JsonObject call, boolean busy) throws IOException {
        try {
            if (!TOOL.equals(call.get("name").getAsString())) throw new IllegalArgumentException();
            var args = JsonParser.parseString(call.get("arguments").getAsString()).getAsJsonObject();
            if (!args.keySet().equals(Set.of("action", "argument", "number"))
                || !args.getAsJsonPrimitive("action").isString() || !args.getAsJsonPrimitive("argument").isString()
                || !args.getAsJsonPrimitive("number").isNumber()) throw new IllegalArgumentException();
            var action = Action.valueOf(args.get("action").getAsString());
            String argument = args.get("argument").getAsString();
            long number = args.get("number").getAsBigDecimal().longValueExact();
            if (action == Action.MODEL || action == Action.OFF_TOPIC || action == Action.SKILL_LIST) {
                throw new IOException("模型没有给出有效的任务操作：不支持玩家切换模型，询问模型、技能功能或闲聊话题请直接用自然语言回答，不要调用 manage_kiko。");
            }
            if (!busy && (action == Action.PROGRESS || action == Action.QUEUE || action == Action.CANCEL)) {
                throw new IOException("当前处于空闲状态，没有正在执行的后台任务。请不要调用 manage_kiko 查询进度、待办或取消；请直接结合上文记录和游戏工具核实状态，回复玩家或继续执行任务。");
            }
            if (number < 0 || argument.length() > 256 || (!busy && (action == Action.ASK || action == Action.STEER))
                || (action == Action.DELETE && number == 0)
                || (action == Action.SKILL_DELETE && argument.isBlank())
                || ((action == Action.QUEUE || action == Action.TRANSCRIPT) && number > Integer.MAX_VALUE))
                throw new IllegalArgumentException();
            if ((action == Action.QUEUE || action == Action.TRANSCRIPT) && number == 0) number = 1;
            return new KikoIntent(action, argument, number);
        } catch (RuntimeException invalid) {
            throw new IOException("模型没有给出有效的任务操作，请再说明一下。", invalid);
        }
    }

    public static KikoIntent whileBusy(String message, String task, String progress, KikoAiConfig config, OpenAi.Transport transport)
        throws IOException, InterruptedException {
        return whileBusy(message, task, progress, config, transport, null);
    }

    public static KikoIntent whileBusy(String message, String task, String progress, KikoAiConfig config,
                                OpenAi.Transport transport, KikoTelemetry telemetry)
        throws IOException, InterruptedException {
        var intentTelemetry = telemetry == null ? null : telemetry.withSource("intent");
        String instructions = KikoAgent.SCOPE + "\n你在为 Minecraft 玩家分流发给麦泽的新消息。结合当前任务和状态理解指代，分清中途补话、问进度和取消："
            + "玩家在任务进行中补充一句，默认选 STEER 调整当前任务；问进度选 PROGRESS（简短回答后继续做）；只有玩家明确取消，或者新目标和旧目标冲突，才选 CANCEL 或换任务（不冲突的独立新问题、待办或闲聊选 ASK 排队由主对话回复）。"
            + "不支持玩家手动切换或指定模型；若玩家询问模型或提到模型问题，按当前语境选 STEER 或 ASK 交由主对话自然回答。"
            + "直接调用 manage_kiko 工具报告决定，不要只输出普通文本；ASK 和 STEER 会使用玩家的整句原文，不必复述。涉及删除、取消或修改设置时，只接受玩家明确要求的动作。";
        String userPayload = OpenAi.JSON.toJson(Map.of("当前任务", task, "任务状态", progress, "玩家的新消息", message));
        var toolDef = List.of(definition(true));
        var body = OpenAi.JSON.toJsonTree(Map.of("model", config.defaultModel(), "store", false,
            "instructions", instructions,
            "input", userPayload,
            "tools", toolDef, "tool_choice", "required", "parallel_tool_calls", false)).getAsJsonObject();
        if (config.maxOutputTokens() > 0) {
            body.addProperty("max_output_tokens", config.maxOutputTokens());
        }
        var client = new ContextCompression(config.defaultModel(), config, transport, intentTelemetry, "intent");
        JsonObject response;
        try {
            response = client.post("responses", body, "理解新消息");
        } catch (OpenAi.HttpStatusException httpFailure) {
            if (httpFailure.status != 400) throw httpFailure;
            // 部分强制开启上游推理或仅接受消息数组输入的网关会对 tool_choice="required" 或纯字符串 input 返回 HTTP 400，此处降级重试。
            var compatBody = OpenAi.JSON.toJsonTree(Map.of(
                "model", config.defaultModel(),
                "store", false,
                "instructions", instructions,
                "input", List.of(Map.of("role", "user", "content", userPayload)),
                "include", List.of("reasoning.encrypted_content"),
                "tools", toolDef,
                "parallel_tool_calls", false
            )).getAsJsonObject();
            if (config.maxOutputTokens() > 0) {
                compatBody.addProperty("max_output_tokens", config.maxOutputTokens());
            }
            response = client.post("responses", compatBody, "理解新消息");
        }
        KikoIntent intent = null;
        String acceptedArgs = "";
        if (response.get("status") instanceof JsonPrimitive st && "completed".equals(st.getAsString())
            && response.get("output") instanceof JsonArray outputArr) {
            for (var entry : outputArr) {
                var item = entry.getAsJsonObject();
                if (!"function_call".equals(item.get("type").getAsString())) continue;
                String rawArgs = item.has("arguments") && item.get("arguments").isJsonPrimitive()
                    ? item.get("arguments").getAsString() : "";
                if (intent != null) {
                    if (intentTelemetry != null) {
                        intentTelemetry.recordTool(config.defaultModel(), TOOL, "error", 0, rawArgs,
                            "{\"error\":\"模型为同一条消息选择了多个操作。\"}");
                    }
                    throw new IOException("模型为同一条消息选择了多个操作。");
                }
                try {
                    intent = parse(item, true);
                    acceptedArgs = rawArgs;
                } catch (IOException invalid) {
                    if (intentTelemetry != null) {
                        intentTelemetry.recordTool(config.defaultModel(), TOOL, "error", 0, rawArgs,
                            OpenAi.JSON.toJson(Map.of("error", invalid.getMessage())));
                    }
                    throw invalid;
                }
            }
        }
        if (intent == null) throw new IOException("模型没有判断出这条消息要怎样处理。");
        if (intentTelemetry != null) {
            intentTelemetry.recordTool(config.defaultModel(), TOOL, "ok", 0, acceptedArgs, OpenAi.JSON.toJson(intent));
        }
        return intent;
    }
}
