package com.virtheart.palink.core.agent;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.virtheart.palink.entity.AgentTask;
import com.virtheart.palink.mapper.AgentTaskMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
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
 * <p>唯一的例外是"已经占上 RUNNING 却回读不到行"：那条必须收尾，否则这个 Agent 的执行位
 * 永远空占着（见 领取后回读不到行时就地标FAILED 那一条）。
 *
 * <p>所有 never() 校验一律用 any()：anyLong() 不匹配 null，实现真把 null 递给 mapper 也验不出来。
 *
 * <p>唯一键本身的行为不在这里验（那是库的事），见门控的 SandboxConstraintTest。
 */
class TaskQueueTest {

    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

    private AgentTaskMapper mapper;

    private TaskQueue queue;

    @BeforeEach
    void setUp() {
        mapper = mock(AgentTaskMapper.class);
        queue = new TaskQueue(mapper);
        logs.start();
        Logger logger = logger();
        logger.addAppender(logs);
        logger.setAdditive(false);     // 只收进内存里的列表，不把 warn 刷进裸跑输出
    }

    @AfterEach
    void tearDown() {
        Logger logger = logger();
        logger.detachAppender(logs);
        logger.setAdditive(true);
        logs.stop();
    }

    private static Logger logger() {
        return (Logger) LoggerFactory.getLogger(TaskQueue.class);
    }

    @Test
    void 没有可领取的任务时返回空() {
        when(mapper.selectClaimableId()).thenReturn(null);

        assertThat(queue.claim()).isNull();
        // 上一轮的 M1 变异（删掉 id==null 守卫）就是从这条断言溜过去的：匹配器换成 any() 才钉得住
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
        verify(mapper, never()).finish(any(), any(), any());
        // 正忙这条没占上槽位，也就不该有回读；只靠 isNull() 判不出（未打桩的 selectById 本来就返回 null）
        verify(mapper, never()).selectById(any());
    }

    @Test
    void 被别人抢先时同样安静退出且不回读() {
        when(mapper.selectClaimableId()).thenReturn(7L);
        when(mapper.markRunning(7L)).thenReturn(0);

        assertThat(queue.claim()).isNull();
        verify(mapper, never()).selectById(any());
        verify(mapper, never()).finish(any(), any(), any());
    }

    @Test
    void 领取后回读不到行时就地标FAILED而不是留一个占位的RUNNING() {
        when(mapper.selectClaimableId()).thenReturn(7L);
        when(mapper.markRunning(7L)).thenReturn(1);
        // 占上 RUNNING 与回读之间那一步，行被软删了：槽位已经占了，回读却拿到 null
        when(mapper.selectById(7L)).thenReturn(null);
        when(mapper.finish(any(), any(), any())).thenReturn(1);

        assertThat(queue.claim()).isNull();
        verify(mapper).finish(eq(7L), eq(TaskStates.FAILED), eq("领取后回读失败"));
        assertThat(logs.list).singleElement().satisfies(event -> {
            assertThat(event.getLevel().levelStr).isEqualTo("WARN");
            assertThat(event.getFormattedMessage()).contains("领取后回读不到行");
        });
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
        when(mapper.finish(any(), any(), any())).thenReturn(1);

        queue.succeed(7L);

        verify(mapper).finish(eq(7L), eq(TaskStates.SUCCEEDED), eq(""));
    }

    @Test
    void 失败原因超500字符时截断而不是撞列宽() {
        when(mapper.finish(any(), any(), any())).thenReturn(1);
        String reason = "x".repeat(900);

        queue.fail(7L, reason);

        ArgumentCaptor<String> error = ArgumentCaptor.forClass(String.class);
        verify(mapper).finish(eq(7L), eq(TaskStates.FAILED), error.capture());
        assertThat(error.getValue()).hasSize(500);
    }

    @Test
    void 收尾落在非RUNNING行上时留下告警而不是默默丢掉行数() {
        // finish 返回 0 行只有一种解释：那条已经不是 RUNNING 了——这是孤儿唯一留下的痕迹
        when(mapper.finish(any(), any(), any())).thenReturn(0);

        queue.succeed(7L);

        assertThat(logs.list).singleElement().satisfies(event -> {
            assertThat(event.getLevel().levelStr).isEqualTo("WARN");
            assertThat(event.getFormattedMessage()).contains("没落在 RUNNING 行上");
            assertThat(event.getArgumentArray()).containsExactly(7L, TaskStates.SUCCEEDED);
        });
    }

    @Test
    void 收尾落在RUNNING行上时不刷日志() {
        when(mapper.finish(any(), any(), any())).thenReturn(1);

        queue.fail(7L, "沙盒没起来");

        assertThat(logs.list).isEmpty();
    }

    /**
     * 钉住两件事：claim 必须自己在事务里（否则那条 FOR UPDATE 语句返回就放锁，SKIP LOCKED 形同装饰），
     * 而且必须是 REQUIRES_NEW（外层若已有事务，正忙那条路的 1062 会变成 1205 锁等待，
     * 抛出的是本方法不接的 CannotAcquireLockException —— 一次正常排队变成异常风暴）。
     *
     * <p>这里用反射读注解而不是起 Spring：唯一的持久办法需要一个能连的库，那是门控测试的活
     * （见 Task 16）；而"注解被删/被改成 REQUIRED"这种回归，两行反射就拦得住。
     */
    @Test
    void 领取必须是独立短事务且不许把执行包进去() throws NoSuchMethodException {
        Transactional tx = TaskQueue.class.getMethod("claim").getAnnotation(Transactional.class);

        assertThat(tx).as("claim() 上的 @Transactional 被删掉了").isNotNull();
        assertThat(tx.propagation()).isEqualTo(Propagation.REQUIRES_NEW);
        assertThat(TaskPoller.class.getMethod("poll").getAnnotation(Transactional.class))
            .as("poll() 不许加事务：runner 要跑几十秒，锁会挂在那儿").isNull();
    }
}
