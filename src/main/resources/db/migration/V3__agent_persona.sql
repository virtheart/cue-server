-- ②自我设定与授权门。三件事：cue_agent 四列、未决授权账本、AgentScope 的会话状态表。
-- 见 docs/superpowers/specs/2026-10-10-agent-persona-and-authorization-design.md §1。
-- 本文件一旦被某个库应用过就不许再改（Flyway checksum）；要动就开 V4。

-- 1) 自我设定四列。放在 system_prompt 之后：语义上是"同一件事的四份描述"。
ALTER TABLE `cue_agent`
    ADD COLUMN `gender`  VARCHAR(8)          NOT NULL DEFAULT 'UNKNOWN' COMMENT '性别：MALE 男 FEMALE 女 UNKNOWN 未设定；"没填"与"未知"只有这一种写法，不留 NULL' AFTER `system_prompt`,
    ADD COLUMN `age`     SMALLINT UNSIGNED   DEFAULT NULL               COMMENT '年纪（岁）；NULL=未设定。0 是有意义的岁数，不拿它当哨兵' AFTER `gender`,
    ADD COLUMN `persona` TEXT                DEFAULT NULL               COMMENT '人格描述，进系统提示词的那一段（PersonaPrompt）' AFTER `age`,
    ADD COLUMN `likes`   VARCHAR(255)        NOT NULL DEFAULT ''        COMMENT '喜好，逗号分隔；空串=没有，与 avatar 同；tools_allow 本身可空' AFTER `persona`;

-- 2) 未决授权账本。卡片消息只是它的展示，状态权威在这里：
--    幂等（uk_tool_call）、"入队前有没有未决"（idx_conversation_status）、过期回收（idx_status_expires）
--    三件事都要能按索引问，靠 Mongo 一条消息的字段做就只剩约定。
CREATE TABLE IF NOT EXISTS `cue_pending_confirm` (
    `id`              BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '未决授权ID',
    `conversation_id` VARCHAR(64)     NOT NULL COMMENT 'Mongo 会话 id',
    `agent_id`        BIGINT UNSIGNED NOT NULL COMMENT '提议改自己设定的 Agent',
    `user_id`         BIGINT UNSIGNED NOT NULL COMMENT '会话归属人，只有他能点',
    `tool_call_id`    VARCHAR(64)     NOT NULL COMMENT '框架 ToolUseBlock.id，应答按它配对',
    `tool_name`       VARCHAR(64)     NOT NULL COMMENT '被挂起的工具名',
    `proposed`        TEXT            NOT NULL COMMENT '整个 ToolUseBlock 的 JSON（id+name+input），恢复时要原样递回',
    `message_id`      VARCHAR(64)     NOT NULL COMMENT '那条卡片消息的 Mongo id，点完要改它',
    `status`          VARCHAR(16)     NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING 待确认 ALLOWED 已同意 DENIED 已拒绝 EXPIRED 已作废',
    `expires_at`      DATETIME(3)     NOT NULL COMMENT '过期时刻，到点由回收器作废',
    `create_time`     DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
    `update_time`     DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '更新时间',
    `deleted`         TINYINT         NOT NULL DEFAULT 0 COMMENT '逻辑删除：0正常 1已删除',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_tool_call` (`tool_call_id`),
    KEY `idx_conversation_status` (`conversation_id`, `status`),
    KEY `idx_status_expires` (`status`, `expires_at`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '未决的授权请求：卡片状态与幂等的唯一权威';

-- 3) AgentScope 的会话状态表。列型与主键照框架自己拼的那条建表语句
--    （agentscope-2.0.3-sources.jar!/io/agentscope/extensions/mysql/state/MysqlAgentStateStore.java:233-241），
--    两处刻意不同：①不建库（我们指现有 cue 库：构造必须用四参那一个、把库名显式传成 cue 并配
--      createIfNotExist=false——verifyDatabaseExists()、ensureVersionColumn()、getFullTableName() 都按这个
--      库名收口，而它的默认值是 agentscope，只传 createIfNotExist=false 的两参构造仍然找 agentscope）；
--    ②排序规则跟库走 0900_ai_ci 而不是框架默认的 utf8mb4_unicode_ci——同库里两种规则没必要并存。
--    version 列必须在这里就有：框架构造时无条件走 ensureVersionColumn()，缺列它就会在启动里 ALTER TABLE。
CREATE TABLE IF NOT EXISTS `agentscope_sessions` (
    `session_id` VARCHAR(255) NOT NULL COMMENT 'userId + ":" + sessionId；匿名为 __anon__',
    `state_key`  VARCHAR(255) NOT NULL COMMENT '状态项名，本项目写的是 agent_state',
    `item_index` INT          NOT NULL DEFAULT 0 COMMENT '单值占一行(0)，列表才多行',
    `state_data` LONGTEXT     NOT NULL COMMENT '序列化状态：HITL 挂起时 context 里带 ToolUseBlock.state=ASKING',
    `version`    BIGINT       NOT NULL DEFAULT 0 COMMENT '乐观锁版本，saveIfVersion 用',
    `created_at` DATETIME              DEFAULT CURRENT_TIMESTAMP,
    `updated_at` DATETIME              DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
    PRIMARY KEY (`session_id`, `state_key`, `item_index`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = 'AgentScope 会话状态：授权挂起态靠它跨任务活下来';
