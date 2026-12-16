package top.spco.kiko.session;

import com.google.gson.*;

import java.sql.SQLException;
import java.util.*;

import static top.spco.kiko.session.AgentStore.*;

/** 构造任务列表、记忆列表、任务明细和问题快照。仅修改返回的 JSON 对象，不回写存档。 */
final class AgentQueries {
    /** 当前存档中由 {@link AgentStore} 串行访问的数据库。 */
    private final AgentDatabase db;

    /**
     * 通过存档连接读取调用方事务内的最新视图。
     *
     * @param db 当前存档中由 {@link AgentStore} 串行访问的数据库
     */
    AgentQueries(AgentDatabase db) {
        this.db = db;
    }

    /**
     * 从任务行中移除执行令牌和待核实经验，将规则和实测报告从 JSON 文本还原为结构化字段。
     *
     * @param row 直接修改的任务行，调用方应传入本次查询的独立对象
     */
    private static void unpackTask(JsonObject row) {
        row.remove("token");
        row.remove("pending_lesson");
        for (var key : List.of("checks", "conditions", "check_result", "wait_result")) {
            String json = str(row, key);
            if (json.isEmpty()) row.remove(key);
            else row.add(key, JsonParser.parseString(json));
        }
    }

    /**
     * 分页查询任务或记忆。可按归属、编号、关键词及状态过滤，显式指定其他归属时不改变当前身份。
     * <p>页码从一开始，每页至多 20 条，按更新时间和编号倒序。记忆查询排除已遗忘记录，默认也排除过期记录。
     *
     * @param actor 当前操作人的身份和会话上下文
     * @param p 包含筛选字段和可选页码的查询参数
     * @param tasks 为真时查询任务，为假时查询记忆
     * @return 含总数、页码、服务端时间和记录列表的快照，任务查询另含时区及全库待答问题数
     * @throws IllegalArgumentException 页码、编号或检索字段格式错误
     * @throws SQLException 统计结果或加载分页失败
     */
    JsonObject search(Actor actor, JsonObject p, boolean tasks) throws SQLException {
        String owner = owner(p, actor), state = str(p, "state"), scope = str(p, "scope");
        if (!tasks && (scope.equals("self") || scope.equals("world"))) owner = scope.equals("self") ? SELF : WORLD;
        String filter = " WHERE (?='*' OR owner=? OR name=? COLLATE NOCASE OR owner IN (SELECT owner FROM identities WHERE name=? COLLATE NOCASE))";
        var args = new ArrayList<Object>(List.of(owner, owner, owner, owner));
        if (tasks) {
            switch (str(p, "view")) {
                case "timers" -> filter += " AND (wake>0 OR wake_tick>0 OR start_at!='' OR repeat_seconds>0 OR state IN ('waiting_condition','verifying')"
                    + " OR (state='paused' AND suspended_state IN ('waiting_condition','verifying'))"
                    + " OR failure_kind='wait_timeout' OR (kind='chat' AND state='waiting'))";
                case "roots" -> filter += " AND parent=0";
                case "questions" -> filter += " AND EXISTS(SELECT 1 FROM agent_questions q WHERE q.task=tasks.id)";
            }
            if (num(p, "parent") > 0) {
                filter += " AND parent=? AND retired=0";
                args.add(num(p, "parent"));
            }
            if ("active".equals(state)) filter += " AND state NOT IN ('completed','cancelled')";
            else if (!state.isBlank()) {
                filter += " AND state=?";
                args.add(state);
            }
        } else {
            filter += " AND deleted=0";
            if (!scope.isBlank()) {
                filter += " AND scope=?";
                args.add(scope);
            }
            if ("candidate".equals(state)) filter += " AND confidence='candidate'";
            if ("expired".equals(state)) {
                filter += " AND expires>0 AND expires<=?";
                args.add(db.now());
            }
            else if (!"all".equals(state)) {
                filter += " AND (expires=0 OR expires>?)";
                args.add(db.now());
            }
        }
        if (num(p, "id") > 0) {
            filter += " AND id=?";
            args.add(num(p, "id"));
        }
        String q = field(p, "q", 150, false);
        if (!q.isBlank()) {
            String fields = tasks ? "title||' '||goal||' '||progress||' '||acceptance" : "topic||' '||context||' '||content";
            String extra = tasks ? " OR EXISTS(SELECT 1 FROM agent_questions a WHERE a.task=tasks.id AND instr(lower(a.question||' '||a.answer),lower(?))>0)" : "";
            filter += " AND (instr(lower(name||' '||owner||' '||" + fields + "),lower(?))>0" + extra + ")";
            if (tasks) args.add(q);
            args.add(q);
        }
        String from = " FROM " + (tasks ? "tasks" : "memories") + filter;
        var result = db.one("SELECT count(*) total" + from, args.toArray());
        result.addProperty("server_time", db.now());
        if (tasks) {
            result.addProperty("game_tick", db.tick());
            result.addProperty("zone", AgentSchedule.zoneName());
            result.addProperty("pending", num(db.one("SELECT count(*) n FROM agent_questions WHERE state='pending'"), "n"));
        }
        long page = Math.max(1, Math.min(num(p, "page"), 1000000));
        result.addProperty("page", page);
        args.add((page - 1) * 20);
        var items = db.rows("SELECT *" + from + " ORDER BY updated DESC,id DESC LIMIT 20 OFFSET ?", args.toArray());
        for (var e : items) if (tasks) unpackTask(e.getAsJsonObject());
        result.add("items", items);
        return result;
    }

