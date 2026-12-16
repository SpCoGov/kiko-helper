package top.spco.kiko.session;

import com.google.gson.JsonObject;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import top.spco.kiko.KikoExternalBridge;
import java.nio.file.Path;
import java.time.*;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import static top.spco.kiko.session.AgentInteractions.Channel.*;
import static top.spco.kiko.session.AgentStore.*;
import static top.spco.kiko.KikoChecks.*;

final class AgentInteractionChecks {
    private AgentInteractionChecks(){}
    private interface Attempt {void run() throws Exception;}
    private static void denied(Attempt call) throws Exception {
        try{call.run();throw new AssertionError("应拒绝无效的操作");}
        catch(Conflict | IllegalArgumentException expected){}
    }
    private static long at(String local){
        return LocalDateTime.parse(local).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
    }

    private static List<String> suggestions(Component message) {
        var commands=new ArrayList<String>();
        var click=message.getStyle().getClickEvent();
        assert !(click instanceof ClickEvent.RunCommand) : "回答必须由玩家手动发送";
        if(click instanceof ClickEvent.SuggestCommand suggestion)commands.add(suggestion.command());
        for(var child:message.getSiblings())commands.addAll(suggestions(child));
        return commands;
    }

    private static void checkPrompts(JsonObject task,Actor owner,Actor other) throws Exception {
        var single=task.getAsJsonArray("questions").get(0).getAsJsonObject();
        var multi=task.getAsJsonArray("questions").get(1).getAsJsonObject();
        var options=suggestions(AgentInteractions.questionMessage(single,owner.id(),owner,GAME));
        assert options.containsAll(List.of("/kiko answer 1 1","/kiko answer 1 2","/kiko answer 1 其他 ",
            "/kiko answer 1 --chat ","/kiko answer 1 --remember ","/kiko task cancel 1"));
        assert suggestions(AgentInteractions.questionMessage(single,owner.id(),other,GAME)).isEmpty();
        assert suggestions(AgentInteractions.questionMessage(multi,owner.id(),owner,GAME)).contains("/kiko answer 2 3");
        var external=KikoExternalBridge.sanitizeComponent(AgentInteractions.questionMessage(multi,owner.id(),owner,BRIDGE));
        assert suggestions(external).isEmpty();
        assert external.getString().contains("\nKiko answer 2 1,2\n") && external.getString().contains("3. 石头");
        var args=AgentInteractions.answerArguments("#1 --chat 2 放在门口");
        assert num(args,"id")==1 && str(args,"scope").equals("chat");
        assert AgentQuestions.resolve(single,str(args,"answer")).equals("南站（补充说明）放在门口");
        assert AgentQuestions.resolve(multi,"1，3 不要木头").equals("铁、石头（补充说明）不要木头");
        assert AgentQuestions.resolve(single,"其他 1 组送到东站").equals("1 组送到东站");
        denied(()->AgentInteractions.answerArguments("1 "));
        denied(()->AgentInteractions.answerArguments("1 --remember "));
        denied(()->AgentInteractions.answerArguments("1 --chat "));
        denied(()->AgentQuestions.resolve(single,"1,2 加急"));
    }

