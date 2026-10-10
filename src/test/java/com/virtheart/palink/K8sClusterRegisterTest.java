package com.virtheart.palink;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.virtheart.palink.core.k8s.CredentialCipher;
import com.virtheart.palink.core.k8s.KubeConfigView;
import com.virtheart.palink.entity.K8sCluster;
import com.virtheart.palink.mapper.K8sClusterMapper;
import io.fabric8.kubernetes.client.Config;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 把一个 K8s 集群登记进 cue_k8s_cluster 并验证连通——一期没有管理端界面，
 * 注册表由运维维护，这个类就是那个运维入口（与 {@link AvatarBackfillTest} 同套路）。
 *
 * <p>为什么不是 Controller：{@code ModelController} 的类注释已经定了口径——
 * "没有列型号、改状态的接口：目录现在是运维直接写库维护的，等管理端界面定下来再补，
 * 先开接口只会多一套要维护的入参校验。" 集群注册表同类：kubeconfig 整份原文要从文件读进来，
 * 走 HTTP 就等于多一套文件上传、长度校验、日志脱敏，而它的调用者只有运维一个人。
 * 写成门控测试类，默认不参与 {@code mvn test}，不会被误开成一个公开的写库面。
 *
 * <p>跑法（三个 -D 都由操作者当场给，不进仓库）：
 * <pre>
 * mvn -q -Dtest=K8sClusterRegisterTest -Dpalink.k8s.register=true \
 *     -Dpalink.k8s.conn-code=orbstack -Dpalink.k8s.kubeconfig=$HOME/.kube/config test
 * </pre>
 * 跑之前 {@code palink.sandbox.master-key}（.env 的 {@code K8S_MASTER_KEY}）必须已配好，
 * 否则上下文起不来——那是 {@code CredentialCipher} 刻意的 fail-fast，不要为了让这类跑绿而放宽。
 * 真跑时<b>不要</b>在命令行加 {@code -Dpalink.sandbox.master-key=…}：命令行属性压过 .env 的导入，
 * 那等于用一把一次性钥匙去加密真实的行，落库的密文 Task 5/8/16 再也解不开。
 * 合成钥匙只允许出现在不写库的门控证据跑里。
 *
 * <p>这里的领取轮询是刻意停掉的（见类上那条 {@code poll-initial-delay-ms=86400000}）：本类连的就是
 * {@code .env} 那个库，上下文一起来，轮询器会顺手把真实用户的 QUEUED 任务领走、烧掉真实的模型调用，
 * 而这在这条"登记集群"的输出里完全看不见。
 *
 * <p>三件事在这一个类里一起做，是因为它们必须同时成立才叫"注册好了"：
 * api_server_url 由 kubeconfig 派生（不是入参）、密文用当前主密钥、连通验证过。
 * 验证不过也要把行落库（verify_status=FAILED + last_error），
 * 让下一次调度能看见原因，而不是等到建沙盒时才失败。
 * catch 只接 RuntimeException：HTTP provider 层装配出来的 {@code NoClassDefFoundError} 之类的 {@code Error}
 * 会直接穿出去、一行都不落库——这是有意的，装配问题不该被伪装成"这个集群连不上"。
 *
 * <p>可重复执行：同一 conn_code 再跑一次是 UPDATE 而不是 INSERT（逻辑删除的行不算命中，
 * 由 {@code uk_conn_code_active} 保证活行唯一）。每次重登记都把 verify_status 打回 UNKNOWN
 * 再验，凭据换了也不会留下一个过期的 PASSED；update_time 交给 MySQL 的 ON UPDATE 往前推（见写库前那段注释），
 * verified_at 也在探测前清空，失败的这次不会顶着上一次成功的时间戳。
 *
 * <p>不打印 kubeconfig 与主密钥的任何片段。
 */
@SpringBootTest(properties = {
    // 门控测试要的是"这一条 SQL/这一个类库的行为"，不是"整条链路跑起来"；
    // 轮询器留在这里只会领走真实用户的任务，所以把首轮推迟到测试早就跑完之后
    "palink.sandbox.poll-initial-delay-ms=86400000",
    // 回收器（Task 14）是同一个口径的第二条 @Scheduled，这条更要停：它读 cue_sandbox、按 conn_code
    // 还原集群，然后删 Pod——本类登记的集群里可能正跑着真实用户的沙盒
    "palink.sandbox.poll-interval-ms=3600000",
    "palink.sandbox.reaper-interval-ms=3600000",
    // Task 10 的未决授权回收器（第三条 @Scheduled）：一轮 sweep 会把 .env 库里过期仍 PENDING 的授权
    // 翻成 EXPIRED 并去改那张卡（改的是真 Mongo），这里同样推迟
    "palink.confirm.reaper-interval-ms=3600000"
})
@EnabledIfSystemProperty(named = "palink.k8s.register", matches = "true")
class K8sClusterRegisterTest {

    /** cluster_version 是 VARCHAR(32)：第三方版本串再长也不能把它撑成 1406。 */
    private static final int CLUSTER_VERSION_MAX_LEN = 32;

    /** last_error 是 VARCHAR(512)，沿用既有口径截到 500。 */
    private static final int LAST_ERROR_MAX_LEN = 500;

    @Autowired
    private K8sClusterMapper clusterMapper;

    @Autowired
    private CredentialCipher cipher;

