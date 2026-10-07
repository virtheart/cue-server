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
 *
 * <p>三件事在这一个类里一起做，是因为它们必须同时成立才叫"注册好了"：
 * api_server_url 由 kubeconfig 派生（不是入参）、密文用当前主密钥、连通验证过。
 * 验证不过也要把行落库（verify_status=FAILED + last_error），
 * 让下一次调度能看见原因，而不是等到建沙盒时才失败。
 *
 * <p>可重复执行：同一 conn_code 再跑一次是 UPDATE 而不是 INSERT（逻辑删除的行不算命中，
 * 由 {@code uk_conn_code_active} 保证活行唯一）。每次重登记都把 verify_status 打回 UNKNOWN
 * 再验，凭据换了也不会留下一个过期的 PASSED。
 *
 * <p>不打印 kubeconfig 与主密钥的任何片段。
 */
@SpringBootTest
@EnabledIfSystemProperty(named = "palink.k8s.register", matches = "true")
class K8sClusterRegisterTest {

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

        try (KubernetesClient client =
                 new KubernetesClientBuilder().withConfig(Config.fromKubeconfig(kubeconfig)).build()) {
            row.setClusterVersion(client.getKubernetesVersion().getGitVersion());
            row.setVerifyStatus("PASSED");
            row.setVerifiedAt(LocalDateTime.now());
        }
        catch (RuntimeException ex) {
            String message = ex.getClass().getSimpleName() + ": " + ex.getMessage();
            row.setVerifyStatus("FAILED");
            row.setLastError(message.length() > 500 ? message.substring(0, 500) : message);
        }
        if (created) {
            clusterMapper.insert(row);
        }
        else {
            clusterMapper.updateById(row);
        }

        K8sCluster saved = clusterMapper.selectOne(Wrappers.<K8sCluster>lambdaQuery()
            .eq(K8sCluster::getConnCode, connCode));
        assertThat(saved.getVerifyStatus())
            .as("连通验证必须过；失败原因看库里的 last_error").isEqualTo("PASSED");
        assertThat(saved.getApiServerUrl()).isEqualTo(view.apiServerUrl());
        assertThat(saved.getKubeconfigCipher()).doesNotContain("apiVersion");
    }
}