    static void check(Path root) throws Exception {
        Path db=root.resolve("timers.sqlite3");
        var a=new Actor("a","小林",41,2,false);
        var b=new Actor("b","小周",42,9,false);
        var later=new Actor("a","小林",43,3,false);
        var now=new AtomicLong(at("2026-12-18T19:55"));
        var ticks=new AtomicLong(100);
        var ask=json("""
            {"progress":"只差收货地址和材料，先复查库存","questions":[
              {"mode":"single","question":"送到哪里？","options":["北仓","南站"],"recommended":1,"reason":"北仓较近"},
              {"mode":"multiple","question":"需要哪些？","options":["铁","木头","石头"],"recommended":0,"reason":""}]}
            """);
        var answer=json("""
            {"id":1,"answer":"2","scope":"chat"}
            """);
        var wait=json("""
            {"progress":"等候结束，检查熔炉","seconds":300}
            """);
        try(var store=new AgentStore(db,now::get,ticks::get)){
            var task=store.suspend(a,null,"送物资",true,ask);
            checkPrompts(task,a,b);
            assert store.pending("a").size()==2 && store.pending("b").isEmpty();
            assert store.eligible().isEmpty() && "waiting_user".equals(str(task,"state"));
            assert str(store.call(b,"question",answer),"question").equals("送到哪里？");
            denied(()->store.call(b,"answer",answer));
            denied(()->store.call(Actor.web(),"answer",answer));
            denied(()->store.call(a,"wake",task));
            denied(()->store.call(a,"resume",task));
            denied(()->store.call(a,"edit",task));
            denied(()->store.call(a,"answer",json("{\"id\":1,\"answer\":\"1,2\"}")));
            denied(()->store.call(a,"answer",json("{\"id\":1,\"version\":99,\"answer\":\"1\"}")));
            var first=store.call(later,"answer",answer);
            assert str(first,"state").equals("waiting_user") && store.eligible().isEmpty();
            assert store.recall(a,"复查").contains("南站");
            assert !store.recall(later,"复查").contains("南站");
            denied(()->store.call(a,"answer",answer));
            var search=store.call(b,"tasks",json("{\"view\":\"questions\",\"q\":\"需要哪些\",\"owner\":\"*\"}"));
            assert num(search,"total")==1 && num(search,"pending")==1;
        }
        try(var store=new AgentStore(db,now::get,ticks::get)){
            assert store.pending("a").size()==1;
            var t=store.call(Actor.web(),"answer",json("{\"id\":2,\"answer\":\"1, 3\"}"));
            assert num(t,"chat")==41 && str(t,"state").equals("queued");
            var run=store.claim(1,num(t,"version"));
            assert store.continuation(run).contains("南站") && store.continuation(run).contains("铁、石头");
            assert store.continuation(run).contains("管理员代答");
            store.suspend(a,run,"",false,wait);
            assert !store.valid(run);
            denied(()->store.suspend(a,run,"",true,ask));
            ticks.addAndGet(5999);
            assert store.nextTick()==6100;
            assert store.eligible().isEmpty();
        }
        try(var store=new AgentStore(db,now::get,ticks::get)){
            now.addAndGet(300_001);
            assert store.eligible().isEmpty();
            ticks.incrementAndGet();
            var due=store.eligible().get(0).getAsJsonObject();
            assert num(due,"chat")==41 && str(due,"kind").equals("chat");
            var run=store.claim(1,num(due,"version"));
            assert store.continuation(run).contains("检查熔炉") && store.claim(1,num(due,"version"))==null;
            store.finish(run,"completed","复查完毕",0,0);
            var paused=store.suspend(a,null,"继续",false,wait);
            var p=store.call(a,"pause",paused);
            var back=store.call(a,"resume",p);
            assert num(back,"wake_tick")==ticks.get()+6000 && store.eligible().isEmpty();
            var laterWait=json("{\"seconds\":60}");
            laterWait.addProperty("id",num(back,"id"));laterWait.addProperty("version",num(back,"version"));
            var newTime=store.call(a,"reschedule",laterWait);
            assert num(newTime,"wake_tick")==ticks.get()+1200 && num(newTime,"wake")==0;
            denied(()->store.call(a,"reschedule",laterWait));
            var early=store.call(a,"wake",newTime);
            assert store.eligible().size()==1;
            var active=store.claim(2,num(early,"version"));
            assert active!=null;
        }
        try(var store=new AgentStore(db,now::get,ticks::get)){
            assert store.eligible().isEmpty();
            assert str(store.call(a,"task",json("{\"id\":2}")),"state").equals("review");
            var plan=json("""
                {"title":"晚间复查","goal":"检查玻璃","acceptance":"核对库存","start_at":"2026-12-18T20:05","schedule":"weekdays"}
                """);
            var timed=store.call(a,"create",plan);
            assert num(timed,"wake")==at("2026-12-18T20:05");
            plan.addProperty("repeat_seconds",120);
            denied(()->AgentSchedule.parse(plan));
            plan.remove("repeat_seconds");
            plan.addProperty("schedule","weekly");
            assert AgentSchedule.parse(plan).next(at("2026-12-18T20:08"))==at("2026-12-25T20:05");
            plan.addProperty("schedule","daily");
            assert AgentSchedule.parse(plan).next(at("2026-12-18T20:08"))==at("2026-12-19T20:05");
            plan.addProperty("schedule","once");
            denied(()->AgentSchedule.parse(plan).next(at("2026-12-18T20:08")));
            now.set(at("2026-12-18T20:08"));
            var work=store.claim(3,1);
            assert store.reserve(work,"箱","玻璃",64,47)==47;
            var waiting=store.suspend(a,work,"",true,ask);
            assert !store.hasReservations() && str(waiting,"state").equals("waiting_user");
            store.call(a,"answer",json("{\"id\":3,\"answer\":\"其他 东站\"}"));
            var answered=store.call(a,"answer",json("{\"id\":4,\"answer\":\"2\"}"));
            store.finish(store.claim(3,num(answered,"version")),"completed","已复核",1,0);
            var next=store.call(b,"task",timed);
            assert num(next,"wake")==at("2026-12-21T20:05");
            now.set(at("2027-01-05T21:45"));
            assert store.eligible().size()==1;
            store.finish(store.claim(3,num(next,"version")),"completed","漏跑只补一次",1,0);
            assert num(store.call(a,"task",timed),"wake")==at("2027-01-06T20:05");
            var confirmation=json("""
                {"progress":"待确认","questions":[{"mode":"confirm","question":"是否继续？","options":[],"recommended":0,"reason":""}]}
                """);
            var pending=store.suspend(a,null,"确认",true,confirmation);
            var confirm=pending.getAsJsonArray("questions").get(0).getAsJsonObject();
            var confirmCommands=suggestions(AgentInteractions.questionMessage(confirm,a.id(),a,GAME));
            assert confirmCommands.containsAll(List.of("/kiko answer 5 1","/kiko answer 5 2"));
            assert !confirmCommands.contains("/kiko answer 5 --remember ");
            assert AgentInteractions.questionMessage(confirm,a.id(),a,BRIDGE).getString()
                .contains("Kiko answer 5 确认\nKiko answer 5 拒绝");
            denied(()->AgentQuestions.resolve(confirm,"1 不确定"));
            denied(()->store.call(a,"answer",json("{\"id\":5,\"answer\":\"随意\"}")));
            denied(()->store.call(a,"answer",json("{\"id\":5,\"answer\":\"确认\",\"scope\":\"remember\"}")));
            store.call(a,"cancel",pending);
            denied(()->store.call(a,"answer",json("{\"id\":5,\"answer\":\"确认\"}")));
            assert store.pending("*").isEmpty();
            var preference=json("""
                {"progress":"等称呼","questions":[{"mode":"text","question":"你的称呼","options":[],"recommended":0,"reason":""}]}
                """);
            var prompt=store.suspend(a,null,"称呼",true,preference).getAsJsonArray("questions").get(0).getAsJsonObject();
            assert suggestions(AgentInteractions.questionMessage(prompt,a.id(),a,GAME)).contains("/kiko answer 6 ");
            assert AgentInteractions.questionMessage(prompt,a.id(),a,BRIDGE).getString().contains("\nKiko answer 6\n");
            store.call(later,"answer",json("{\"id\":6,\"answer\":\"阿林\",\"scope\":\"remember\"}"));
            assert store.recall(later,"称呼").contains("阿林") && !store.recall(b,"称呼").contains("阿林");
            var duration=new JsonObject();
            AgentSchedule.parseWait(duration,"5分钟");
            assert AgentSchedule.wake(duration,now.get(),ticks.get()).tick()==ticks.get()+6000;
            AgentSchedule.parseWait(duration,"5m");
            assert num(duration,"seconds")==300;
            denied(()->AgentSchedule.parseWait(duration,"-3"));
            denied(()->AgentSchedule.wake(json("{\"seconds\":0}"),now.get(),ticks.get()));
            denied(()->AgentSchedule.wake(json("{\"seconds\":30,\"start_at\":\"2027-02-10T16:50\"}"),now.get(),ticks.get()));
        }
        try(var h=new KikoHistory(root.resolve("pinned.sqlite3"))){
            var old=h.active("a");
            assert h.select("a",0);
            var current=h.findActive("a");
            assert old.id()!=current.id() && h.ownsChat("a",old.id()) && !h.ownsChat("b",old.id());
            h.finish(h.begin(old.id(),"计时结束"),"计时结束","继续原话题");
            assert h.findActive("a").equals(current);
            h.delete("a",old.id());
            assert !h.ownsChat("a",old.id());
        }
        System.out.println("Kiko question, pinned conversation and calendar checks passed.");
    }
}
