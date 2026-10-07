package com.virtheart.palink.core.k8s;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 集群行里的 api_server_url 是从 kubeconfig 派生的，不是入参。这一条要钉住，
 * 它是"注册表能把平台客户端指到别的端点"这类问题的唯一防线。
 *
 * <p>用的是 fabric8 自己的解析器（Config.fromKubeconfig），不重复实现一遍 YAML 读取：
 * 派生口径与建客户端时用的口径必须是同一份，否则会出"存的地址和实际连的地址不一样"。
 */
class KubeConfigViewTest {

    private static final String KUBECONFIG = """
        apiVersion: v1
        kind: Config
        current-context: orbstack
        clusters:
        - name: orbstack
          cluster:
            server: https://192.168.139.2:6443
        contexts:
        - name: orbstack
          context:
            cluster: orbstack
            namespace: palink-sandbox
        users:
        - name: orbstack
          user: {}
        """;

    @Test
    void 从current_context派生apiserver与命名空间() {
        KubeConfigView view = KubeConfigView.parse(KUBECONFIG);

        assertThat(view.apiServerUrl()).startsWith("https://192.168.139.2:6443");
        assertThat(view.namespaceOr("default")).isEqualTo("palink-sandbox");
    }

    @Test
    void 没有命名空间时退回给定的缺省() {
        // 文本块会把 8 个空格的公共缩进整块剥掉，所以取到的行是 4 个空格开头的；
        // 按 12 个空格去找就是一句空 replace，命名空间根本没被删掉。
        String withoutNs = KUBECONFIG.replace("    namespace: palink-sandbox\n", "");

        assertThat(KubeConfigView.parse(withoutNs).namespaceOr("default")).isEqualTo("default");
    }

    @Test
    void 指不出当前上下文指向的集群时拒绝入库() {
        // 实测 fabric8 7.8.0：这种 kubeconfig 它不抛异常，安静返回集群内兜底地址
        // https://kubernetes.default.svc/ —— 照原样入库就是"把平台客户端指到平台自己"，所以 parse 要拦。
        String broken = KUBECONFIG.replace("current-context: orbstack", "current-context: nope");

        assertThatThrownBy(() -> KubeConfigView.parse(broken)).isInstanceOf(IllegalArgumentException.class);
    }
}
