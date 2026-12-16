package top.spco.kiko.session;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import top.spco.kiko.KikoChecks;
import top.spco.kiko.ai.KikoIntent;
import top.spco.kiko.tool.AgentToolDefs;
import top.spco.kiko.tool.KikoTools;

import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

import static top.spco.kiko.session.AgentStore.*;

/** 同一套存储、版本和调度逻辑覆盖两个对话、Web 管理、模型与命令入口。 */
public final class AgentRegressionChecks {
    private AgentRegressionChecks() {}
    private static final Actor OWNER=new Actor("alice","小林",21,1,false);
    private static final Actor OTHER_CHAT=new Actor("alice","小林",42,2,false);
    private static final Actor PLAN=new Actor("bob","小周",31,1,false);
    private static final long START=1_800_000_000_000L;
    private static final String NODE="{key:'east',title:'东站',goal:'送64个玻璃',acceptance:'盘点'}";
    private static final String RULE="{type:'container',x:10,y:64,z:-5,item:'glass',value:64}";
    private static final String CONDITION="conditions:[{type:'inventory',item:'glass',value:100}]";

    private static JsonObject args(String s) {return JsonParser.parseString("{"+s+"}").getAsJsonObject();}
    private static long create(AgentStore db,String title,String fields) throws Exception {
        var p=args(fields);
        p.addProperty("title",title);
        p.addProperty("goal","东站补货");
        p.addProperty("acceptance","复查库存");
        return num(db.call(OWNER,"create",p),"id");
    }
    private static JsonObject task(AgentStore db,long id) throws Exception {
        return db.call(OWNER,"task",args("id:"+id));
    }
    private static JsonObject request(AgentStore db,long id,String fields) throws Exception {
        var p=args(fields);
        p.addProperty("id",id);
        p.addProperty("version",num(task(db,id),"version"));
        return p;
    }
    private static JsonObject call(AgentStore db,long id,String action,String fields) throws Exception {
        return db.call(OWNER,action,request(db,id,fields));
    }
    private static long child(JsonObject parent) {
        return num(parent.getAsJsonArray("children").get(0).getAsJsonObject(),"id");
    }
    private static boolean eligible(AgentStore db,long id) throws Exception {
        return db.eligible().asList().stream().anyMatch(e->num(e.getAsJsonObject(),"id")==id);
    }
    private static Run start(AgentStore db,long id) throws Exception {
        var run=db.claim(id,num(task(db,id),"version"));
        assert run!=null:task(db,id);
        return run;
    }
    private static void rejected(KikoChecks.Check check) throws Exception {
        try {check.run();throw new AssertionError("应拒绝提交");}
        catch(IllegalArgumentException | Conflict expected) { }
    }
    public static List<KikoChecks.Suite> suites(Path dir) {
        return List.of(
            new KikoChecks.Suite("旧计划与并发修改", () -> versions(dir.resolve("versions.db"))),
            new KikoChecks.Suite("暂停、协作与三种等待", () -> holds(dir.resolve("holds.db"))),
            new KikoChecks.Suite("编辑目标、暂存与到期时间", () -> editHolds(dir.resolve("edit-holds.db"))),
            new KikoChecks.Suite("验收规则与完成周期", () -> completion(dir.resolve("completion.db"))),
            new KikoChecks.Suite("预留扣减和过期", () -> reservations(dir.resolve("reserve.db"))),
            new KikoChecks.Suite("回答格式与记忆期限", () -> answers(dir.resolve("answers.db"))),
            new KikoChecks.Suite("上下文与意图分流", () -> preview(dir)),
            new KikoChecks.Suite("调度优先级、在线过滤与父链", () -> dispatch(dir.resolve("queue.db")))
        );
    }

