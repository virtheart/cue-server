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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 轮询器只做三件事：领任务、交给 runner、把结局写回队列。
 *
 * <p>要钉的是"runner 抛异常也必须收尾"：漏了收尾，那一行会永远停在 RUNNING，
 * 而 uk_agent_running 会让这个 Agent 之后每一条任务都领不走——整个 Agent 卡死。
 * 这条比"成功时标 SUCCEEDED"重要得多，所以两条都写；抛的是 {@code Error} 时同样收尾（并且原样抛出去）。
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
        // 一轮只领一条：claim 在这条里被调一次，也只该被调一次（写成 while 一次领干，下一条测试的 times(1) 先红）。
        // 空手那一轮要安静得像没有发生过：没有候选、该 Agent 正忙、被别人抢先都是正常排队，一行日志都不该有
        verify(queue, times(1)).claim();
        assertThat(logs.list).isEmpty();
    }

    @Test
    void 领取成功时执行并标成功() {
        when(queue.claim()).thenReturn(task(7L), (AgentTask) null);

        poller.poll();

        verify(runner).run(org.mockito.ArgumentMatchers.argThat(t -> t.getId().equals(7L)));
        verify(queue).succeed(7L);
        // 领到一条就收工：这一轮只许 claim 一次——stub 备的那条 null 就是给 while 写法准备的陷阱，
        // 一次领干会调用两次并在这里红。成功路径同样不许说话：轮询器在裸跑输出里应当是沉默的
        verify(queue, times(1)).claim();
        assertThat(logs.list).isEmpty();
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

    /**
     * Error 也要收尾，而且不能被吞掉。
     *
     * <p>生产路径上 runAndSettle 跑在 executor 的 Future 里，没有人 get() 那个 Future：只接 RuntimeException 时，
     * 从 provider 装配层穿出来的 {@code NoClassDefFoundError} 会连一行日志都不留，状态停在 RUNNING，
     * {@code uk_agent_running} 从此把这个 Agent 的每条任务卡住（这类 Error 的真实形态记在
     * {@code K8sClusterRegisterTest} 的类注释里）。Task 14 的回收器还不存在，所以收尾必须在这里做。
     *
     * <p>抛出的是同一个 Error：装配坏了不能被伪装成"这条任务失败了"，那条日志只是不留孤儿行的副产品。
     */
    @Test
    void runner抛Error时同样收尾并把Error原样抛出去() {
        when(queue.claim()).thenReturn(task(7L), (AgentTask) null);
        doThrow(new NoClassDefFoundError("io/agentscope/core/Model")).when(runner).run(any());

        assertThatThrownBy(() -> poller.poll()).isInstanceOf(NoClassDefFoundError.class);

        verify(queue).fail(org.mockito.ArgumentMatchers.eq(7L),
            org.mockito.ArgumentMatchers.contains("NoClassDefFoundError"));
        verify(queue, never()).succeed(any());
        assertThat(logs.list).singleElement().satisfies(event -> {
            assertThat(event.getLevel().levelStr).isEqualTo("ERROR");
            assertThat(event.getFormattedMessage()).contains("id=7");
            assertThat(event.getThrowableProxy().getClassName()).isEqualTo(NoClassDefFoundError.class.getName());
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
