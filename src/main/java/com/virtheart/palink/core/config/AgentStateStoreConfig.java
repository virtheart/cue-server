package com.virtheart.palink.core.config;

import io.agentscope.core.state.AgentStateStore;
import io.agentscope.extensions.mysql.state.MysqlAgentStateStore;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import javax.sql.DataSource;

/**
 * AgentScope 的会话状态存储：HITL 的挂起态活在这里，所以它必须是跨任务复用的单例。
 *
 * <p>为什么不能像之前那样每轮 new 一个内存实现：授权门挂起时框架把 {@code ToolUseBlock.state=ASKING}
 * （设在 {@code ReActAgent.java:2856}）连同整段上下文经 {@code saveStateToSession}（{@code :475-497}）
 * 写进 store 的 {@code agent_state} 键——落笔的是 {@code :536} 那次 CAS：MySQL 实现
 * {@code supportsVersioning()} 为 true（{@code MysqlAgentStateStore.java:352-354}）且每轮开头 load 过版本，
 * 所以走 {@code :557} 的 {@code saveIfVersion}，不是 {@code :544} 那条裸 {@code save}（那条只在 store 不支持
 * 版本、或本轮没 load 出版本时才走）。本次 {@code call()} 就结束了——用户几分钟后点"同意"，
 * 恢复的是**另一个任务、另一个 Agent 实例**，它读回这段上下文才走得了 {@code :1753-1757} 那条恢复分支。
 * 内存实现活不到那时候。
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

    /**
     * 建那个跨任务复用的状态存储。
     *
     * <p>{@link DependsOnDatabaseInitialization} 把"必须等 Flyway 建完表"写成显式约束：本 bean 是
     * 饿汉 {@code @Bean}，构造期就读 {@code INFORMATION_SCHEMA} 并在表不存在时直接抛
     * （{@code MysqlAgentStateStore.java:282-305}），空库上第一次启动就是先有表还是先有 bean 的死结。
     * 现在能起来靠的是 bean 定义的注册顺序恰好把 {@code flywayInitializer} 排在前面——那是巧合不是约束；
     * 加上注解后 Spring 显式让本 bean 依赖被检测到的数据库初始化器。Flyway 关掉时检测不到初始化器，
     * 注解就是惰性的（不会指向一个不存在的 bean）。
     *
     * @param dataSource 业务库数据源，状态表与业务表同库
     * @param jdbcUrl {@code spring.datasource.url} 原值，库名由它推（见类注释）
     * @return 指向 {@code <database>.agentscope_sessions}、{@code createIfNotExist=false} 的 MySQL 实现
     * @throws IllegalStateException 库名推不出来（{@link #databaseFrom}），或 {@code spring.datasource.url}
     *                               指向的库/状态表还不存在（{@code verifyDatabaseExists}/
     *                               {@code verifyTableExists}）——迁移没跑就启动
     * @throws RuntimeException 构造期连不上库——{@code MysqlAgentStateStore} 把 {@code SQLException}
     *                         包成 RuntimeException 抛出
     */
    @Bean
    @DependsOnDatabaseInitialization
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
     * @throws IllegalStateException URL 为 null、形状里没有 {@code //}（认不出来）、之后没有路径段、
     *                               或抠出来的库名是空串——那意味着状态要写进一个说不清的库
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
