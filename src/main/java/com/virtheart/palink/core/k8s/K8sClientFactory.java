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
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/**
 * 按集群缓存 fabric8 客户端。沙盒是高频路径，不能像 vhsys 那样每次 new KubernetesClientBuilder()：
 * 每个客户端带着自己的连接池和线程，不缓存会一路加上去，不关就是泄漏。
 *
 * <p>缓存键是 {@code conn_code + update_time}：用 update_time 当配置版本而不是再建一列版本号，
 * 因为 MySQL 的 ON UPDATE 已经保证改一行必变——多一份真相就多一处会忘记同步。
 *
 * <p>驱逐用 LRU（LinkedHashMap 的 accessOrder），被淘汰的条目必须 close()。
 */
@Slf4j
@Component
public class K8sClientFactory {

    /** 同时留几个集群的客户端。一期集群数量个位数，留出余量。 */
    private static final int DEFAULT_MAX_ENTRIES = 16;

    private final CredentialCipher cipher;

    private final int maxEntries;

    private final Function<Config, KubernetesClient> clientBuilder;

    private final LinkedHashMap<String, KubernetesClient> cache;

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
            protected boolean removeEldestEntry(Map.Entry<String, KubernetesClient> eldest) {
                boolean evict = size() > K8sClientFactory.this.maxEntries;
                if (evict) {
                    log.info("集群客户端超出 {} 个，驱逐并关闭 {}", K8sClientFactory.this.maxEntries, eldest.getKey());
                    eldest.getValue().close();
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
     * @throws IllegalStateException 库里派生的地址与现解出的不一致
     */
    public synchronized KubernetesClient clientFor(K8sCluster cluster) {
        String cacheKey = cluster.getConnCode() + "@" + toEpochSecond(cluster.getUpdateTime());
        KubernetesClient cached = cache.get(cacheKey);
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
        // 同 conn_code 的旧版本条目（时间戳变了）先摘掉，免得两个客户端同时活着
        cache.keySet().removeIf(key -> {
            boolean stale = key.startsWith(cluster.getConnCode() + "@") && !key.equals(cacheKey);
            if (stale) {
                cache.get(key).close();
            }
            return stale;
        });
        KubernetesClient client = clientBuilder.apply(config);
        cache.put(cacheKey, client);
        return client;
    }

    /**
     * 丢掉某集群的缓存并关闭它。改完配置或验证失败时用。
     *
     * @param connCode 集群业务码
     */
    public synchronized void invalidate(String connCode) {
        cache.keySet().removeIf(key -> {
            boolean match = key.startsWith(connCode + "@");
            if (match) {
                cache.get(key).close();
            }
            return match;
        });
    }

    /** 应用关闭时统一释放。 */
    @PreDestroy
    public synchronized void close() {
        cache.values().forEach(KubernetesClient::close);
        cache.clear();
    }

    private static long toEpochSecond(LocalDateTime time) {
        return time == null ? 0L : time.toEpochSecond(ZoneOffset.UTC);
    }

    /** fabric8 的 masterUrl 总带结尾斜杠，库里存的未必带，比较前统一掉。 */
    private static String normalize(String url) {
        return url != null && url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }
}
