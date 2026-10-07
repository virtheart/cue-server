package com.virtheart.palink.mapper;

import com.github.yulichang.base.MPJBaseMapper;
import com.virtheart.palink.entity.AgentTask;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * 任务队列 Mapper。
 *
 * <p>领取与串行分开做：领取查询用 {@code FOR UPDATE OF t SKIP LOCKED} 跳过被别的 worker 锁住的候选
 * ——但这**只在这条语句真的活在一件事务里时成立**（autocommit 下语句返回就把锁放了，谁也跳不过去），
 * 所以调用方是 {@code TaskQueue.claim()} 的 {@code REQUIRES_NEW} 事务，不是随便哪个读；
 * 串行本身由 {@code uk_agent_running} 唯一键仲裁——绕开查询直接 UPDATE 也会撞 1062。
 *
 * <p>这里手写 SQL 而不是 Wrappers：MyBatis-Plus 拼不出 FOR UPDATE … SKIP LOCKED，
 * 也拼不出带 NOT EXISTS 自表子查询的锁定读。逻辑删除条件在 SQL 里自己带上。
 */
@Mapper
public interface AgentTaskMapper extends MPJBaseMapper<AgentTask> {

    /**
     * 取下一条可领取的任务 id：状态 QUEUED，且它所属 Agent 当前没有 RUNNING 任务。
     *
     * <p>候选先在派生表里定下来，再由外层锁定读只锁它真正取走的那一行。这个形状是实测逼出来的，
     * 不是审美：8.0.32 同一张表、两个并发会话，写成"一条带回 ORDER BY 的锁定读"时
     * MySQL 要先把候选全扫进临时表排序，于是**扫到的每一行都被加上 X 锁**（实测 12 把锁，
     * 连无关 Agent 的 {@code markRunning} 都会撞 1205 锁等待）；改成现在这个形状后只剩
     * 表级 IX + 返回行的那把主键 X（实测 2 把锁），第二个 worker 才真的"跳"到下一条候选
     * （实测拿到的是别的 id 而不是空）。派生表的窗口取 3：够两三个 worker 各拿一条，
     * 又不至于把锁面重新放大——窗口本身不加锁，锁只发生在外层。
     * 队首三条恰好都被别人锁着时这一条就空手返回 null，那是正常的"这轮没抢到"，不是错误。
     *
     * @return 任务 id；没有可领取的返回 null
     */
    @Select("""
        SELECT t.id FROM cue_task t
         JOIN (SELECT x.id, x.seq FROM cue_task x
                WHERE x.status = 'QUEUED' AND x.deleted = 0
                  AND NOT EXISTS (SELECT 1 FROM cue_task y
                                  WHERE y.agent_id = x.agent_id AND y.status = 'RUNNING' AND y.deleted = 0)
                ORDER BY x.seq LIMIT 3) c ON c.id = t.id
         ORDER BY c.seq LIMIT 1
         FOR UPDATE OF t SKIP LOCKED
        """)
    Long selectClaimableId();

    /**
     * 把它变成 RUNNING。同 Agent 已有 RUNNING 时，生成列唯一键抛 {@code DuplicateKeyException}。
     *
     * @param id 任务 id
     * @return 影响行数；0 表示被别人抢先了
     */
    @Update("UPDATE cue_task SET status = 'RUNNING', start_time = NOW(3) "
        + "WHERE id = #{id} AND status = 'QUEUED' AND deleted = 0")
    int markRunning(@Param("id") Long id);

    /**
     * 收尾。
     *
     * @param id     任务 id
     * @param status 终态
     * @param error  失败摘要，没有就空串
     * @return 影响行数
     */
    @Update("UPDATE cue_task SET status = #{status}, error = #{error}, end_time = NOW(3) "
        + "WHERE id = #{id} AND status = 'RUNNING' AND deleted = 0")
    int finish(@Param("id") Long id, @Param("status") String status, @Param("error") String error);
}
