package com.virtheart.palink.core.k8s;

import io.fabric8.kubernetes.client.Config;

/**
 * kubeconfig 的派生视图：只取"能安全入库"的两件事——API Server 地址与命名空间。
 *
 * <p>刻意不暴露 token 与客户端证书：那些只留在密文里，建客户端时再整份解出来用。
 *
 * @param apiServerUrl 当前上下文指向的 API Server 地址
 * @param namespace    kubeconfig 里声明的命名空间，可能为 null
 */
public record KubeConfigView(String apiServerUrl, String namespace) {

    /**
     * fabric8 在 current-context 指不出集群时退回的自指地址。
     *
     * <p>实测（7.8.0）：上下文缺失、上下文名指错、clusters 里的名字对不上，三种坏 kubeconfig
     * 都塌到这一个值上，而且不抛异常。所以"派生出地址"这句话必须由我们自己验，
     * 不能指望 fabric8 报错。
     */
    private static final String IN_CLUSTER = "https://kubernetes.default.svc";

    /**
     * 用 fabric8 自己的解析器读 kubeconfig。
     *
     * <p>四条拒绝：输入为空、读不出地址、地址不是 https、地址落到了集群内自指地址。
     * 后两条是自检（sanity filter），不是主机白名单：这里不判断某台主机该不该信、
     * 证书是否被信任、网络是否可达。安全性来自"地址由服务端从 kubeconfig 派生、不接受入参"
     * （spec §2.1），而不是来自这两条前缀比较。
     *
     * @param kubeconfigYaml kubeconfig 原文
     * @return 派生视图
     * @throws IllegalArgumentException kubeconfig 为空，或解析不出当前上下文指向的地址
     *                                  （上下文缺失、集群名对不上、非 https、落到了集群内自指地址）
     */
    public static KubeConfigView parse(String kubeconfigYaml) {
        if (kubeconfigYaml == null || kubeconfigYaml.isBlank()) {
            // 不先拦这一步，空串会以 fabric8 内部的 NullPointerException 冒出来，
            // 而 @throws 承诺的是 IllegalArgumentException：契约要能被操作者读懂
            throw new IllegalArgumentException("kubeconfig 为空，无法派生 API Server 地址");
        }
        Config config = Config.fromKubeconfig(kubeconfigYaml);
        String masterUrl = config.getMasterUrl();
        if (masterUrl == null || masterUrl.isBlank()) {
            throw new IllegalArgumentException(
                "kubeconfig 解析不出 API Server 地址，检查 current-context 与 clusters 是否对得上");
        }
        // 下面两条判的是不同的事，消息要各说各的：一条是"缺 TLS"，一条是"这不是外部地址"
        if (!masterUrl.startsWith("https://")) {
            throw new IllegalArgumentException("API Server 地址必须走 https，当前是 " + masterUrl);
        }
        if (masterUrl.regionMatches(true, 0, IN_CLUSTER, 0, IN_CLUSTER.length())) {
            throw new IllegalArgumentException("kubeconfig 的当前上下文没能解析出集群地址，"
                + "fabric8 退回到了集群内部地址 " + masterUrl + "；检查 current-context 与 clusters 是否对得上");
        }
        return new KubeConfigView(masterUrl, config.getNamespace());
    }

    /**
     * @param fallback kubeconfig 没写命名空间时的缺省
     * @return 生效的命名空间
     */
    public String namespaceOr(String fallback) {
        return namespace == null || namespace.isBlank() ? fallback : namespace;
    }
}
