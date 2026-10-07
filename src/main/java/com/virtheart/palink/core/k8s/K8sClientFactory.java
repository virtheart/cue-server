package com.virtheart.palink.core.k8s;

import com.virtheart.palink.entity.K8sCluster;
import io.fabric8.kubernetes.client.Config;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * 按集群缓存 fabric8 客户端。沙盒是高频路径，不能像 vhsys 那样每次 new KubernetesClientBuilder()：
 * 每个客户端带着自己的连接池和线程，不缓存会一路加上去，不关就是泄漏。
 *
 * <p>缓存键是 {@code conn_code + update_time}：用 update_time 当配置版本而不是再建一列版本号，
 * 因为 MySQL 的 ON UPDATE 已经保证改一行必变——多一份真相就多一处会忘记同步。
 * 键是 {@link ClusterVersion} 记录，时间戳按毫秒原样比，不截到秒。
 *
 * <p>驱逐用 LRU（LinkedHashMap 的 accessOrder），被淘汰的条目必须 close()；
 * 摘除一律走 {@code entrySet()}，见 {@code closeAndRemove(Predicate)} 上的说明。
 */
@Slf4j
@Component
public class K8sClientFactory {

    /** 同时留几个集群的客户端。一期集群数量个位数，留出余量。 */
    private static final int DEFAULT_MAX_ENTRIES = 16;

    private final CredentialCipher cipher;

    private final int maxEntries;

    private final Function<Config, KubernetesClient> clientBuilder;

    private final LinkedHashMap<ClusterVersion, KubernetesClient> cache;

    /**
     * 唯一的 Spring 入口。
     *
     * <p>{@code @Autowired} 不是可有可无的：本类有两个构造器，Spring 在多构造器且都没标注时
     * 回退找无参构造器，实测（boot 4.1.1）会以 "No default constructor found" 让上下文起不来。
     */
    @Autowired
    public K8sClientFactory(CredentialCipher cipher) {
        this(cipher, DEFAULT_MAX_ENTRIES, config -> new KubernetesClientBuilder().withConfig(config).build());
    }

