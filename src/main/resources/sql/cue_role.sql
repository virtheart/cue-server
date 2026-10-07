-- 角色与用户-角色关联：Sa-Token 角色校验的数据源
-- 目标库由 compose 的 MYSQL_DATABASE=cue 决定，这里不重复建库
CREATE TABLE IF NOT EXISTS `cue_role` (
    `id`          BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '角色ID',
    `code`        VARCHAR(64)     NOT NULL COMMENT '角色标识，程序内使用（Sa-Token 角色校验比对这个值）',
    `name`        VARCHAR(64)     NOT NULL COMMENT '角色名称，界面展示用',
    `remark`      VARCHAR(255)    DEFAULT NULL COMMENT '备注',
    `status`      TINYINT         NOT NULL DEFAULT 1 COMMENT '状态：1启用 0禁用',
    `create_time` DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
    `update_time` DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '更新时间',
    `deleted`     TINYINT         NOT NULL DEFAULT 0 COMMENT '逻辑删除：0正常 1已删除',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_code` (`code`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '角色表';

-- 授予关系：不建 deleted，授予/撤销就是插入与物理删除
-- 逻辑删除会让"撤销角色"留下 deleted=1 的旧关系，重新授予时要么撞唯一键、要么读到脏历史
-- 谁在什么时候授的由审计日志承担，不塞进这张关系表
CREATE TABLE IF NOT EXISTS `cue_user_role` (
    `id`          BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '主键',
    `user_id`     BIGINT UNSIGNED NOT NULL COMMENT '用户ID，指向 cue_user.id',
    `role_id`     BIGINT UNSIGNED NOT NULL COMMENT '角色ID，指向 cue_role.id',
    `create_time` DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '授予时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_user_role` (`user_id`, `role_id`),
    KEY `idx_role_id` (`role_id`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '用户与角色关联表';
