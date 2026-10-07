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
 * <p>领取与串行分开做：领取查询用 {@code FOR UPDATE OF t SKIP LOCKED} 跳过被别的 worker 锁住的候选；
 * 串行由 {@code uk_agent_running} 唯一键仲裁——绕开查询直接 UPDATE 也会撞 1062。
 *
 * <p>这里手写 SQL 而不是 Wrappers：MyBatis-Plus 拼不出 FOR UPDATE … SKIP LOCKED，
 * 也拼不出带 NOT EXISTS 自表子查询的锁定读。逻辑删除条件在 SQL 里自己带上。
 */
@Mapper
public interface AgentTaskMapper extends MPJBaseMapper<AgentTask> {

    /**
     * 取下一条可领取的任务 id：状态 QUEUED，且它所属 Agent 当前没有 RUNNING 任务。
     *
     * @return 任务 id；没有可领取的返回 null
     */
    @Select("""
        SELECT t.id FROM cue_task t
         WHERE t.status = 'QUEUED' AND t.deleted = 0
           AND NOT EXISTS (SELECT 1 FROM cue_task r
                            WHERE r.agent_id = t.agent_id AND r.status = 'RUNNING' AND r.deleted = 0)
         ORDER BY t.seq LIMIT 1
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
