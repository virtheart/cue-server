package com.virtheart.palink.core.agent;

import com.virtheart.palink.entity.AgentTask;
import com.virtheart.palink.mapper.AgentTaskMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DuplicateKeyException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 领取得不到任务的三种结局都要安静：没有候选、该 Agent 正忙（唯一键拦下）、被别人抢先。
 *
 * <p>"正忙"这一条最容易被写成"当作失败"，那样一次正常排队会变成一条错误日志加一次重试风暴。
 * 这里断言 claim() 返回 null 且没有任何 finish 收尾——它没开始过，不该被写终态。
 *
 * <p>唯一键本身的行为不在这里验（那是库的事），见门控的 SandboxConstraintTest。
 */
class TaskQueueTest {

    private AgentTaskMapper mapper;

    private TaskQueue queue;

    @BeforeEach
    void setUp() {
        mapper = mock(AgentTaskMapper.class);
        queue = new TaskQueue(mapper);
    }

    @Test
    void 没有可领取的任务时返回空() {
        when(mapper.selectClaimableId()).thenReturn(null);

        assertThat(queue.claim()).isNull();
        // 用 any() 而不是 anyLong()：anyLong() 不匹配 null，实现真把 null 递给 mapper 也验不出来
        verify(mapper, never()).markRunning(any());
    }

    @Test
    void 领取成功时回读整行() {
        when(mapper.selectClaimableId()).thenReturn(7L);
        when(mapper.markRunning(7L)).thenReturn(1);
        AgentTask row = new AgentTask();
        row.setId(7L);
        row.setStatus(TaskStates.RUNNING);
        when(mapper.selectById(7L)).thenReturn(row);

        assertThat(queue.claim()).isSameAs(row);
    }

    @Test
    void 该Agent已有RUNNING时按唯一键冲突安静退出而不是报错() {
        when(mapper.selectClaimableId()).thenReturn(7L);
        when(mapper.markRunning(7L)).thenThrow(new DuplicateKeyException("uk_agent_running"));

        assertThat(queue.claim()).isNull();
        verify(mapper, never()).finish(anyLong(), any(), any());
    }

    @Test
    void 被别人抢先时同样安静退出且不回读() {
        when(mapper.selectClaimableId()).thenReturn(7L);
        when(mapper.markRunning(7L)).thenReturn(0);

        assertThat(queue.claim()).isNull();
        verify(mapper, never()).selectById(anyLong());
    }

    @Test
    void 入队带上会话与消息序号并落成QUEUED() {
        when(mapper.insert(any(AgentTask.class))).thenAnswer(invocation -> {
            AgentTask row = invocation.getArgument(0, AgentTask.class);
            row.setId(9L);
            return 1;
        });

        AgentTask task = queue.enqueue(3L, 1L, "665f0c", 42L);

        assertThat(task.getAgentId()).isEqualTo(3L);
        assertThat(task.getUserId()).isEqualTo(1L);
        assertThat(task.getConversationId()).isEqualTo("665f0c");
        assertThat(task.getSeq()).isEqualTo(42L);
        assertThat(task.getStatus()).isEqualTo(TaskStates.QUEUED);
        assertThat(task.getTriggerType()).isEqualTo("USER");
        assertThat(task.getError()).isEmpty();
    }

    @Test
    void 收尾把RUNNING写成终态与原因() {
        queue.succeed(7L);

        verify(mapper).finish(eq(7L), eq(TaskStates.SUCCEEDED), eq(""));
    }

    @Test
    void 失败原因超500字符时截断而不是撞列宽() {
        String reason = "x".repeat(900);

        queue.fail(7L, reason);

        ArgumentCaptor<String> error = ArgumentCaptor.forClass(String.class);
        verify(mapper).finish(eq(7L), eq(TaskStates.FAILED), error.capture());
        assertThat(error.getValue()).hasSize(500);
    }
}
