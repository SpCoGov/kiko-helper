package top.spco.kiko.session;

import com.google.gson.*;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.permissions.Permissions;
import top.spco.kiko.KikoExternalBridge;
import top.spco.kiko.KikoMessages;

import java.sql.SQLException;
import java.util.regex.Pattern;
import static top.spco.kiko.session.AgentStore.*;

/** 主动提问采用独立的问题编号，永远从服务端的命令来源识别答题人。 */
public final class AgentInteractions {
    private AgentInteractions(){}
    public static LiteralArgumentBuilder<CommandSourceStack> build(KikoConversations conv,String sub){
        return Commands.literal(sub)
            .executes(c->command(conv,c.getSource(),sub,""))
            .then(Commands.argument("内容",StringArgumentType.greedyString())
                .executes(c->command(conv,c.getSource(),sub,StringArgumentType.getString(c,"内容").strip())));
    }

    static String message(JsonObject task) {
        StringBuilder text=new StringBuilder("任务 #").append(num(task,"id")).append(" · ");
        if(num(task,"chat")>0)text.append("对话 #").append(num(task,"chat")).append(" · ");
        if(AgentTaskState.WAITING_USER.code.equals(str(task,"state"))){
            text.append("需要你的回答");
            for(var e:task.getAsJsonArray("questions")){
                var q=e.getAsJsonObject();
                if(str(q,"state").equals("pending"))text.append("\n").append(AgentQuestions.summary(q));
            }
        }else{
            text.append(str(task,"reason"));
            if(num(task,"wake_tick")>0)text.append("（").append(Math.max(0,num(task,"wake_tick")-num(task,"game_tick"))).append(" tick）");
            text.append("\n").append(str(task,"progress"));
            if(AgentTaskState.WAITING_CONDITION.code.equals(str(task,"state")))AgentRuleCommands.describe(text,task);
        }
        return text.toString();
    }

    enum Channel { GAME, BRIDGE, CONSOLE }

    private static Actor actor(CommandSourceStack source) {
        return new Actor(KikoConversations.ownerId(source),KikoConversations.ownerName(source),0,0,
            KikoExternalBridge.lookup(source)==null && source.permissions().hasPermission(Permissions.COMMANDS_ADMIN));
    }

    private static void show(CommandSourceStack source,JsonObject q,String owner) {
        var channel=KikoExternalBridge.lookup(source)!=null ? Channel.BRIDGE :
            source.getPlayer()==null ? Channel.CONSOLE : Channel.GAME;
        KikoMessages.send(source,questionMessage(q,owner,actor(source),channel));
    }

    /** 选项只填入由服务端生成的编号，模型给出的选项文字不拼入命令。 */
    static Component questionMessage(JsonObject q,String owner,Actor viewer,Channel channel) {
        long id=num(q,"id");
        String prefix="/kiko answer "+id+" ";
        String mode=str(q,"mode");
        var options=q.getAsJsonArray("options");
        String title="问题 #"+id+" · 任务 #"+num(q,"task")+(num(q,"chat")>0?" · 对话 #"+num(q,"chat"):"");
        var msg=KikoMessages.info(title+"\n"+str(q,"question"));
        boolean mine=owner.equals(viewer.id());
        boolean pending="pending".equals(str(q,"state"));
        boolean canAnswer=pending && (mine || viewer.admin());
        boolean multi=mode.equals("multiple");
        boolean confirm=mode.equals("confirm");
        boolean game=channel==Channel.GAME;
        String hint=multi?"用逗号追加编号，可在空格后补充说明":confirm?"核对选择后按回车确认提交":"可在空格后补充说明，按回车发送";
        for(int i=0;i<options.size();i++){
            String label=(i+1)+". "+options.get(i).getAsString();
            boolean recommended=num(q,"recommended")==i+1;
            if(recommended)label+="（推荐）";
            int color=recommended?KikoMessages.MINT:KikoMessages.SKY;
            msg.append("\n");
            if(game && canAnswer)msg.append(KikoMessages.suggestBadge(label,prefix+(i+1),color,hint));
            else msg.append(label);
        }
        if(!str(q,"reason").isBlank())msg.append("\n"+str(q,"reason"));
        if(!pending)return msg.append("\n"+("answered".equals(str(q,"state"))?"回答 · "+str(q,"answer")+" · "+str(q,"answered_by"):"已取消"));
        if(!canAnswer)return msg.append("\n仅供查看，等待委托人或管理员回答。");
        if(!mine)msg.append("\n你将以管理员身份代答，仅本次有效。");
        if(!game) {
            // 外部聊天桥会移除 Minecraft 点击事件。把可复制的指令单独放在一行。
            String command=channel==Channel.BRIDGE?"Kiko answer "+id+" ":prefix;
            if(confirm)msg.append("\n发送其中一行作答\n"+command+"确认\n"+command+"拒绝");
            else if(options.isEmpty())msg.append("\n复制下一行，在问题编号后加空格和回答\n"+command.stripTrailing());
            else msg.append("\n"+(multi?"多选用逗号分隔编号":"单选填一个编号")+"，可在空格后补充说明。自定义数字开头的内容请写「其他 1 组」\n"
                +command+(multi?"1,2":"1"));
            if(channel==Channel.BRIDGE)msg.append("\n也可用 "+prefix+"加上回答。");
            return msg;
        }
        msg.append(multi?"\n点击预填，用逗号追加编号，回车发送。":"\n点击预填，确认后按回车发送。");
        if(!confirm) {
            String literal=options.isEmpty()?prefix:prefix+"其他 ";
            msg.append("\n").append(KikoMessages.suggestBadge("自定义回答",literal,KikoMessages.CYAN,"输入回答后发送"));
            if(mine) {
                if(num(q,"chat")>0)msg.append(" ").append(KikoMessages.suggestBadge("本对话",prefix+"--chat ",KikoMessages.CYAN,"输入回答或选项编号，仅在关联对话中沿用"));
                msg.append(" ").append(KikoMessages.suggestBadge("长期记住",prefix+"--remember ",KikoMessages.CYAN,"输入回答或选项编号，并保存为个人记忆"));
            }
        }
        return msg.append(" ").append(KikoMessages.suggestBadge("取消任务","/kiko task cancel "+num(q,"task"),KikoMessages.CORAL,"回车确认取消任务"));
    }

