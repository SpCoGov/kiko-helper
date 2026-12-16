package top.spco.kiko.session;

import com.google.gson.*;
import java.util.*;
import java.util.regex.Pattern;
import static top.spco.kiko.session.AgentStore.*;

/** 与网页、模型共用服务端的结构校验。命令只负责把简短的人类输入转成字段。 */
final class AgentRuleCommands {
    private AgentRuleCommands(){}
    private static final Pattern TIMEOUT=Pattern.compile("\\s+--timeout\\s+(\\d+)\\s*$");
    private static final Map<String,String> OPS=Map.of(">=","gte",">","gt","=","eq","<=","lte","<","lt");

    static void rules(JsonObject args,String value,boolean wait){
        var timeout=TIMEOUT.matcher(value);
        if(wait && timeout.find()){
            args.addProperty("timeout_seconds",Long.parseLong(timeout.group(1)));
            value=value.substring(0,timeout.start());
        }
        boolean any=value.contains("||");
        if(any && (!wait || value.contains("&&")))throw new IllegalArgumentException("验收需满足全部条件。等待时不能混用 && 和 ||。");
        var all=new JsonArray();
        for(String expr:value.split(any?"\\|\\|":"&&",-1))all.add(rule(expr.strip()));
        String key=wait?"conditions":"checks";
        if(wait)args.addProperty("wait_mode",any?"any":"all");
        args.add(key,all);
        AgentRules.parse(args,key,true);
    }

    private static JsonObject rule(String expr){
        var words=new ArrayDeque<>(List.of(expr.split("\\s+")));
        String type=words.removeFirst();
        if(type.equals("online"))type="player_online";
        var p=new JsonObject();
        p.addProperty("type",type);
        if(!words.isEmpty() && words.getLast().startsWith("@"))p.addProperty("dimension",words.removeLast().substring(1));
        try{
            if(AgentRules.COORDINATES.contains(type)){
                for(String axis:List.of("x","y","z"))p.addProperty(axis,Integer.parseInt(words.removeFirst()));
            }
            switch(type){
                case "equipment","warehouse","player_online","weather","schematic" -> p.addProperty("target",words.removeFirst());
                case "furnace" -> {
                    if(!words.isEmpty())p.addProperty("item",words.removeFirst());
                    if(!words.isEmpty())p.addProperty("value",Integer.parseInt(words.removeFirst()));
                }
            }
            if(Set.of("container","warehouse","inventory","block","equipment").contains(type))
                p.addProperty("item",words.removeFirst());
            if(Set.of("inventory","warehouse","container","time").contains(type)){
                String op=words.removeFirst();
                p.addProperty("op",OPS.getOrDefault(op,op));
                p.addProperty("value",Integer.parseInt(words.removeFirst()));
                if(type.equals("inventory") && !words.isEmpty())p.addProperty("target",words.removeFirst());
            }
            if(type.equals("schematic") || type.equals("position"))
                p.addProperty("value",Integer.parseInt(words.removeFirst()));
        }catch(NoSuchElementException | NumberFormatException ex){
            throw new IllegalArgumentException("条件参数不完整。示例 container 10 64 -5 glass >= 640 或 online Steve");
        }
        if(!words.isEmpty())throw new IllegalArgumentException("多余的条件参数 "+words.getFirst());
        return p;
    }