    /**
     * @param cipher        解 kubeconfig 密文
     * @param maxEntries    缓存条目上限，超出按 LRU 驱逐并 close
     * @param clientBuilder 建客户端的口子（测试注入 mock）
     */
    K8sClientFactory(CredentialCipher cipher, int maxEntries, Function<Config, KubernetesClient> clientBuilder) {
        this.cipher = cipher;
        this.maxEntries = maxEntries;
        this.clientBuilder = clientBuilder;
        this.cache = new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<ClusterVersion, KubernetesClient> eldest) {
                boolean evict = size() > K8sClientFactory.this.maxEntries;
                if (evict) {
                    log.info("集群客户端超出 {} 个，驱逐 {}", K8sClientFactory.this.maxEntries, eldest.getKey());
                    closeQuietly(String.valueOf(eldest.getKey()), eldest.getValue());
                }
                return evict;
            }
        };
    }

    /**
     * 取该集群的客户端；缓存里没有就按密文解出的 kubeconfig 新建。
     *
     * @param cluster 集群行，必须带 kubeconfigCipher 与 updateTime
     * @return 共享的客户端实例——<b>调用方不要 close</b>，生命周期在这里管
     * @throws IllegalArgumentException 行上没带 update_time：版本无从判断，宁可拒绝
     * @throws IllegalStateException 库里派生的地址与现解出的不一致
     */
    public synchronized KubernetesClient clientFor(K8sCluster cluster) {
        if (cluster.getUpdateTime() == null) {
            // 版本缺失时静默折叠成一个固定键 = 对这条调用永久关掉版本失效（命中路径连地址自检都跳过），
            // 所以宁可炸在手里，不要炸在别人的故障现场
            throw new IllegalArgumentException("集群 " + cluster.getConnCode() + " 没带 update_time，无法做缓存键");
        }
        ClusterVersion key = new ClusterVersion(cluster.getConnCode(), cluster.getUpdateTime());
        KubernetesClient cached = cache.get(key);
        if (cached != null) {
            return cached;
        }
        Config config = Config.fromKubeconfig(
            new String(cipher.decrypt(cluster.getKubeconfigCipher()), StandardCharsets.UTF_8));
        config.setConnectionTimeout(cluster.getConnectTimeoutMs());
        config.setRequestTimeout(cluster.getRequestTimeoutMs());
        if (!cluster.getDefaultNamespace().isBlank()) {
            config.setNamespace(cluster.getDefaultNamespace());
        }
        // 只认入库时派生的那一列：不一致说明 kubeconfig 被换过而注册表没重跑，此时不能替它执行请求
        if (!Objects.equals(normalize(config.getMasterUrl()), normalize(cluster.getApiServerUrl()))) {
            throw new IllegalStateException("集群 " + cluster.getConnCode() + " 的 kubeconfig 与入库时派生的地址不一致："
                + "入库=" + cluster.getApiServerUrl() + " 现解=" + config.getMasterUrl() + "，请重新登记");
        }
        // 同一集群的旧版本条目（update_time 变了）先摘掉，免得两个客户端同时活着。
        // 必须走 entrySet().removeIf 而不是 keySet().removeIf + cache.get(key)：
        // accessOrder 的 LinkedHashMap 里，get 会挪动被迭代的节点并 ++modCount，
        // 迭代器的 remove() 随即抛 ConcurrentModificationException —— 注册第二个集群后必踩，
        // 而且抛出来时旧客户端已经被 close 却还留在缓存里，下一次命中就把死客户端交出去。
        closeAndRemove(k -> k.connCode().equals(cluster.getConnCode()) && !k.equals(key));
        KubernetesClient client = clientBuilder.apply(config);
        cache.put(key, client);
        return client;
    }

    /**
     * 缓存键：业务码 + 那一行的 update_time。
     *
     * <p>用 record 而不是拼字符串，有两件实在的事：{@code DATETIME(3)} 有毫秒，字符串键要么截到秒
     * （换凭据与缓存命中挤进同一秒 = 永久陈旧：命中路径既不解密也不做地址自检），要么自己管格式；
     * 而前缀匹配（{@code "a" + "@"}）会把 {@code a} 与 {@code a-b} 这类业务码混到一起。
     *
     * @param connCode 集群业务码
     * @param updateTime 该行的更新时间，即配置版本
     */
    record ClusterVersion(String connCode, LocalDateTime updateTime) {
    }

    /**
     * 丢掉某集群的缓存并关闭它。改完配置或验证失败时用。
     *
     * @param connCode 集群业务码
     */
    public synchronized void invalidate(String connCode) {
        closeAndRemove(k -> k.connCode().equals(connCode));
    }

    /**
     * 按条件摘除并关闭。close() 一律包 try/catch：
     * 句柄没关干净只是日志，异常穿出去会让"已关闭的客户端仍留在缓存里"，
     * 而下一次命中就是把死客户端交给调用方。
     *
     * @param predicate 命中即摘除
     */
    private void closeAndRemove(Predicate<ClusterVersion> predicate) {
        cache.entrySet().removeIf(entry -> {
            if (!predicate.test(entry.getKey())) {
                return false;
            }
            closeQuietly(entry.getKey().toString(), entry.getValue());
            return true;
        });
    }

    private static void closeQuietly(String what, KubernetesClient client) {
        try {
            client.close();
        }
        catch (RuntimeException ex) {
            log.warn("关闭集群客户端失败 {}：{}", what, ex.getMessage());
        }
    }

    /**
     * 应用关闭时统一释放。注意这不是"关某个集群的客户端"——那用 {@link #invalidate(String)}。
     *
     * <p>逐个关闭且互不影响：第一个客户端关失败只留一条日志，后面的照常关、缓存照常清空。
     */
    @PreDestroy
    public synchronized void close() {
        cache.forEach((key, client) -> closeQuietly(String.valueOf(key), client));
        cache.clear();
    }

    /** fabric8 的 masterUrl 总带结尾斜杠，库里存的未必带，比较前统一掉。 */
    private static String normalize(String url) {
        return url != null && url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }
}
