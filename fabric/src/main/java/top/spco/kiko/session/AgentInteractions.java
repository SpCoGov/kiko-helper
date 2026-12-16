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
            text.append(str(task,"reason")).append("\n").append(str(task,"progress"));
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

}