    static void notify(CommandSourceStack source,JsonObject task){
        if(source==null)return;
        if(!AgentTaskState.WAITING_USER.code.equals(str(task,"state"))){
            KikoMessages.send(source,KikoMessages.info(message(task)));
            return;
        }
        for(var e:task.getAsJsonArray("questions")){
            var q=e.getAsJsonObject();
            if("pending".equals(str(q,"state")))show(source,q,str(task,"owner"));
        }
    }

    static void remind(KikoConversations conv,CommandSourceStack source){
        if(conv.agent()==null)return;
        try{
            var pending=conv.agent().store().pending(KikoConversations.ownerId(source));
            if(!pending.isEmpty())KikoMessages.send(source,KikoMessages.info("你有 "+pending.size()+" 个问题待回答。 ")
                .append(KikoMessages.suggestBadge("查看问题","/kiko questions",KikoMessages.SKY,"按回车查看待处理的问题")));
        }catch(SQLException ignored){/* 数据库暂时不可用时不打断上线。 */}
    }

    private static final Pattern REPLY=Pattern.compile("^(?:(?:回答|回复)(?:\\s+|[：:]|(?=#))|(?:选择|选)(?=\\s*[1-8]$))\\s*(.*)$",Pattern.DOTALL);
    private static final Pattern NUMBERED=Pattern.compile("^#([0-9]+)[\\s:：]+(.+)$",Pattern.DOTALL);
    static boolean match(KikoConversations conv,CommandSourceStack source,String input) {
        if(conv.agent()==null)return false;
        String text=input.strip().replaceFirst("(?i)^(?:麦泽|kiko)[,，:：\\s]*","").strip();
        var explicit=REPLY.matcher(text);
        // 仅保留明确的「回答」「选」等快捷命令。日常聊天恰好等于某个选项时不得提交。
        if(!explicit.matches())return false;
        text=explicit.group(1).strip();
        var numbered=NUMBERED.matcher(text);
        if(numbered.matches()){
            command(conv,source,"answer",numbered.group(1)+" "+numbered.group(2));
            return true;
        }
        if(text.isEmpty() || text.length()>1000)return false;
        try{
            var list=conv.agent().store().pending(KikoConversations.ownerId(source));
            if(list.isEmpty())return false;
            var q=list.get(0).getAsJsonObject();
            if(list.size()!=1){
                KikoMessages.send(source,KikoMessages.info("有多个问题待回答，请用 /kiko answer 问题编号 回答。"));
                command(conv,source,"questions","");
                return true;
            }
            command(conv,source,"answer",num(q,"id")+" "+text);
            return true;
        }catch(SQLException unavailable){return false;}
    }

    static JsonObject answerArguments(String value) {
        var pair=value.strip().split("\\s+",2);
        if(pair.length!=2)throw new IllegalArgumentException("用法 /kiko answer 问题编号 回答或选项编号");
        var args=new JsonObject();
        args.addProperty("id",Long.parseLong(pair[0].replaceFirst("^#","")));
        var words=pair[1].split("\\s+",2);
        boolean chat=words[0].equals("--chat"),remember=words[0].equals("--remember");
        if((chat || remember) && words.length!=2)throw new IllegalArgumentException("请在范围选项后补全回答再发送。");
        args.addProperty("scope",chat?"chat":remember?"remember":"task");
        args.addProperty("answer",chat||remember?words[1]:pair[1]);
        return args;
    }

