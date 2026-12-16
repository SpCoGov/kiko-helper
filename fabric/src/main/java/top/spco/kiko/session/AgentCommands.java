package top.spco.kiko.session;

import com.google.gson.JsonObject;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.server.permissions.Permissions;
import top.spco.kiko.KikoExternalBridge;
import top.spco.kiko.KikoMessages;

import java.sql.SQLException;
import java.util.List;
import static top.spco.kiko.session.AgentStore.*;

/** 不依赖模型或当前会话的查询和处置入口。 */
public final class AgentCommands {
    private AgentCommands() {}

    private static final List<String> TASKS=List.of("list","all","user","show","create","draft","schedule","wake",
        "reschedule","pause","resume","retry","cancel","share","complete","plan","check","retries","until","verify");

    public static int taskCommand(KikoConversations conv,CommandSourceStack source,String value){
        var words=value.strip().split("\\s+",2);
        String action=words[0].isBlank()?"list":words[0].toLowerCase(java.util.Locale.ROOT);
        if(!TASKS.contains(action)){
            KikoMessages.send(source,KikoMessages.error("可用任务操作 · "+String.join("、",TASKS)));
            return 0;
        }
        return execute(conv,source,true,action,words.length==2?words[1]:"");
    }

    public static LiteralArgumentBuilder<CommandSourceStack> build(KikoConversations conv,boolean tasks){
        var root=Commands.literal(tasks?"task":"memory").executes(c->execute(conv,c.getSource(),tasks,"list",""));
        var actions=tasks ? TASKS
            : List.of("list","all","user","self","world","show","remember","correct","confirm","forget");
        for(var action:actions)root.then(Commands.literal(action)
            .executes(c->execute(conv,c.getSource(),tasks,action,""))
            .then(Commands.argument("value",StringArgumentType.greedyString())
                .executes(c->execute(conv,c.getSource(),tasks,action,StringArgumentType.getString(c,"value").strip()))));
        return root;
    }