    private static void versions(Path file) throws Exception {
        try(var db=new AgentStore(file,()->START,()->0)){
            for(String gate:List.of("paused:true","seconds:3600",CONDITION,"paused:false")){
                long id=create(db,gate,gate+",nodes:["+NODE+"]");
                long leaf=child(task(db,id));
                var form=request(db,id,"nodes:["+NODE+",{key:'extra',title:'木材',goal:'送木材',acceptance:'查箱'}]");
                db.call(OTHER_CHAT,"edit",request(db,leaf,"title:'东站',goal:'送128个玻璃',acceptance:'盘点'"));
                try{db.call(Actor.web(),"plan",form);throw new AssertionError(gate);}
                catch(Conflict expected){ }
                assert child(task(db,id))==leaf && str(task(db,leaf),"goal").equals("送128个玻璃"):gate;
            }
            long parent=create(db,"嵌套","paused:true,nodes:["+NODE+"]");
            long middle=child(task(db,parent));
            long leaf=child(call(db,middle,"plan","nodes:["+NODE+"]"));
            var stale=request(db,parent,"nodes:["+NODE+"]");
            call(db,leaf,"pause","");
            rejected(()->db.call(OWNER,"plan",stale));
            try(var pool=Executors.newVirtualThreadPerTaskExecutor()){
                for(int round=0;round<30;round++){
                    var sync=new CyclicBarrier(2);
                    long id=create(db,"并发"+round,"");
                    var form=request(db,id,"");
                    var writes=List.of(OWNER,OTHER_CHAT).stream().map(who->pool.submit(()->{
                        sync.await();
                        try{db.call(who,who==OWNER?"pause":"cancel",form.deepCopy());return true;}
                        catch(Conflict expected){return false;}
                    })).toList();
                    assert !writes.getFirst().get().equals(writes.getLast().get());
                }
            }
        }
    }

    private static void holds(Path file) throws Exception {
        var ticks=new AtomicLong(100);
        var time=new AtomicLong(START);
        long timed,conditional,manual,child;
        try(var db=new AgentStore(file,time::get,ticks::get)){
            timed=create(db,"一小时","seconds:3600");
            conditional=create(db,"备货",CONDITION+",timeout_seconds:7200");
            manual=create(db,"只等手动","");
            db.finish(start(db,manual),"waiting","等本人唤醒",0,0);
            child=child(call(db,manual,"plan","nodes:["+NODE+"]"));
            assert !eligible(db,child) && str(task(db,manual),"state").equals("waiting");
            call(db,manual,"pause","");
            call(db,manual,"plan","nodes:["+NODE+"]");
            call(db,manual,"resume","");
            for(long id:List.of(timed,conditional,manual)){
                call(db,id,"share","member:'bob',role:'plan'");
                var review=db.call(PLAN,"edit",request(db,id,"steps:'清点',seconds:2"));
                assert str(review,"state").equals("review");
                rejected(()->call(db,id,"resume",""));
                call(db,id,"pause","");
                call(db,id,"retry","reason:'已核实步骤'");
                assert !eligible(db,id);
            }
            assert num(task(db,timed),"wake_tick")==72100;
            assert num(task(db,conditional),"deadline_tick")==144100;
            assert !eligible(db,child);
        }
        try(var db=new AgentStore(file,time::get,ticks::get)){
            assert db.eligible().isEmpty();
            var p=db.dueProbes().getFirst();
            assert p.task()==conditional;
            db.sampled(p,AgentRules.evaluate(p.rules(),List.of(AgentRules.Reading.of(99)),"all"));
            assert !eligible(db,conditional);
            time.addAndGet(3600000);
            assert !eligible(db,timed) && db.dueProbes().isEmpty();
            ticks.addAndGet(72000);
            assert eligible(db,timed) && !eligible(db,conditional) && !eligible(db,child);
            var met=db.dueProbes().getFirst();
            db.sampled(met,AgentRules.evaluate(met.rules(),List.of(AgentRules.Reading.of(100)),"all"));
            assert eligible(db,conditional);
            call(db,manual,"wake","");
            assert eligible(db,child) && !eligible(db,manual);
        }
    }

