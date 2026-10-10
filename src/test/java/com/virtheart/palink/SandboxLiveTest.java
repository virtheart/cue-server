package com.virtheart.palink;

import com.virtheart.palink.core.sandbox.ExecResult;
import com.virtheart.palink.core.sandbox.SandboxLifecycle;
import com.virtheart.palink.core.sandbox.SandboxStates;
import com.virtheart.palink.entity.Sandbox;
import com.virtheart.palink.mapper.SandboxMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 端到端：对真集群起一个 DEV 沙盒、跑一句 python3、停掉后断言 Pod 真的没了（spec §8）。
 *
 * <p>跑法（他执行；先 source .env：库与集群凭据从那里注入）：
 * <pre>
 * cd CueServer &amp;&amp; set -a &amp;&amp; . ./.env &amp;&amp; set +a
 * kubectl create namespace palink-sandbox --dry-run=client -o yaml | kubectl apply -f -
 * mvn -q -Dtest=SandboxLiveTest -Dpalink.sandbox.live=true \
 *     -Dpalink.test.agent-id=9101 -Dpalink.test.user-id=1 test
 * kubectl -n palink-sandbox get pods        # 期望没有 sbx-a9101-* 残留
 * </pre>
 * 期望：PASS；账本里 agent 9101 那一行 {@code state=RELEASED}、{@code released_at} 非空
 * （finally 里以空串停的，M10 的口径）。agent 9101 与正式任务空间错开，跑完不留非终态行。
 *
 * <p>它覆盖单测覆盖不了的四件事：fabric8 真建 Pod、readiness 探针生效、
 * <b>pod proxy 带不带凭据</b>（Task 12 Step 5 的那个未知项，这一跑就是它的判决）、
 * 以及删完之后集群里真没留下东西。若 pod proxy 返回 401/403：按 Task 12 Step 5 的说明
 * 给发请求那一侧显式带 {@code Authorization} 后重跑，<b>不要改测试绕过去</b>
 * （凭据形状的四条实测写在 {@code deploy/sandbox/README.md} 的"Task 12 已经定下来的传输面事实"一节）。
 *
 * <p>finally 里 release：测试失败也要收容器，否则下一次跑会撞到一个占着 1:1 额度的僵尸行。
 */
@SpringBootTest(properties = {
    // 这个上下文连的是 .env 那个库、真集群：三条 @Scheduled 都必须停摆（Ruling 33/Step 4b），
    // 否则一轮回收会去删真实用户的 Pod、一轮轮询会领走真实任务、一轮授权清扫会作废开发库里的未决卡。
    // 轮询器的首轮单独用一个旋钮推迟一天（只设间隔的话，上下文起来 5 秒后那一次仍会真的领任务）。
    "palink.sandbox.poll-initial-delay-ms=86400000",
    "palink.sandbox.poll-interval-ms=3600000",
    "palink.sandbox.reaper-interval-ms=3600000",
    "palink.confirm.reaper-interval-ms=3600000"
})
@EnabledIfSystemProperty(named = "palink.sandbox.live", matches = "true")
class SandboxLiveTest {

    /** 造数用的任务 id（acquire 要求非空——M7 的注释口径），与正式任务空间错开。 */
    private static final long LIVE_TASK_ID = 7_701L;

    @Autowired
    private SandboxLifecycle lifecycle;

    @Autowired
    private SandboxMapper sandboxMapper;

    @Test
    void 起沙盒跑一句python再停掉且Pod消失() {
        long agentId = Long.parseLong(System.getProperty("palink.test.agent-id", "9101"));
        long userId = Long.parseLong(System.getProperty("palink.test.user-id", "1"));

        Sandbox sandbox = lifecycle.acquire(agentId, userId, LIVE_TASK_ID);
        try {
            assertThat(sandbox.getState()).isEqualTo(SandboxStates.RUNNING);
            assertThat(sandbox.getPodUid()).isNotBlank();

            ExecResult result = lifecycle.exec(sandbox, "python3 -c \"print(6*7)\"", 30L);

            assertThat(result.exitCode()).isZero();
            assertThat(result.stdout().trim()).isEqualTo("42");

            // 第二次调用复用同一个 Pod（1:1 + 任务内状态连续）
            Sandbox again = lifecycle.acquire(agentId, userId, LIVE_TASK_ID);
            assertThat(again.getId()).isEqualTo(sandbox.getId());

            // 装包能力：DEV 档允许出网（spec §3.1）
            ExecResult pip = lifecycle.exec(again,
                "pip3 install --quiet six && python3 -c 'import six;print(six.__version__)'", 120L);
            assertThat(pip.exitCode()).isZero();
        }
        finally {
            // 干净停止传空串（M10）；失败路径也收容器，下一次跑才不会有僵尸行占着 1:1
            lifecycle.release(sandbox, "");
        }

        assertThat(sandboxMapper.selectActiveByAgent(agentId)).isNull();
        assertThat(sandbox.getState()).isEqualTo(SandboxStates.RELEASED);
    }
}