    private static int execute(KikoConversations conv,CommandSourceStack source,boolean tasks,String action,String value) {
        if(conv.agent()==null){KikoMessages.send(source,KikoMessages.error("存档任务库未就绪。"));return 0;}
        var store=conv.agent().store();
        var who=new Actor(KikoConversations.ownerId(source),KikoConversations.ownerName(source),0,0,
            KikoExternalBridge.lookup(source)==null && source.permissions().hasPermission(Permissions.COMMANDS_ADMIN));
        var args=new JsonObject();
        String[] words=value.split("\\s+",2);
        try{
            JsonObject result;
            if(List.of("list","all","user","self","world").contains(action)){
                if(action.equals("all"))args.addProperty("owner","*");
                if(action.equals("user")){
                    if(value.isBlank())throw new IllegalArgumentException("请提供玩家名、UUID 或平台账号。");
                    args.addProperty("owner",words[0]);
                    value=words.length==2?words[1]:"";
                }
                if(!tasks)args.addProperty("scope",switch(action){
                    case "self","world" -> action;
                    case "all" -> "";
                    default -> "user";
                });
                args.addProperty("page",value.isBlank()?1:Integer.parseInt(value));
                result=store.call(who,tasks?"tasks":"memories",args);
                StringBuilder text=new StringBuilder(tasks?"长期任务 · "+conv.agent().status():"长期记忆");
                text.append(" · 共 ").append(num(result,"total")).append(" 条 · 第 ").append(num(result,"page")).append(" 页");
                for(var item:result.getAsJsonArray("items")){
                    var row=item.getAsJsonObject();
                    text.append("\n#").append(num(row,"id")).append(" · ").append(str(row,"name")).append(" · ")
                        .append(tasks && num(row,"parent")>0?"父任务 #"+num(row,"parent")+" · ":"")
                        .append(tasks?label(str(row,"state"))+" "+str(row,"title"):str(row,"topic")+" · "+str(row,"content"));
                }
                KikoMessages.send(source,KikoMessages.info(text.toString()));
                return 1;
            }
            if(List.of("create","draft","schedule").contains(action)){
                if(action.equals("draft"))args.addProperty("paused",true);
                if(action.equals("schedule")){
                    var timed=value.split("\\s+",3);
                    if(timed.length!=3)throw new IllegalArgumentException("用法 /kiko task schedule once|daily|weekdays|weekly 日期T时间 目标 | 验收条件");
                    args.addProperty("schedule",timed[0]);
                    args.addProperty("start_at",timed[1]);
                    value=timed[2];
                }
                if(value.isBlank())throw new IllegalArgumentException("用法 /kiko task create 目标 | 验收条件");
                var fields=value.split("\\s*\\|\\s*",3);
                args.addProperty("title",fields[0].substring(0,Math.min(80,fields[0].length())));
                args.addProperty("goal",fields[0]);
                args.addProperty("priority",1);
                args.addProperty("acceptance",fields.length>=2&&!fields[1].isBlank()?fields[1]:"通过现场查询核实目标已达成");
                if(fields.length==3)AgentRuleCommands.rules(args,fields[2],false);
                result=store.call(who,"create",args);
            }else if(action.equals("remember")){
                if(words.length!=2)throw new IllegalArgumentException("用法 /kiko memory remember 主题 内容");
                args.addProperty("topic",words[0]);args.addProperty("content",words[1]);
                args.addProperty("scope","user");args.addProperty("explicit",true);
                args.addProperty("source","本人明确记录");
                result=store.call(who,action,args);
            }else{
                args.addProperty("id",Long.parseLong(words[0]));
                result=store.call(who,tasks?"task":"memory",args);
                if(!action.equals("show")){
                    args.addProperty("version",num(result,"version"));
                    if(words.length==2)args.addProperty("reason",words[1]);
                    if(action.equals("reschedule")){
                        if(words.length!=2)throw new IllegalArgumentException("用法 /kiko task reschedule 编号 游戏秒数或日期T时间");
                        AgentSchedule.parseWait(args,words[1]);
                    }
                    if(action.equals("share")){
                        String[] share=value.split("\\s+");
                        if(share.length!=3)throw new IllegalArgumentException("用法 /kiko task share 编号 UUID或平台账号 plan|control|none");
                        args.addProperty("member",share[1]);args.addProperty("role",share[2]);
                    }
                    if(action.equals("correct")){
                        if(words.length!=2)throw new IllegalArgumentException("请提供新的记忆内容。");
                        args.addProperty("topic",str(result,"topic"));args.addProperty("context",str(result,"context"));
                        args.addProperty("content",words[1]);args.addProperty("source","手动更正");
                    }
                    if(tasks && List.of("plan","check","retries","until","verify").contains(action))
                        action=AgentRuleCommands.configure(action,words.length==2?words[1]:"",args);
                    result=store.call(who,action,args);
                }
            }
            StringBuilder message=new StringBuilder();
            if(result.has("forgotten"))message.append("已遗忘 #").append(num(result,"forgotten")).append("，原会话不受影响。");
            else{
                message.append(tasks?"任务 #":"记忆 #").append(num(result,"id")).append(" · ").append(str(result,"name"));
                if(tasks){
                    message.append(" · ").append(label(str(result,"state"))).append("\n").append(str(result,"goal"))
                        .append("\n验收 · ").append(str(result,"acceptance"));
                    for(var step:result.getAsJsonArray("steps")){
                        var line=step.getAsJsonObject();
                        message.append(num(line,"done")==1?"\n✓ ":"\n○ ").append(str(line,"text"));
                    }
                    AgentRuleCommands.describe(message,result);
                    var wake=AgentWake.from(result);
                    if(wake.scheduled())message.append("\n唤醒时间 · ").append(wake.display(num(result,"game_tick")));
                    if(wake.millis()>0)message.append(" · ").append(AgentSchedule.zoneName());
                    for(var field:List.of("progress","reason"))if(!str(result,field).isBlank())message.append("\n").append(str(result,field));
                    if(AgentTaskState.WAITING_USER.code.equals(str(result,"state")))AgentInteractions.notify(source,result);
                }else{
                    message.append("\n").append(str(result,"topic")).append(" · ").append(str(result,"content"));
                    if(!str(result,"context").isBlank())message.append("\n适用 · ").append(str(result,"context"));
                    var history=result.getAsJsonArray("history");
                    if(!history.isEmpty()){
                        var h=history.get(0).getAsJsonObject();
                        message.append("\n来源 · ").append(str(h,"source")).append(" ").append(str(h,"actor"));
                    }
                }
            }
            KikoMessages.send(source,KikoMessages.info(message.toString()));
            return 1;
        }catch(NumberFormatException e){KikoMessages.send(source,KikoMessages.error("请输入有效编号或页码。"));}
        catch(IllegalArgumentException | Conflict e){KikoMessages.send(source,KikoMessages.error(e.getMessage()));}
        catch(SQLException e){KikoMessages.send(source,KikoMessages.error("任务与记忆存档读写失败。"));}
        return 0;
    }
    static String label(String state) {
        return AgentTaskState.labelOf(state);
    }
}