    public static int command(KikoConversations conv,CommandSourceStack source,String sub,String value){
        if(conv.agent()==null){KikoMessages.send(source,KikoMessages.error("任务库尚未就绪。"));return 0;}
        var store=conv.agent().store();
        var who=actor(source);
        String owner=who.id();
        var p=new JsonObject();
        try{
            switch(sub){
                case "answer" -> {
                    if(KikoExternalBridge.lookup(source)!=null && owner.endsWith(":unknown"))
                        throw new IllegalArgumentException("未识别到聊天平台账号，无法回答。");
                    var args=answerArguments(value);
                    var task=store.call(who,"answer",args);
                    var scope=switch(str(args,"scope")){
                        case "remember" -> "并保存为个人记忆";
                        case "chat" -> "，仅在该对话沿用";
                        default -> "";
                    };
                    KikoMessages.send(source,KikoMessages.success("已记录问题 #"+num(args,"id")+" 的回答"+scope+" · 任务 #"+num(task,"id")+" · "+str(task,"reason")));
                }
                case "questions" -> {
                    if(!value.isEmpty() && !value.equals("all")){
                        p.addProperty("id",Long.parseLong(value.replaceFirst("^#","")));
                        var q=store.call(who,"question",p);
                        show(source,q,str(q,"owner"));
                        return 1;
                    }
                    var list=store.pending(value.equals("all")?"*":owner);
                    if(list.isEmpty())KikoMessages.send(source,KikoMessages.info("没有待回答的问题。"));
                    for(var e:list){
                        var q=e.getAsJsonObject();
                        show(source,q,str(q,"owner"));
                    }
                }
                case "wait","until" -> {
                    boolean condition=sub.equals("until");
                    String[] parts=value.split(condition?"\\s*(?<!\\|)\\|(?!\\|)\\s*":"\\s+",2);
                    if(parts[0].isBlank())throw new IllegalArgumentException(condition?
                        "用法 /kiko until online Steve || weather rain --timeout 600 | 继续做什么":"用法 /kiko wait 5分钟 [继续做什么]");
                    if(conv.runningJob(owner)!=null)throw new IllegalArgumentException("当前有任务在执行，请向麦泽说明要在哪一步等待。");
                    var history=conv.ensureHistory(source.getServer());
                    var chat=history.findActive(owner);
                    if(chat==null)throw new IllegalArgumentException("请先打开要继续的对话。");
                    if(condition)AgentRuleCommands.rules(p,parts[0],true);
                    else AgentSchedule.parseWait(p,parts[0]);
                    String instruction=parts.length==2&&!parts[1].isBlank()?parts[1]:"继续这段对话的上一个未完成请求，先核实进度。";
                    p.addProperty("progress",instruction);
                    var identity=new Actor(owner,who.name(),chat.id(),0,false);
                    notify(source,store.suspend(identity,null,instruction,condition?"wait_until":"wait_for",p));
                }
                case "timers" -> {
                    p.addProperty("view","timers");p.addProperty("state","active");
                    if(value.equals("all"))p.addProperty("owner","*");
                    var result=store.call(who,"tasks",p);
                    StringBuilder msg=new StringBuilder("定时与等待 · ").append(num(result,"total")).append(" 项 · ").append(AgentSchedule.zoneName());
                    for(var e:result.getAsJsonArray("items")){
                        var t=e.getAsJsonObject();
                        msg.append("\n#").append(num(t,"id")).append(" · ").append(str(t,"title")).append(" · ")
                            .append(AgentCommands.label(str(t,"state")));
                        var wake=AgentWake.from(t);
                        long tick=num(result,"game_tick");
                        if(wake.scheduled())msg.append(" · ").append(wake.display(tick));
                        if(num(t,"deadline_tick")>0)msg.append(" · 等待超时 · ").append(GameTicks.remaining(num(t,"deadline_tick"),tick));
                        if(num(t,"probe_after_tick")>0 && AgentTaskState.VERIFYING.code.equals(str(t,"state")))
                            msg.append(" · 下次复查 · ").append(GameTicks.remaining(num(t,"probe_after_tick"),tick));
                    }
                    KikoMessages.send(source,KikoMessages.info(msg.toString()));
                }
                default -> throw new IllegalArgumentException("未知操作。");
            }
            return 1;
        }catch(NumberFormatException e){KikoMessages.send(source,KikoMessages.error("请输入有效的问题编号、秒数或日期时间。"));}
        catch(IllegalArgumentException | Conflict e){KikoMessages.send(source,KikoMessages.error(e.getMessage()));}
        catch(SQLException e){KikoMessages.send(source,KikoMessages.error("无法读写任务库。"));}
        return 0;
    }
}