    private static void editHolds(Path file) throws Exception {
        var ticks=new AtomicLong(100);
        var clock=new AtomicLong(START);
        try(var db=new AgentStore(file,clock::get,ticks::get)){
            long scheduled=create(db,"原计划","seconds:3600");
            long conditional=create(db,"原条件",CONDITION+",timeout_seconds:7300");
            long manual=create(db,"手动","");
            db.finish(start(db,manual),"waiting","手动唤醒",0,0);
            ticks.addAndGet(250);
            String edit="title:'编辑',goal:'新目标',acceptance:'复查库存',priority:2,seconds:0,schedule:'once',start_at:''";
            for(long id:List.of(scheduled,conditional,manual)){
                call(db,id,"review","reason:'请复核'");
                call(db,id,"edit",edit);
                call(db,id,"retry","reason:'已复核，继续原等待'");
                assert !eligible(db,id):task(db,id);
            }
            assert num(task(db,scheduled),"wake_tick")==72100;
            assert num(task(db,conditional),"deadline_tick")==146100;
            assert db.dueProbes().getFirst().task()==conditional;
            rejected(()->call(db,conditional,"edit",edit.replace("seconds:0","seconds:120")));
            call(db,scheduled,"edit",edit.replace("seconds:0","seconds:120"));
            assert num(task(db,scheduled),"wake_tick")==ticks.get()+2400;
            ticks.addAndGet(2400);
            assert eligible(db,scheduled) && !eligible(db,manual) && !eligible(db,conditional);
            call(db,manual,"wake","");
            assert eligible(db,manual);
        }
    }

    private static void completion(Path file) throws Exception {
        var ticks=new AtomicLong(100);
        var time=new AtomicLong(START);
        long manual,background,verified,calendar;
        try(var db=new AgentStore(file,time::get,ticks::get)){
            String edit="title:'交付',goal:'西站640',acceptance:'核实西站'";
            for(String choice:List.of("keep","clear","replace")){
                long id=create(db,choice,"checks:["+RULE+"]");
                var unchanged=request(db,id,edit+",checks:["+RULE+"]");
                rejected(()->db.call(Actor.web(),"edit",unchanged));
                rejected(()->db.call(OWNER,"edit",unchanged));
                rejected(()->db.call(Actor.web(),"edit",request(db,id,edit)));
                var changed=request(db,id,edit+",check_policy:'"+choice+"'");
                if(choice.equals("replace"))changed.add("checks",args("checks:["+RULE.replace("x:10","x:20").replace("value:64","value:640")+"]").get("checks"));
                var result=db.call(Actor.web(),"edit",changed);
                var rules=result.getAsJsonArray("checks");
                if(choice.equals("clear"))assert rules.isEmpty();
                else assert num(rules.get(0).getAsJsonObject(),"x")== (choice.equals("keep")?10:20);
                call(db,id,"cancel","");
            }
            manual=create(db,"人工","repeat_seconds:60,steps:'复查'");
            background=create(db,"后台","repeat_seconds:60");
            verified=create(db,"实测","repeat_seconds:60,checks:["+RULE+"]");
            call(db,manual,"complete","reason:'已盘点'");
            db.finish(start(db,background),"completed","已盘点",0,0);
            call(db,verified,"complete","reason:'已盘点'");
            var p=db.dueProbes().getFirst();
            db.sampled(p,AgentRules.evaluate(p.rules(),List.of(AgentRules.Reading.of(64)),"all"));
            for(long id:List.of(manual,background,verified)){
                var saved=task(db,id);
                assert str(saved,"state").equals("waiting") && num(saved,"wake_tick")==1300;
                assert saved.getAsJsonArray("history").asList().stream()
                    .filter(e->str(e.getAsJsonObject(),"kind").equals("cycle")).count()==1;
                rejected(()->call(db,id,"complete","reason:'重复提交'"));
            }
            assert num(task(db,manual).getAsJsonArray("steps").get(0).getAsJsonObject(),"done")==0;
            var anchor=Instant.ofEpochMilli(START).atZone(ZoneId.systemDefault()).plusSeconds(10);
            calendar=create(db,"每天","schedule:'daily',start_at:'"+anchor.toLocalDateTime()+"'");
            time.addAndGet(10000);
            start(db,calendar);
            call(db,calendar,"complete","reason:'本轮完成'");
            assert num(task(db,calendar),"wake")==anchor.plusDays(1).toInstant().toEpochMilli();
            long once=create(db,"一次","");
            assert str(call(db,once,"complete","reason:'确认送达'"),"state").equals("completed");
        }
        time.addAndGet(50000);
        ticks.addAndGet(1200);
        try(var db=new AgentStore(file,time::get,ticks::get)){
            assert db.eligible().size()==3 && !eligible(db,calendar);
            for(long id:List.of(manual,background,verified)){
                var run=start(db,id);
                assert db.claim(id,run.version())==null;
            }
        }
    }

