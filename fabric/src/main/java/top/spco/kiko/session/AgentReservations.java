package top.spco.kiko.session;

import java.sql.SQLException;
import java.util.List;
import java.util.Map;

import static top.spco.kiko.session.AgentStore.*;

/** 按任务、资源和物品登记库存预留。执行者的写入由调用方先验证执行权，任务离开执行态时在同一事务中释放预留。 */
final class AgentReservations {
    /** 从最近一次成功预留开始计算的有效时长，单位为毫秒。 */
    private static final long TTL_MS = 120_000;
    /** 当前存档中由 {@link AgentStore} 串行访问的数据库。 */
    private final AgentDatabase db;

    /**
     * 使用与任务状态相同的存档连接登记预留。
     *
     * @param db 当前存档中由 {@link AgentStore} 串行访问的数据库
     */
    AgentReservations(AgentDatabase db) {
        this.db = db;
    }

    /**
     * 检查当前存档是否有未到期的预留。
     *
     * @return 至少一项预留仍有效时为真
     * @throws SQLException 读取预留失败
     */
    boolean any() throws SQLException {
        return !db.rows("SELECT 1 FROM reservations WHERE expires>? LIMIT 1", db.now()).isEmpty();
    }

    /**
     * 检查同一资源是否已被其他任务预留，不限制物品种类。
     *
     * @param task 任务编号
     * @param resource 容器或库存的资源标识
     * @return 其他任务在该资源有未过期预留时为真
     * @throws SQLException 查询资源占用失败
     */
    boolean heldByOther(long task, String resource) throws SQLException {
        return !db.rows("SELECT 1 FROM reservations WHERE task!=? AND resource=? AND expires>? LIMIT 1",
            task, resource, db.now()).isEmpty();
    }

    /**
     * 取现场可分配量与请求量中的较小值。正数结果会覆盖同一任务、资源和物品的旧记录，零不会清除已有预留。
     *
     * @param task 任务编号
     * @param resource 容器或库存的资源标识
     * @param item 物品标识
     * @param available 现场可用的物品数量
     * @param count 本次希望预留的数量
     * @return 本次分配的数量，调用方应传入非负请求量
     * @throws SQLException 计算可用量或登记预留失败
     */
    int reserve(long task, String resource, String item, int available, int count) throws SQLException {
        int granted = Math.min(free(task, resource, item, available), count);
        if (granted > 0) {
            db.change("INSERT OR REPLACE INTO reservations VALUES(?,?,?,?,?)",
                task, resource, item, granted, db.now() + TTL_MS);
        }
        return granted;
    }

    /**
     * 计算当前任务能使用的数量，忽略本任务自己的预留和已经过期的记录。
     *
     * @param task 任务编号
     * @param resource 容器或库存的资源标识
     * @param item 物品标识
     * @param available 现场可用的物品数量
     * @return 现场数量扣除其他任务有效预留后的余额，最低为零
     * @throws SQLException 统计占用失败
     */
    int free(long task, String resource, String item, int available) throws SQLException {
        var row = db.one("""
            SELECT coalesce(sum(count),0) n FROM reservations WHERE task!=? AND resource=? AND item=? AND expires>?
            """, task, resource, item, db.now());
        return (int) Math.max(0, available - num(row, "n"));
    }

    /**
     * 读取指定任务在资源内预留的物品标识。
     *
     * @param task 任务编号
     * @param resource 容器或库存的资源标识
     * @return 未到期的物品标识列表，任务编号为零时返回空列表
     * @throws SQLException 读取预留失败
     */
    List<String> items(long task, String resource) throws SQLException {
        if (task == 0) return List.of();
        return db.rows("SELECT item FROM reservations WHERE task=? AND resource=? AND expires>?",
                task, resource, db.now()).asList().stream()
            .map(e -> str(e.getAsJsonObject(), "item"))
            .toList();
    }

    /**
     * 按实际移出数量逐项扣减，取完时删除对应记录。非正数量会被忽略，部分取出不会延长预留。
     *
     * @param task 任务编号
     * @param resource 容器或库存的资源标识
     * @param moved 物品标识到实际移出数量的映射
     * @throws SQLException 扣减预留失败，应回滚同一批操作
     */
    void consume(long task, String resource, Map<String, Integer> moved) throws SQLException {
        for (var entry : moved.entrySet()) {
            int count = entry.getValue();
            if (count <= 0) continue;
            String item = entry.getKey();
            int deleted = db.change("DELETE FROM reservations WHERE task=? AND resource=? AND item=? AND count<=?",
                task, resource, item, count);
            if (deleted == 0) {
                db.change("UPDATE reservations SET count=count-? WHERE task=? AND resource=? AND item=?",
                    count, task, resource, item);
            }
        }
    }

    /**
     * 释放一个任务占用的全部资源，不影响其他任务。
     *
     * @param task 任务编号
     * @throws SQLException 删除预留失败
     */
    void release(long task) throws SQLException {
        db.change("DELETE FROM reservations WHERE task=?", task);
    }

    /**
     * 清理到期的预留以及已不属于运行中任务的预留。
     *
     * @throws SQLException 清理预留失败
     */
    void expire() throws SQLException {
        db.change("""
            DELETE FROM reservations WHERE expires<=? OR NOT EXISTS (
                SELECT 1 FROM tasks WHERE id=reservations.task AND state='running'
            )
            """, db.now());
    }
}