    /**
     * 加载面板、命令和工具共用的任务详情，展开计划、步骤、协作者、会话、近期历史、有效预留和问题。
     *
     * @param id 任务编号
     * @return 不含内部令牌和待验收经验的任务快照
     * @throws IllegalArgumentException 任务不存在
     * @throws SQLException 读取任务或关联数据失败
     */
    JsonObject task(long id) throws SQLException {
        var t = db.taskRow(id);
        t.addProperty("game_tick", db.tick());
        unpackTask(t);
        describePlan(t);
        t.add("steps", db.rows("SELECT pos,text,done FROM task_steps WHERE task=? ORDER BY pos", id));
        t.add("collaborators", db.rows("SELECT actor,role FROM collaborators WHERE task=?", id));
        t.add("chats", db.rows("SELECT chat FROM task_chats WHERE task=? ORDER BY touched DESC LIMIT 20", id));
        t.add("history", db.rows("SELECT id,actor,kind,detail,result,created,finished FROM executions WHERE task=? ORDER BY id DESC LIMIT 30", id));
        t.add("reservations", db.rows("SELECT resource,item,count,expires FROM reservations WHERE task=? AND expires>?", id, db.now()));
        t.add("questions", unpackQuestions(db.rows("SELECT * FROM (SELECT * FROM agent_questions WHERE task=? ORDER BY id DESC LIMIT 30) ORDER BY id", id)));
        return t;
    }

    /**
     * 将当前子计划、历史分支、依赖、父任务和阻止执行的上级信息附加到快照。
     *
     * @param task 已移除内部字段的任务对象，结果直接写入此对象
     * @throws SQLException 加载依赖关系或祖先信息失败
     */
    private void describePlan(JsonObject task) throws SQLException {
        long id = num(task, "id");
        var children = db.rows("""
            SELECT id,node_key,title,goal,acceptance,checks,fallback,state,checked,progress,reason,retries,
                   retry_limit,failure_kind,version FROM tasks WHERE parent=? AND retired=0 ORDER BY id
            """, id);
        var dependencies = db.rows("""
            SELECT r.id,r.node_key,r.title,r.state,r.progress,r.check_result FROM task_dependencies d JOIN tasks r ON r.id=d.prerequisite
            WHERE d.task=? ORDER BY r.id
            """, id);
        for (var entry : dependencies) {
            var item = entry.getAsJsonObject();
            String evidence = str(item, "check_result");
            if (evidence.isEmpty()) item.remove("check_result");
            else item.add("check_result", JsonParser.parseString(evidence));
        }
        int done = 0;
        if (!children.isEmpty()) {
            var byId = new HashMap<Long, JsonArray>();
            for (var e : children) {
                var c = e.getAsJsonObject();
                c.add("checks", JsonParser.parseString(str(c, "checks")));
                if (AgentTaskState.of(c) == AgentTaskState.COMPLETED) done++;
                var list = new JsonArray();
                byId.put(num(c, "id"), list);
                c.add("depends_on", list);
            }
            var refs = db.rows("""
                SELECT d.task,r.node_key FROM task_dependencies d JOIN tasks c ON c.id=d.task
                JOIN tasks r ON r.id=d.prerequisite WHERE c.parent=? AND c.retired=0 ORDER BY r.id
                """, id);
            for (var e : refs) {
                var r = e.getAsJsonObject();
                byId.get(num(r, "task")).add(str(r, "node_key"));
            }
        }
        task.add("children", children);
        task.addProperty("children_done", done);
        task.addProperty("children_remaining", children.size() - done);
        task.add("dependencies", dependencies);
        task.add("previous_children", db.rows("""
            SELECT id,node_key,title,state,substr(progress,1,240) progress,substr(reason,1,160) reason FROM tasks
            WHERE parent=? AND retired=1 ORDER BY id DESC LIMIT 16
            """, id));
        if (num(task, "parent") > 0) {
            var parent = db.one("SELECT id,goal,acceptance,title,state,version FROM tasks WHERE id=?", num(task, "parent"));
            task.add("parent_task", parent);
            var holds = db.rows("""
                WITH RECURSIVE parents(id,parent,state) AS (
                  SELECT id,parent,state FROM tasks WHERE id=?
                  UNION ALL SELECT t.id,t.parent,t.state FROM tasks t JOIN parents p ON p.parent=t.id
                ) SELECT id,state FROM parents WHERE state!='waiting_children' LIMIT 1
                """, num(task, "parent"));
            if (!holds.isEmpty() && !AgentTaskState.of(task).terminal()) task.add("held_by", holds.get(0));
        }
    }

