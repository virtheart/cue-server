package com.virtheart.palink.core.k8s;

import com.baomidou.mybatisplus.core.conditions.AbstractWrapper;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.virtheart.palink.entity.K8sCluster;
import com.virtheart.palink.mapper.K8sClusterMapper;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link K8sClusterReader} 的两件事：查得到就还整行，查不到就抛。
 *
 * <p>"查不到返回 null 让调用方猜"是不许回来的那条路：沙盒行里的 conn_code 指向一个没登记过的集群
 * 是数据问题，报错要比"沙盒起不来"这种表现早得多。
 *
 * <p>"还整行"这一半有断言而不是只写在注释里，因为它有一个具体的坏法：
 * {@code K8sClientFactory.clientFor} 拿 {@code update_time} 当客户端缓存键（Ruling 22），
 * 一旦有人把这条查询改成列投影，密文与 update_time 就带不回来，表现是执行沙盒时当场抛
 * "没带 update_time，无法做缓存键"——而改动的人只会觉得"我只要了一列，怎么就炸了"。
 */
class K8sClusterReaderTest {

    private static K8sClusterReader readerWith(K8sClusterMapper mapper, K8sCluster row) {
        when(mapper.selectOne(any())).thenReturn(row);
        return new K8sClusterReader(mapper);
    }

    @Test
    @SuppressWarnings("unchecked")
    void 查得到时还整行且不裁列() {
        K8sClusterMapper mapper = mock(K8sClusterMapper.class);
        K8sCluster row = new K8sCluster();
        row.setConnCode("orbstack");
        row.setKubeconfigCipher("cipher-text");
        row.setUpdateTime(LocalDateTime.now());
        row.setDefaultNamespace("");

        K8sCluster read = readerWith(mapper, row).require("orbstack");

        assertThat(read).isSameAs(row);
        assertThat(read.getUpdateTime()).as("clientFor 的缓存键那一列").isNotNull();
        ArgumentCaptor<Wrapper<K8sCluster>> captor = ArgumentCaptor.forClass(Wrapper.class);
        verify(mapper).selectOne(captor.capture());
        AbstractWrapper<K8sCluster, ?, ?> query = (AbstractWrapper<K8sCluster, ?, ?>) captor.getValue();
        assertThat(query.getSqlSelect())
            .as("列投影会把 update_time 与 kubeconfig_cipher 裁掉：这条查询必须不带投影")
            .isNull();
    }

    @Test
    void 查不到时报出是哪个集群() {
        K8sClusterMapper mapper = mock(K8sClusterMapper.class);

        assertThatThrownBy(() -> readerWith(mapper, null).require("gone-cluster"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("gone-cluster");
    }
}
