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
     * fabric8 读不到"当前上下文指向的集群"时给出的兜底地址——那是它假设自己跑在 Pod 里时的集群内地址。
     *
     * <p>实测（fabric8 7.8.0）：current-context 整个缺失、current-context 指向不存在的上下文、
     * 上下文里的 cluster 名在 clusters 里找不到，三种情况都不抛异常，安静返回
     * {@code https://kubernetes.default.svc/}（带尾斜杠）。这一列要是照原样入库，
     * 平台客户端就会被指到"平台自己"，所以它必须是拒绝入库的一种，而不是一个看起来正常的值。
     */
    private static final String IN_CLUSTER_FALLBACK = "https://kubernetes.default.svc";

    /**
     * 用 fabric8 自己的解析器读 kubeconfig。
     *
     * @param kubeconfigYaml kubeconfig 原文
     * @return 派生视图
     * @throws IllegalArgumentException 解析不出当前上下文指向的地址（上下文缺失、集群名对不上、
     *                                  不是 https 地址，或落到了集群内兜底值）
     */
    public static KubeConfigView parse(String kubeconfigYaml) {
        Config config = Config.fromKubeconfig(kubeconfigYaml);
        String masterUrl = config.getMasterUrl();
        if (masterUrl == null || masterUrl.isBlank()) {
            throw new IllegalArgumentException(
                "kubeconfig 解析不出 API Server 地址，检查 current-context 与 clusters 是否对得上");
        }
        // 只认 https：kubeconfig 里的 server 是明文 http 的话，这条集群行等于把凭据发出去裸跑
        if (!masterUrl.startsWith("https://") || withoutTrailingSlash(masterUrl).equals(IN_CLUSTER_FALLBACK)) {
            throw new IllegalArgumentException("kubeconfig 的 API Server 地址不可信：https 开头且不能是 "
                + IN_CLUSTER_FALLBACK + "，实际读到 " + masterUrl);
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

    /**
     * fabric8 返回的地址带尾斜杠，比较兜底值时把它去掉，免得 {@code ...svc} 与 {@code ...svc/} 算两个。
     *
     * @param masterUrl 读到的地址
     * @return 去掉一个尾斜杠后的地址
     */
    private static String withoutTrailingSlash(String masterUrl) {
        return masterUrl.endsWith("/") ? masterUrl.substring(0, masterUrl.length() - 1) : masterUrl;
    }
}
