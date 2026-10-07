-- 用户表
-- 目标库由 compose 的 MYSQL_DATABASE=cue 决定，这里不重复建库
CREATE TABLE IF NOT EXISTS `cue_user` (
    `id`              BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '用户ID',
    `username`        VARCHAR(64)     NOT NULL COMMENT '登录名',
    `password`        VARCHAR(100)    NOT NULL COMMENT '密码散列，不落明文',
    `nickname`        VARCHAR(64)     DEFAULT NULL COMMENT '昵称',
    `avatar`          VARCHAR(255)    NOT NULL COMMENT '头像：本桶对象 key（users/{userId}/…）；空串=还没有头像；对外展示时由服务端展成 URL',
    `email`           VARCHAR(128)    DEFAULT NULL COMMENT '邮箱',
    `phone`           VARCHAR(20)     DEFAULT NULL COMMENT '手机号',
    `status`          TINYINT         NOT NULL DEFAULT 1 COMMENT '状态：1启用 0禁用',
    `last_login_time` DATETIME(3)     DEFAULT NULL COMMENT '最近登录时间',
    `create_time`     DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
    `update_time`     DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '更新时间',
    `deleted`         TINYINT         NOT NULL DEFAULT 0 COMMENT '逻辑删除：0正常 1已删除',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_username` (`username`),
    UNIQUE KEY `uk_email` (`email`),
    UNIQUE KEY `uk_phone` (`phone`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '用户表';
