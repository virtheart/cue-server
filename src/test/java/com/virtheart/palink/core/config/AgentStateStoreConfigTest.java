package com.virtheart.palink.core.config;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 库名从 JDBC URL 推，不在配置里落第二份（与 {@code MessageWriter} 从 mongo uri 推库名同一条规矩）。
 *
 * <p>{@code AgentStateStoreConfig.databaseFrom(url)} 是包内可见的纯函数：这一层不需要起 Spring，
 * 也不需要真库——它唯一的职责就是把 URL 里那段库名抠出来，抠错就是写进别人的库。
 */
class AgentStateStoreConfigTest {

    @Test
    void 带参数的标准url取出库名() {
        assertThat(AgentStateStoreConfig.databaseFrom(
            "jdbc:mysql://127.0.0.1:3306/cue?useSSL=false&serverTimezone=Asia/Shanghai"))
            .isEqualTo("cue");
    }

    @Test
    void 路径段后面什么都没有也取得到() {
        assertThat(AgentStateStoreConfig.databaseFrom("jdbc:mysql://h:3306/palink")).isEqualTo("palink");
    }

    @Test
    void 没写库名的url当场拒绝而不是悄悄写进默认库() {
        assertThatThrownBy(() -> AgentStateStoreConfig.databaseFrom("jdbc:mysql://127.0.0.1:3306"))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("库名");
        assertThatThrownBy(() -> AgentStateStoreConfig.databaseFrom("jdbc:mysql://h:3306/?useSSL=false"))
            .isInstanceOf(IllegalStateException.class);
        // 空串走的是另一条分支：连 // 都没有，报的是"形状不认识"而不是"没有库名"——
        // 不钉这一条，把 scheme 判断改坏就没人拦（null 那条消息又不一样）。
        assertThatThrownBy(() -> AgentStateStoreConfig.databaseFrom(""))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("形状不认识");
        assertThatThrownBy(() -> AgentStateStoreConfig.databaseFrom(null))
            .isInstanceOf(IllegalStateException.class);
    }
}
