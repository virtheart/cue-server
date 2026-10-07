-- Agent 任务队列：把"来一条消息就跑一次"变成"入队 + 领取"，同 Agent 串行靠它
-- PRD 模块 5 已有 cue_task 这个名字，照用
CREATE TABLE IF NOT EXISTS `cue_task` (
    `id`              BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '任务ID',
    `agent_id`        BIGINT UNSIGNED NOT NULL COMMENT '执行者，指向 cue_agent.id',
    `user_id`         BIGINT UNSIGNED NOT NULL COMMENT '归属用户，指向 cue_user.id；隔离的第一单位',
    `conversation_id` VARCHAR(64)     NOT NULL COMMENT 'Mongo 会话 id，回复写回它',
    `trigger_type`    VARCHAR(16)     NOT NULL DEFAULT 'USER' COMMENT '触发源 USER 用户消息 TIMER 定时 WEBHOOK；裸词 trigger 是 MySQL 关键字而 MP 生成的 SQL 不带反引号，故加后缀',
    `status`          VARCHAR(16)     NOT NULL DEFAULT 'QUEUED' COMMENT 'QUEUED 排队 RUNNING 执行中 SUCCEEDED 成功 FAILED 失败 CANCELLED 取消',
    `running_flag`    TINYINT GENERATED ALWAYS AS (IF(`status` = 'RUNNING' AND `deleted` = 0, 1, NULL)) STORED COMMENT '同 Agent 只允许一个 RUNNING：1 或 NULL',
    `seq`             BIGINT          NOT NULL DEFAULT 0 COMMENT '入队排序键，取触发消息的 seq；同 Agent 内按它升序领取',
    `error`           VARCHAR(512)    NOT NULL DEFAULT '' COMMENT '失败原因摘要，空串=没有失败',
    `start_time`      DATETIME(3)     DEFAULT NULL COMMENT '开始执行时刻',
    `end_time`        DATETIME(3)     DEFAULT NULL COMMENT '结束时刻',
    `create_time`     DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
    `update_time`     DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '更新时间',
    `deleted`         TINYINT         NOT NULL DEFAULT 0 COMMENT '逻辑删除：0正常 1已删除',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_agent_running` (`agent_id`, `running_flag`),
    KEY `idx_claim` (`status`, `agent_id`, `seq`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = 'Agent 任务队列';
