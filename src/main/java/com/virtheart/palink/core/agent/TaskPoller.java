package com.virtheart.palink.core.agent;

import com.virtheart.palink.entity.AgentTask;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 任务轮询器：把 QUEUED 变成 RUNNING 并交给 runner 执行。
 *
 * <p>并发不再决定 1:1：串行由 {@code uk_agent_running} 与领取查询判，这里只是别占着调度线程等模型。
 * 线程数与原来 {@code AgentReplyService} 里的 4 一致，改的是"从消息到达直接 submit"变成"从队列领取"。
 *
 * <p>{@code executor} 为 null 时同步执行——那是单测留下的口子（见 TaskPollerTest），
 * 生产路径永远有值。
 */
@Slf4j
@Component
public class TaskPoller {

    private final TaskQueue taskQueue;

    private final AgentRunner runner;

    private final ExecutorService executor;

    /**
     * 生产入口：自建 4 线程池。
     *
     * <p>{@code @Autowired} 写在这条而不是下面那条三参构造：容器里没有 {@code ExecutorService}
     * 这个类型的 bean——Boot 自动配置的是 {@code ThreadPoolTaskExecutor}，它在 Spring 7 里只实现
     * {@code TaskExecutor}（{@code Executor}），不实现 {@code ExecutorService}。
     * 标注挪到三参那条会启动即失败；而那条本来就是测试口子（executor 传 null 走同步分支），
     * 也不该让 Spring 选中它——那会把生产路径变成占着调度线程跑模型。
     */
    @Autowired
    public TaskPoller(TaskQueue taskQueue, AgentRunner runner) {
        this(taskQueue, runner, Executors.newFixedThreadPool(4, runnable -> {
            Thread thread = new Thread(runnable, "agent-task");
            thread.setDaemon(true);
            return thread;
        }));
    }

    /**
     * @param taskQueue 队列
     * @param runner    执行者
     * @param executor  执行线程池；测试传 null 走同步分支
     */
    TaskPoller(TaskQueue taskQueue, AgentRunner runner, ExecutorService executor) {
        this.taskQueue = taskQueue;
        this.runner = runner;
        this.executor = executor;
    }

    /**
     * 领一条并执行。没有任务就立刻返回。
     *
     * <p>{@code claim()} 返回 null **不是失败**：那三种结局（没有候选、该 Agent 正忙、被别人抢先）
     * 都是正常排队，一行日志都不该有。窗口取 3 意味着第四个并发 worker 会空手一轮，
     * 下一轮（2 秒后）自然补上——别把它写成 warn/error，也别为此加重试。
     *
     * <p>一轮只领一条：同 Agent 串行意味着同一轮领多条也不会更并行，
     * 而把节奏交给 fixedDelay 才不会出现"一次 poll 打满线程池"的抖动。
     *
     * <p>这里**不加事务**：领取的事务在 {@code TaskQueue.claim()} 里，短到只有三步；
     * runner 要跑几十秒，把它包进任何事务都会让行锁挂在那儿。
     */
    @Scheduled(fixedDelayString = "${palink.sandbox.poll-interval-ms:2000}",
        initialDelayString = "${palink.sandbox.poll-initial-delay-ms:5000}")
    public void poll() {
        AgentTask task = taskQueue.claim();
        if (task == null) {
            return;
        }
        if (executor == null) {
            runAndSettle(task);
            return;
        }
        executor.submit(() -> runAndSettle(task));
    }

    /**
     * 执行一条任务并把结局写回队列：正常返回标 SUCCEEDED，抛出去的东西一律落成 FAILED。
     *
     * <p>收尾是这个方法的全部意义 —— 漏了收尾那一行就永远停在 RUNNING，
     * {@code uk_agent_running} 会把这个 Agent 之后每一条任务都卡住（整个 Agent 死锁），
     * 而崩在池子里的线程没人会去 get() 它的 Future，所以这里必须自己兜住。
     */
    private void runAndSettle(AgentTask task) {
        try {
            runner.run(task);
            // succeed 与 run 在同一个 try 里：这条写万一失败会落到下面的 catch，记成 FAILED ——
            // 回复其实已经进会话了，但留一条"跑完了却没人收尾"的 RUNNING 更糟（它还占死这个 Agent 的执行位）。
            taskQueue.succeed(task.getId());
        }
        catch (Error err) {
            // NoClassDefFoundError / ExceptionInInitializerError 这类是从 provider 装配层穿出来的（本仓库已记过它的真实
            // 形态，见 K8sClusterRegisterTest 的类注释）。只接 RuntimeException 时它会消失在没人 observe 的 Future 里：
            // 日志一行都不留、状态停在 RUNNING、这个 Agent 从此卡死；而 Task 14 的回收器现在还不存在。
            // 这里先把它收尾，但**不吞**——Error 原样抛出去：装配坏了不能被伪装成"这条任务失败了"。
            log.error("任务遇到 Error，已按 FAILED 收尾 id={} agent={}", task.getId(), task.getAgentId(), err);
            taskQueue.fail(task.getId(), err.getClass().getSimpleName() + ": " + err.getMessage());
            throw err;
        }
        catch (RuntimeException ex) {
            log.warn("任务执行失败 id={} agent={}", task.getId(), task.getAgentId(), ex);
            taskQueue.fail(task.getId(), ex.getClass().getSimpleName() + ": " + ex.getMessage());
        }
    }
}