    private static void reservations(Path file) throws Exception {
        var time=new AtomicLong(START);
        try(var db=new AgentStore(file,time::get,()->0)){
            var run=start(db,create(db,"取货",""));
            db.reserve(run,"barrel","glass",64,64);
            db.reserve(run,"barrel","diamond",30,30);
            db.reserve(run,"another","diamond",64,64);
            db.consumeReserved(run,"barrel",Map.of("glass",0));
            assert db.free(0,"barrel","glass",64)==0;
            time.addAndGet(60000);
            db.consumeReserved(run,"barrel",Map.of("glass",1));
            assert db.free(0,"barrel","glass",63)==0 && db.free(0,"barrel","glass",64)==1;
            assert db.free(0,"barrel","diamond",30)==0;
            db.consumeReserved(run,"barrel",Map.of("glass",2,"diamond",32));
            assert db.free(0,"barrel","glass",64)==3 && db.free(0,"barrel","diamond",30)==30;
            assert db.free(0,"another","diamond",64)==0;
            assert db.renew(run);
            time.addAndGet(60001);
            assert db.free(0,"barrel","glass",64)==64 && db.free(0,"another","diamond",64)==64;
            call(db,run.task(),"pause","");
            rejected(()->db.consumeReserved(run,"barrel",Map.of("glass",1)));
        }
    }

    private static void answers(Path file) throws Exception {
        var single=args("mode:'single',options:['16 组','32 组']");
        for(String text:List.of("1 组","2 车","2","1 2 3","其他 选项")){
            var literal=args("answer_format:'text'");
            literal.addProperty("answer",text);
            assert AgentQuestions.resolve(single,literal).equals(text);
        }
        assert AgentQuestions.resolve(single,args("answer_format:'options',answer:'2'")).equals("32 组");
        assert AgentQuestions.resolve(single,args("answer:'1 送到东站'")).equals("16 组（补充说明）送到东站");
        rejected(()->AgentQuestions.resolve(single,args("answer_format:'options',answer:'1 组'")));
        rejected(()->AgentQuestions.resolve(single,args("answer:'其他 '")));
        rejected(()->AgentQuestions.resolve(args("mode:'confirm'"),args("answer_format:'text',answer:'确认'")));
        var time=new AtomicLong(START);
        try(var db=new AgentStore(file,time::get,()->0)){
            var memory=args("topic:'交付点',scope:'user',content:'默认东站',seconds:60");
            var m=db.call(OWNER,"remember",memory);
            var candidate=memory.deepCopy();
            candidate.addProperty("candidate",true);candidate.addProperty("seconds",3);
            var duplicate=db.call(OTHER_CHAT,"remember",candidate);
            assert num(duplicate,"version")==num(m,"version") && num(duplicate,"expires")==START+60000;
            time.addAndGet(4100);
            assert db.recall(OWNER,"交付点").contains("默认东站");
            var correction=args("id:1,version:1,topic:'交付点',content:'改到北站'");
            assert num(db.call(OTHER_CHAT,"correct",correction),"expires")==START+60000;
            rejected(()->db.call(OWNER,"correct",correction));
            memory.addProperty("content","改到北站");memory.addProperty("seconds",0);
            rejected(()->db.call(OWNER,"remember",memory));
            time.addAndGet(60000);
            assert !db.recall(OWNER,"交付点").contains("改到北站");
            var renewed=db.call(OWNER,"remember",memory);
            assert num(renewed,"id")==1 && num(renewed,"expires")==0;
            assert db.recall(OTHER_CHAT,"交付点").contains("改到北站");
            assert !db.recall(PLAN,"交付点").contains("改到北站");
            db.call(OWNER,"forget",renewed);
            rejected(()->db.call(OTHER_CHAT,"remember",memory));
        }
    }