    @Test
    void 登记并验证给定kubeconfig指向的集群() throws Exception {
        String connCode = System.getProperty("palink.k8s.conn-code", "orbstack");
        String kubeconfigPath = System.getProperty("palink.k8s.kubeconfig");
        assertThat(kubeconfigPath).as("必须给 -Dpalink.k8s.kubeconfig=<路径>").isNotBlank();

        String kubeconfig = Files.readString(Path.of(kubeconfigPath), StandardCharsets.UTF_8);
        KubeConfigView view = KubeConfigView.parse(kubeconfig);

        K8sCluster row = clusterMapper.selectOne(Wrappers.<K8sCluster>lambdaQuery()
            .eq(K8sCluster::getConnCode, connCode));
        boolean created = row == null;
        if (created) {
            row = new K8sCluster();
            row.setConnCode(connCode);
            row.setDisplayName(connCode);
            row.setVendor("ORBSTACK");
            row.setRegion("");
            row.setAllowedUses("AGENT_SANDBOX");
            row.setPriority(100);
            row.setStatus("ACTIVE");
            row.setConnectTimeoutMs(5000);
            row.setRequestTimeoutMs(30000);
            row.setCapacityCpuMillis(0L);
            row.setCapacityMemoryMb(0L);
        }
        row.setApiServerUrl(view.apiServerUrl());
        row.setDefaultNamespace(view.namespaceOr(""));
        row.setKubeconfigCipher(cipher.encrypt(kubeconfig.getBytes(StandardCharsets.UTF_8)));
        // 凭据一改就打回 UNKNOWN：客户端缓存靠 update_time 失效，验证状态靠这里一起归零
        row.setVerifyStatus("UNKNOWN");
        row.setLastError("");
        row.setClusterVersion("");
        // verified_at 只在成功路径写，所以探测前先清掉：清不掉的话，一次失败的重跑会顶着
        // 上一次成功的时间戳配上 FAILED 的状态，和列注释"最近一次验证时刻"对不上。
        row.setVerifiedAt(null);

        try (KubernetesClient client =
                 new KubernetesClientBuilder().withConfig(Config.fromKubeconfig(kubeconfig)).build()) {
            // 截到列宽而不是原样写：版本串来自第三方，超长会在 catch 之外抛 MySQL 1406，
            // 那样连"FAILED + last_error"这条留痕都没了。要留全文是改 DDL 的事，不归这个口子。
            row.setClusterVersion(cut(client.getKubernetesVersion().getGitVersion(), CLUSTER_VERSION_MAX_LEN));
            row.setVerifyStatus("PASSED");
            row.setVerifiedAt(LocalDateTime.now());
        }
        catch (RuntimeException ex) {
            // toString 而不是"类名: message"：没有 message 的异常后者会写成 "FooException: null"，
            // 白丢栈顶那一行的线索
            row.setVerifyStatus("FAILED");
            row.setLastError(cut(ex.toString(), LAST_ERROR_MAX_LEN));
        }
        // createTime/updateTime 必须是 null 才写库：MP 默认的 NOT_NULL 策略会把非 null 字段整个塞进 SET 子句，
        // 而 MySQL 不对"被显式赋值"的列执行 ON UPDATE CURRENT_TIMESTAMP(3)。UPDATE 分支复用的是查出来的实体，
        // 带着库里的旧时间戳就等于把 update_time 钉回登记前的那一刻——而这一列正是客户端缓存的版本号
        // （Task 5 按 conn_code + update_time 缓存），钉住了就是换了凭据旧客户端照用。
        row.setCreateTime(null);
        row.setUpdateTime(null);
        if (created) {
            clusterMapper.insert(row);
        }
        else {
            // verified_at 得由 wrapper 显式写：updateById 在 NOT_NULL 策略下直接跳过 null 字段，
            // 失败时根本清不掉这一列（把渲染出来的 SET 清单打出来看过，里面没有 verified_at）。
            // 实体里先置 null，让这一列在 SET 中只出现一次，写 null 还是写这次的时间都由 wrapper 说了算。
            // 条件按 id 锁定这一行，不会波及别的集群。
            LocalDateTime verifiedAt = row.getVerifiedAt();
            row.setVerifiedAt(null);
            clusterMapper.update(row, Wrappers.<K8sCluster>lambdaUpdate()
                .set(K8sCluster::getVerifiedAt, verifiedAt)
                .eq(K8sCluster::getId, row.getId()));
        }

        K8sCluster saved = clusterMapper.selectOne(Wrappers.<K8sCluster>lambdaQuery()
            .eq(K8sCluster::getConnCode, connCode));
        assertThat(saved).as("写完回读不到这一行（连错库？同码刚被逻辑删除？）").isNotNull();
        assertThat(saved.getVerifyStatus())
            .as("连通验证必须过；失败原因看库里的 last_error").isEqualTo("PASSED");
        assertThat(saved.getApiServerUrl()).isEqualTo(view.apiServerUrl());
        // 这是本类唯一的静默通过路径：/version 返回 200 但 JSON 里没有 gitVersion，
        // MP 会把 null 从 SET 里丢掉，于是 PASSED 配一个空版本
        assertThat(saved.getClusterVersion()).as("验证过了却没读到版本串").isNotBlank();
        assertThat(saved.getKubeconfigCipher()).doesNotContain("apiVersion");
        // 上一行只是"密文不像明文"，任何一把钥匙的 AES-GCM 输出都满足它；
        // 这一行才证明在用的这把钥匙能原样读回写进去的东西——用错钥匙（比如手滑加了 -D master-key）就在这里红
        assertThat(new String(cipher.decrypt(saved.getKubeconfigCipher()), StandardCharsets.UTF_8))
            .as("密文必须能用当前主密钥原样解回 kubeconfig").isEqualTo(kubeconfig);
    }

    private static String cut(String value, int maxLen) {
        if (value == null) {
            return "";
        }
        return value.length() <= maxLen ? value : value.substring(0, maxLen);
    }
}
