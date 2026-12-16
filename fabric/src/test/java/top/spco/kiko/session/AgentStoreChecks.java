package top.spco.kiko.session;

import com.google.gson.JsonObject;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicLong;
import top.spco.kiko.tool.AgentToolDefs;
import top.spco.kiko.tool.KikoTools;

import static top.spco.kiko.session.AgentStore.*;
import static top.spco.kiko.KikoChecks.*;

public final class AgentStoreChecks {
    private AgentStoreChecks(){}
    interface Attempt { void run() throws Exception; }
    private static void denied(Attempt work) throws Exception {
        try {work.run();throw new AssertionError("应拒绝无权、过期或非法写入");}
        catch (Conflict | IllegalArgumentException expected) {}
    }
    public static void check(Path root) throws Exception {
        AgentInteractionChecks.check(root);
        AgentFlowChecks.check(root);
        var file=root.resolve("agent-checks.sqlite3");
        var now=new AtomicLong(1740000000000L);
        var ticks=new AtomicLong();
        var a=new Actor("a","小林",11,1,false);
        var b=new Actor("b","小周",12,2,false);
        var again=new Actor("a","小林",13,3,false);
        var self=new Actor(SELF,"Kiko",14,4,false);
        var draft=json("""
            {"title":"补玻璃","goal":"东站总计 640","acceptance":"复查目标箱","steps":"查箱\\n补齐","priority":1}
            """);
        var first=json("""
            {"id":1,"version":1}
            """);
        var m=json("""
            {"scope":"user","topic":"家","content":"北仓","owner":"b"}
            """);
        try(var store=new AgentStore(file,now::get,ticks::get)){
            var mine=store.call(a,"remember",m);
            assert str(mine,"owner").equals("a");
            assert store.recall(again,"回家").contains("北仓");
            assert !store.recall(b,"回家").contains("北仓");
            assert str(store.call(b,"memory",first),"content").equals("北仓");
            denied(()->store.call(b,"forget",first));
            m.addProperty("content","南仓");
            store.call(b,"remember",m);
            assert store.recall(b,"回家").contains("南仓");
            denied(()->store.call(a,"remember",m));
            m.addProperty("id",1);m.addProperty("version",1);
            var update=store.call(again,"correct",m);
            assert update.getAsJsonArray("history").size()==2;
            denied(()->store.call(a,"correct",m));
            store.call(a,"forget",update);
            denied(()->store.call(a,"memory",first));
            m.remove("id");
            denied(()->store.call(a,"remember",m));
            m.addProperty("explicit",true);
            store.call(a,"remember",m);
            var fact=json("""
                {"scope":"world","topic":"东站","content":"缺货","seconds":2,"candidate":true}
                """);
            denied(()->store.call(a,"remember",fact));
            var f=store.call(self,"remember",fact);
            assert !store.recall(again,"东站").contains("缺货");
            store.call(Actor.web(),"confirm",f);
            assert store.recall(again,"东站").contains("缺货");
            now.addAndGet(3000);
            assert !store.recall(again,"东站").contains("缺货");

            var task=store.call(a,"create",draft);
            assert task.getAsJsonArray("steps").size()==2;
            assert store.recall(again,"玻璃").contains("补玻璃");
            assert !store.recall(b,"玻璃").contains("补玻璃");
            assert str(store.call(b,"task",first),"owner").equals("a");
            assert store.call(again,"link",first).getAsJsonArray("chats").size()==2;
            denied(()->store.call(b,"pause",first));
            var share=first.deepCopy();share.addProperty("role","control");share.addProperty("member","b");
            var shared=store.call(a,"share",share);
            var paused=store.call(b,"pause",shared);
            denied(()->store.call(a,"cancel",shared));
            assert store.eligible().isEmpty();
            var ready=store.call(again,"resume",paused);
            var r=store.claim(1,num(ready,"version"));
            assert r!=null && store.claim(1,num(ready,"version"))==null;
            store.call(b,"create",draft);
            var two=store.claim(2,1);
            assert store.reserve(r,"box","glass",64,48)==48;
            assert store.reserve(two,"box","glass",64,32)==16;
            assert store.free(0,"box","glass",64)==0;
            var old=store.call(again,"task",first);
            store.call(again,"pause",old);
            assert !store.valid(r) && store.free(0,"box","glass",64)==48;
            denied(()->store.intent(r,"move","ignored"));
            denied(()->store.observation(r,"read_container","{}","ignored"));
            store.finish(two,"waiting","还差 256",1,60);
            assert store.eligible().isEmpty();
            now.addAndGet(61000);
            assert store.eligible().isEmpty();
            ticks.addAndGet(1200);
            assert store.eligible().size()==1;
            var run=store.claim(2,3);
            assert run!=null;
            store.intent(run,"put_into_container","未收到回执");
            draft.addProperty("title","周期复查");
            draft.addProperty("repeat_seconds",60);
            store.call(a,"create",draft);
            assert store.claim(3,1)!=null;
        }
        try(var store=new AgentStore(file,now::get,ticks::get)){
            assert str(store.call(a,"task",first),"state").equals("paused");
            assert store.eligible().size()==1;
            var t=store.call(b,"task",json("{\"id\":2}"));
            assert str(t,"state").equals("review") && num(t,"checked")==1;
            denied(()->store.call(b,"resume",t));
            t.addProperty("reason","已复查目的箱");
            var resume=store.call(b,"retry",t);
            var run=store.claim(2,num(resume,"version"));
            var op=store.intent(run,"put_into_container","test");
            store.receipt(op,"ok");
            store.observation(run,"read_container","{}","640");
            store.finish(run,"completed","实际 640",2,0);
            var completed=store.call(b,"task",t);
            assert str(completed,"state").equals("completed");
            var observed=completed.getAsJsonArray("history").get(1).getAsJsonObject();
            assert str(observed,"kind").equals("read_container") && str(observed,"result").equals("640");
            denied(()->store.call(b,"resume",t));
            var runner=store.claim(3,3);
            assert runner!=null;
            now.addAndGet(125000);
            assert !store.valid(runner) && store.eligible().size()==1;
            var cycle=store.claim(3,5);
            store.finish(cycle,"completed","已复查",1,0);
            assert store.eligible().isEmpty();
            ticks.addAndGet(1200);
            assert store.eligible().size()==1;
        }
        try(var tools=new KikoTools(root.resolve("agent-tools.sqlite3"),AI,(name,args)->new JsonObject(),true,null)){
            AgentToolDefs.attach(tools,(name,args)->json("{\"ok\":true}"),false);
            assert result(tools.call("ask_user","""
                {"progress":"等收货位置","questions":[{"mode":"single","question":"去哪里？","options":["北仓","南站"],"recommended":1,"reason":"近"}]}
                """)).has("ok");
            assert result(tools.call("wait_for","{\"seconds\":300,\"start_at\":\"\",\"progress\":\"继续检查\"}")).has("ok");
            assert result(tools.call("wait_for","{\"seconds\":300,\"start_at\":\"\",\"progress\":\"继续检查\",\"owner\":\"b\"}")).has("error");
            assert result(tools.call("list_tasks","{\"owner\":\"me\",\"state\":\"active\",\"q\":\"\",\"page\":1}")).has("ok");
            assert result(tools.call("get_task","{\"id\":1}")).has("ok");
            assert result(tools.call("get_task","{\"id\":1,\"owner\":\"someone\"}")).has("error");
            var conditions="""
                [{"type":"container","item":"glass","target":"","dimension":"minecraft:overworld","x":2,"y":65,"z":-2,"op":"gte","value":640}]
                """.strip();
            var waiting="""
                {"progress":"等待玻璃到货","conditions":%s,"wait_mode":"all","timeout_seconds":120}
                """.formatted(conditions);
            assert result(tools.call("wait_until",waiting)).has("ok");
            assert result(tools.call("wait_until",waiting.replace("container","unknown"))).has("error");
            assert result(tools.call("set_task_condition","""
                {"id":1,"version":2,"clear":false,"wait_mode":"any","timeout_seconds":60,"conditions":%s}
                """.formatted(conditions))).has("ok");
            assert result(tools.call("set_task_criteria","""
                {"id":1,"version":2,"retry_limit":2,"retry_seconds":30,"fallback":"查备用仓","checks":%s}
                """.formatted(conditions))).has("ok");
            var nodes="""
                [{"key":"stock","title":"盘点","goal":"检查库存","acceptance":"箱中有玻璃","depends_on":[],"fallback":"","checks":%s}]
                """.formatted(conditions);
            assert result(tools.call("set_task_plan","""
                {"id":1,"version":2,"reason":"盘点","nodes":%s}
                """.formatted(nodes))).has("ok");
            var request="""
                {"title":"盘点","goal":"核查库存","acceptance":"实际读数","steps":"查看库存","offline":false,
                "priority":1,"seconds":0,"schedule":"once","start_at":"","repeat_seconds":0,"paused":false}
                """;
            assert result(tools.call("create_task",request)).has("ok");
            var withPlan=json(request);
            withPlan.add("nodes",com.google.gson.JsonParser.parseString(nodes));
            withPlan.add("conditions",com.google.gson.JsonParser.parseString(conditions));
            assert result(tools.call("create_task",withPlan.toString())).has("ok");
            assert result(tools.call("create_task",withPlan.toString().replace("\"gte\"","\"bad\""))).has("error");
        }
    }
}