    private static void preview(Path dir) throws Exception {
        for(var action:List.of(KikoIntent.Action.STEER,KikoIntent.Action.PROGRESS,KikoIntent.Action.CANCEL))
            assert KikoConversations.targetsRunningJob(action);
        assert !KikoConversations.targetsRunningJob(KikoIntent.Action.ASK);
        KikoTools.LiveTool live=(name,p)->Map.of("status","ok");
        var cfg=KikoChecks.AI;
        try(var preview=new KikoTools(dir.resolve("preview.db"),cfg,live,true,null);
            var real=new KikoTools(dir.resolve("actual.db"),cfg,live,true,null)){
            var before=KikoConversations.baselineRequest("test",cfg,preview,new JsonArray(),false);
            var estimate=KikoConversations.baselineRequest("test",cfg,preview,new JsonArray());
            AgentToolDefs.attach(real,live,false);
            real.enableWorkers(cfg.maxWorkers(),live);
            var actual=KikoConversations.baselineRequest("test",cfg,real,new JsonArray(),false);
            assert estimate.get("tools").equals(actual.get("tools"));
            assert preview.definitions(null).stream().anyMatch(d->str(d,"name").equals("dispatch_workers"));
            assert estimate.getAsJsonArray("tools").size()==before.getAsJsonArray("tools").size()+15;
            real.disableTools(Set.of("list_tasks"));
            KikoConversations.baselineRequest("test",cfg,real,new JsonArray());
            assert real.call("get_task","{\"id\":1}").toString().contains("ok");
        }
    }

    private static void dispatch(Path file) throws Exception {
        var ticks=new AtomicLong(100);
        var clock = new AtomicLong(START);
        try(var db=new AgentStore(file,clock::get,ticks::get)){
            AgentStateChecks.fixture(file, """
                WITH RECURSIVE ids(n) AS (SELECT 1 UNION ALL SELECT n+1 FROM ids WHERE n<1000)
                INSERT INTO tasks(owner,name,chat,title,goal,acceptance,priority,offline,state,created,updated)
                SELECT 'user-'||n,'玩家',1,'离线'||n,'盘点','复查',3,0,'queued',1,1 FROM ids
                """);
            assert db.eligible().size()<=32;
            assert db.select(new AgentQueue.Audience(Set.of(),Set.of("user-1"),"",0,0,""))==null;
            var last=db.select(new AgentQueue.Audience(Set.of("user-1000"),Set.of(),"",0,0,""));
            assert str(last,"owner").equals("user-1000");
            var alternate=db.select(new AgentQueue.Audience(Set.of("user-1","user-1000"),Set.of(),"",0,0,"user-1"));
            assert str(alternate,"owner").equals("user-1000");
            long low=create(db,"离线授权","offline:true,priority:2");
            var high=db.select(new AgentQueue.Audience(Set.of("user-1"),Set.of(),"",0,0,"user-1"));
            assert str(high,"owner").equals("user-1");
            var empty=new AgentQueue.Audience(Set.of(),Set.of(),"",0,0,"");
            assert num(db.select(empty),"id")==low;
            call(db,low,"cancel","");
            long parent=create(db,"父任务","offline:true,nodes:["+NODE+",{key:'west',title:'西站',goal:'补货',acceptance:'盘点'}]");
            var initial=db.select(empty);
            var first=start(db,num(initial,"id"));
            var parallel=new AgentQueue.Audience(Set.of(),Set.of(),"alice",parent,first.task(),"alice");
            var sibling=db.select(parallel);
            assert sibling!=null && num(sibling,"id")!=first.task() && num(sibling,"root_id")==parent;
            assert db.select(new AgentQueue.Audience(Set.of(),Set.of(),"alice",0,first.task(),"alice"))==null;
            db.finish(first,"queued","已记录本步，当前线程尚未退出",0,0);
            call(db,num(sibling,"id"),"pause","");
            assert db.select(parallel)==null : "步骤收尾时不能再次领取同一编号";
            assert num(db.select(empty),"id")==first.task();
            call(db,num(sibling,"id"),"resume","");
            var next=start(db,first.task());
            sibling=db.select(new AgentQueue.Audience(Set.of(),Set.of(),"alice",parent,next.task(),"alice"));
            call(db,parent,"pause","");
            assert db.select(empty)==null && !db.renew(next);
            assert db.claim(num(sibling,"id"),num(sibling,"version"))==null;
            var chat=db.suspend(OWNER,null,"稍后继续",false,args("progress:'待处理',seconds:1"));
            clock.addAndGet(60000);
            ticks.addAndGet(19);
            var reachable=new AgentQueue.Audience(Set.of(),Set.of("alice"),"",0,0,"");
            assert db.select(reachable)==null && db.claim(num(chat,"id"),num(chat,"version"))==null;
            ticks.incrementAndGet();
            assert db.select(empty)==null;
            assert num(db.select(reachable),"id")==num(chat,"id");
        }
    }
}