    static String configure(String action,String value,JsonObject args){
        args.remove("reason");
        switch(action){
            case "check" -> {
                if(value.equals("clear"))args.add("checks",new JsonArray());
                else rules(args,value,false);
                return "criteria";
            }
            case "retries" -> {
                var words=value.split("\\s+",3);
                if(words.length<2)throw new IllegalArgumentException("用法 /kiko task retries 任务编号 重试次数 初次间隔游戏秒数 [替代方案]");
                args.addProperty("retry_limit",Integer.parseInt(words[0]));
                args.addProperty("retry_seconds",Integer.parseInt(words[1]));
                if(words.length==3)args.addProperty("fallback",words[2]);
                return "criteria";
            }
            case "until" -> {
                if(value.equals("clear"))args.addProperty("clear",true);
                else rules(args,value,true);
                return "condition";
            }
            case "verify" -> {
                args.addProperty("reason","请求按已设置的条件现场验收。");
                return "verify";
            }
            case "plan" -> {
                var nodes=new JsonArray();
                for(var part:value.split("\\s*\\|\\s*",-1)){
                    var parts=part.strip().split("\\s+",2);
                    if(parts.length!=2)throw new IllegalArgumentException("用法 /kiko task plan 编号 a 备料 | b 查箱 | c<a,b 交付");
                    var key=parts[0].split("<",2);
                    var deps=new JsonArray();
                    if(key.length==2)for(String dep:key[1].split("[,，]",-1))deps.add(dep);
                    var node=new JsonObject();
                    node.addProperty("key",key[0]);node.addProperty("title",parts[1]);
                    node.addProperty("goal",parts[1]);node.addProperty("acceptance","根据现场核对「"+parts[1]+"」的结果。");
                    node.add("depends_on",deps);
                    nodes.add(node);
                }
                args.add("nodes",nodes);
                args.addProperty("reason","委托人或管理员更新子任务计划。");
                return "plan";
            }
            default -> throw new IllegalArgumentException("未知设置。");
        }
    }

    static void describe(StringBuilder message,JsonObject task) {
        if(num(task,"parent")>0)message.append("\n父任务 #").append(num(task,"parent")).append(" · ").append(str(task,"node_key"));
        if(task.has("held_by"))message.append("\n等待上级任务 #").append(num(task.getAsJsonObject("held_by"),"id")).append(" 恢复。");
        for(var entry:task.getAsJsonArray("dependencies")){
            var dependency=entry.getAsJsonObject();
            message.append("\n前置 #").append(num(dependency,"id")).append(" · ").append(str(dependency,"title")).append(" · ")
                .append(AgentCommands.label(str(dependency,"state")));
        }
        var children=task.getAsJsonArray("children");
        if(!children.isEmpty()){
            message.append("\n子任务 ").append(num(task,"children_done")).append("/").append(children.size());
            for(var entry:children){
                var child=entry.getAsJsonObject();
                message.append("\n  #").append(num(child,"id")).append(" ").append(str(child,"node_key")).append(" · ")
                    .append(str(child,"title")).append(" · ").append(AgentCommands.label(str(child,"state")));
                var deps=child.getAsJsonArray("depends_on");
                if(!deps.isEmpty())message.append(" ← ").append(String.join("、",deps.asList().stream().map(JsonElement::getAsString).toList()));
            }
        }
        for(String key:List.of("conditions","checks")){
            var array=task.getAsJsonArray(key);
            if(array.isEmpty())continue;
            message.append(key.equals("checks")?"\n自动验收":"\n等待条件").append(" · ")
                .append(key.equals("conditions") && str(task,"wait_mode").equals("any")?"任一":"全部");
            for(var r:AgentRules.rules(array.toString()))message.append("\n  ").append(r.label())
                .append(AgentRules.FLAGS.contains(r.type())?"":" "+AgentRules.symbol(r.op())+" "+r.value());
        }
        long tick=num(task,"game_tick");
        if(num(task,"deadline_tick")>0)message.append("\n等待超时 · ").append(GameTicks.remaining(num(task,"deadline_tick"),tick));
        if(str(task,"kind").equals("task"))message.append("\n自动重试 ").append(num(task,"retries")).append("/").append(num(task,"retry_limit"))
            .append(" · 首次间隔 ").append(num(task,"retry_seconds")).append(" 游戏秒");
        if(AgentTaskState.VERIFYING.code.equals(str(task,"state")) && num(task,"probe_after_tick")>0)
            message.append("\n下次复查 · ").append(GameTicks.remaining(num(task,"probe_after_tick"),tick));
        if(!str(task,"fallback").isBlank())message.append("\n替代方案 · ").append(str(task,"fallback"));
        for(String key:List.of("wait_result","check_result"))if(task.has(key))
            message.append("\n实测 · ").append(str(task.getAsJsonObject(key),"detail"));
    }
}
