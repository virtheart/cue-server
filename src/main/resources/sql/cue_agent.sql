-- 智能体实例：一个用户可建多个，所有查询强制按 user_id 收口
-- 目标库由 compose 的 MYSQL_DATABASE=cue 决定，这里不重复建库
-- 名称不加唯一键：产品没要求同名互斥，加了反而撞上"逻辑删除后同名建不回来"
CREATE TABLE IF NOT EXISTS `cue_agent` (
    `id`               BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '智能体ID',
    `user_id`          BIGINT UNSIGNED NOT NULL COMMENT '归属用户ID，指向 cue_user.id；跨用户访问一律拒绝',
    `name`             VARCHAR(64)     NOT NULL COMMENT '智能体名称，界面展示与提示词里用',
    `avatar`           VARCHAR(255)    NOT NULL COMMENT '头像：本桶对象 key（users/{userId}/…）；空串=还没有头像；对外展示时由服务端展成 URL',
    `system_prompt`    TEXT            DEFAULT NULL COMMENT '系统提示词，决定这个智能体的角色设定',
    `tools_allow`      VARCHAR(255)    DEFAULT NULL COMMENT '工具白名单，逗号分隔；为空表示不限制',
    `tools_deny`       VARCHAR(255)    DEFAULT NULL COMMENT '工具黑名单，逗号分隔，优先级高于白名单',
    `status`           VARCHAR(16)     NOT NULL DEFAULT 'CREATED' COMMENT '状态：CREATED 已创建 RUNNING 运行中 SUSPENDED 已挂起 BANNED 已封禁（平台置位，封禁期间禁止改与删）',
    `create_time`      DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
    `update_time`      DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '更新时间',
    `deleted`          TINYINT         NOT NULL DEFAULT 0 COMMENT '逻辑删除：0正常 1已删除；删除态不放进 status，两件事各一个列',
    PRIMARY KEY (`id`),
    KEY `idx_user_id` (`user_id`, `deleted`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '智能体实例表';