    /**
     * 为后台执行裁剪快照，移除协作者和会话列表，最多保留最近八条执行记录。
     * <p>对于周期任务，排除上一轮的执行历史和早于上一轮结束时间的问题。原始历史保留供人工查询。
     *
     * @param run 调用方已验证的步骤凭据
     * @return 当前步骤可使用的任务快照
     * @throws IllegalArgumentException 目标任务不存在
     * @throws SQLException 查询执行历史或周期边界失败
     */
    JsonObject executionTask(Run run) throws SQLException {
        var t = task(run.task());
        t.remove("collaborators");
        t.remove("chats");
        var history = t.getAsJsonArray("history");
        while (history.size() > 8) history.remove(history.size() - 1);
        // 供人工查看的历史完整保留，上一周期的答复不能作为新一轮的确认。
        if (AgentTaskState.recurring(t)) {
            long last = num(db.one("SELECT coalesce(max(id),0) n FROM executions WHERE task=? AND kind='cycle'", run.task()), "n");
            if (last > 0) {
                long end = num(db.one("SELECT finished FROM executions WHERE id=?", last), "finished");
                history.asList().removeIf(e -> num(e.getAsJsonObject(), "id") <= last);
                t.getAsJsonArray("questions").asList().removeIf(e -> num(e.getAsJsonObject(), "created") < end);
            }
        }
        return t;
    }

    /**
     * 将每道问题的选项文本还原为 JSON 数组。
     *
     * @param list 本次查询返回的问题列表，将被原地修改
     * @return 同一个列表，选项已展开
     */
    private static JsonArray unpackQuestions(JsonArray list) {
        for (var item : list) {
            var q = item.getAsJsonObject();
            q.add("options", JsonParser.parseString(str(q, "options")));
        }
        return list;
    }

    /**
     * 加载问题及其任务版本、委托人和任务类型，用于校验回答身份和并发修改。
     *
     * @param id 问题编号
     * @return 包含原会话信息与选项的问题快照
     * @throws IllegalArgumentException 问题不存在
     * @throws SQLException 读取问题或所属任务失败
     */
    JsonObject question(long id) throws SQLException {
        var items = unpackQuestions(db.rows("""
            SELECT q.*,t.name,t.owner,t.title,t.version,t.kind FROM agent_questions q
            JOIN tasks t ON q.task=t.id WHERE q.id=?
            """, id));
        if (items.isEmpty()) throw new IllegalArgumentException("找不到这个问题。");
        return items.get(0).getAsJsonObject();
    }

    /**
     * 读取指定委托人仍需回答的问题，包含提交时可回传的任务版本。
     *
     * @param owner 委托人标识，{@code *} 表示所有人
     * @return 按编号升序排列的前 50 个待答问题
     * @throws SQLException 加载待答列表失败
     */
    JsonArray pending(String owner) throws SQLException {
        return unpackQuestions(db.rows("""
            SELECT q.*,t.name,t.owner,t.title,t.version,t.kind FROM agent_questions q
            JOIN tasks t ON q.task=t.id WHERE q.state='pending' AND (?='*' OR t.owner=?)
            ORDER BY q.id LIMIT 50
            """, owner, owner));
    }

}
