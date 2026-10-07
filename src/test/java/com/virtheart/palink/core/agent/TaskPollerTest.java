package com.virtheart.palink.core.agent;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.virtheart.palink.entity.AgentTask;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 轮询器只做三件事：领任务、交给 runner、把结局写回队列。
 *
 * <p>要钉的是"runner 抛异常也必须收尾"：漏了收尾，那一行会永远停在 RUNNING，
 * 而 uk_agent_running 会让这个 Agent 之后每一条任务都领不走——整个 Agent 卡死。
 * 这条比"成功时标 SUCCEEDED"重要得多，所以两条都写。
 *
 * <p>poll() 用同步执行（测试里直接验调用顺序），真实并发在 runner 那一侧。
 *
 * <p>同步分支走包私有的三参构造直接传 null executor，不用 ReflectionTestUtils 写 final 字段：
 * 那个字段是 final 的，反射写它要先绕过 JDK 的 final 字段保护，而构造参数本来就是给测试留的口子。
 */
class TaskPollerTest {

    /** 失败路径必然打一条 warn（带异常栈），把它收进内存而不是刷进裸跑输出——照 TaskQueueTest 的做法。 */
    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

    private TaskQueue queue;

    private AgentRunner runner;

    private TaskPoller poller;

    @BeforeEach
    void setUp() {
        queue = mock(TaskQueue.class);
        runner = mock(AgentRunner.class);
        // executor 传 null：poll 走同步分支，没有线程调度也能断言"领取→执行→收尾"的顺序
        poller = new TaskPoller(queue, runner, null);
        logs.start();
        Logger logger = logger();
        logger.addAppender(logs);
        logger.setAdditive(false);
    }

    @AfterEach
    void tearDown() {
        Logger logger = logger();
        logger.detachAppender(logs);
        logger.setAdditive(true);
        logs.stop();
    }

    private static Logger logger() {
        return (Logger) LoggerFactory.getLogger(TaskPoller.class);
    }

    private static AgentTask task(long id) {
        AgentTask task = new AgentTask();
        task.setId(id);
        task.setAgentId(3L);
        task.setUserId(1L);
        task.setConversationId("665f0c");
        task.setStatus(TaskStates.RUNNING);
        return task;
    }

    @Test
    void 没有任务时空转不碰runner() {
        when(queue.claim()).thenReturn(null);

        poller.poll();

        verify(runner, never()).run(any());
    }

    @Test
    void 领取成功时执行并标成功() {
        when(queue.claim()).thenReturn(task(7L), (AgentTask) null);

        poller.poll();

        verify(runner).run(org.mockito.ArgumentMatchers.argThat(t -> t.getId().equals(7L)));
        verify(queue).succeed(7L);
    }

    @Test
    void runner抛异常时标失败并带上原因() {
        when(queue.claim()).thenReturn(task(7L), (AgentTask) null);
        doThrow(new IllegalStateException("模型不可用")).when(runner).run(any());

        poller.poll();

        verify(queue).fail(org.mockito.ArgumentMatchers.eq(7L),
            org.mockito.ArgumentMatchers.contains("模型不可用"));
        // 终态写进库之外还要有一条能查的日志：带 id 才能对上 cue_task 那一行，带栈才能查出是哪一步炸的
        assertThat(logs.list).singleElement().satisfies(event -> {
            assertThat(event.getLevel().levelStr).isEqualTo("WARN");
            assertThat(event.getFormattedMessage()).contains("id=7");
            assertThat(event.getThrowableProxy().getClassName()).isEqualTo(IllegalStateException.class.getName());
        });
    }

    @Test
    void runner抛异常不会让轮询器自己崩掉() {
        when(queue.claim()).thenReturn(task(7L), (AgentTask) null);
        doThrow(new RuntimeException("boom")).when(runner).run(any());
        AtomicInteger polls = new AtomicInteger();
        List<String> seen = new CopyOnWriteArrayList<>();

        for (int i = 0; i < 2; i++) {
            polls.incrementAndGet();
            poller.poll();
            seen.add("poll");
        }

        assertThat(polls.get()).isEqualTo(2);
        assertThat(seen).hasSize(2);
    }
}
