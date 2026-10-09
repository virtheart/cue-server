package com.virtheart.palink.core.config;

import io.agentscope.core.state.AgentStateStore;
import io.agentscope.extensions.mysql.state.MysqlAgentStateStore;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import javax.sql.DataSource;

/**
 * AgentScope 的会话状态存储：HITL 的挂起态活在这里，所以它必须是跨任务复用的单例。
 *
 * <p>为什么不能像之前那样每轮 new 一个内存实现：授权门挂起时框架把
 * {@code ToolUseBlock.state=ASKING} 连同整段上下文写进 {@code AgentState.context}
 * （{@code ReActAgent.java:475-497,544}），本次 {@code call()} 就结束了——用户几分钟后点"同意"，
 * 恢复的是**另一个任务、另一个 Agent 实例**。内存实现活不到那时候。
 *
 * <p>{@code createIfNotExist} 传 false：表由 {@code V3__agent_persona.sql} 建。传 true 的话框架会
 * 顺手 {@code CREATE DATABASE IF NOT EXISTS} 并用 {@code utf8mb4_unicode_ci}
 * （{@code MysqlAgentStateStore.java:212-224}），等于在应用启动里以另一种排序规则建库建表。
 *
 * <p>库名从 {@code spring.datasource.url} 推，不落第二份配置——写死 "cue" 的话，
 * 换库名的那次部署会把状态写进一个不存在的库，而报错的地方离原因很远。
 */
@Slf4j
@Configuration
public class AgentStateStoreConfig {

    /** 框架内部的表名常量，与 V3 建的那张表同名。 */
    private static final String TABLE = "agentscope_sessions";

    @Bean
    public AgentStateStore agentStateStore(DataSource dataSource,
                                           @Value("${spring.datasource.url}") String jdbcUrl) {
        String database = databaseFrom(jdbcUrl);
        log.info("AgentScope 状态表：{}.{}", database, TABLE);
        return new MysqlAgentStateStore(dataSource, database, TABLE, false);
    }

    /**
     * 从 JDBC URL 里抠出库名。
     *
     * @param jdbcUrl {@code spring.datasource.url} 原值
     * @return 路径段上的库名
     * @throws IllegalStateException URL 为空、没有路径段、或段是 "/"——那意味着状态要写进一个说不清的库
     */
    static String databaseFrom(String jdbcUrl) {
        if (jdbcUrl == null) {
            throw new IllegalStateException("spring.datasource.url 缺失，AgentScope 状态无处可存");
        }
        int scheme = jdbcUrl.indexOf("//");
        if (scheme < 0) {
            throw new IllegalStateException("spring.datasource.url 形状不认识：" + jdbcUrl);
        }
        int path = jdbcUrl.indexOf('/', scheme + 2);
        if (path < 0) {
            throw new IllegalStateException("spring.datasource.url 里没有库名：" + jdbcUrl);
        }
        String rest = jdbcUrl.substring(path + 1);
        int query = rest.indexOf('?');
        String database = (query < 0 ? rest : rest.substring(0, query)).trim();
        if (database.isEmpty()) {
            throw new IllegalStateException("spring.datasource.url 里没有库名：" + jdbcUrl);
        }
        return database;
    }
}
