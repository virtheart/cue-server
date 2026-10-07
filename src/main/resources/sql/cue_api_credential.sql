-- 模型目录：一行 = 一个可以直接调起来的"型号 + 入口 + 密钥"组合。
-- 目标库由 compose 的 MYSQL_DATABASE=cue 决定，这里不重复建库。
-- 不加唯一键（同 cue_agent 的理由）：逻辑删除后同型号想再建会被索引挡住；重复行由服务层查重重叠校验拦。
-- 额度、计费、价格相关的列一律没有：现在只对接阿里百炼、开发期全模型共用一把 key，账目口径未定。
CREATE TABLE IF NOT EXISTS `cue_api_credential` (
    `id`           BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '密钥ID',
    `provider`     VARCHAR(32)     NOT NULL COMMENT '厂商标识，小写归一，如 bailian=阿里百炼',
    `name`         VARCHAR(64)     NOT NULL COMMENT '密钥别名，如 bailian-dev；型号配置按别名引用，不复制密钥串',
    `api_key`      VARCHAR(512)    NOT NULL COMMENT '密钥值：开发期明文入库（与 .env 同等安全级），上线前改存 hutool 密文并配 CUE_SECRET_KEY',
    `status`       VARCHAR(16)     NOT NULL DEFAULT 'ACTIVE' COMMENT '状态：ACTIVE 可用 DISABLED 停用（停用后引用它的型号在调度时被跳过）',
    `remark`       VARCHAR(255)    DEFAULT NULL COMMENT '备注，写清这把 key 属于哪个百炼账号/资源包',
    `create_time`  DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
    `update_time`  DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '更新时间',
    `deleted`      TINYINT         NOT NULL DEFAULT 0 COMMENT '逻辑删除：0正常 1已删除',
    PRIMARY KEY (`id`),
    KEY `idx_provider_name` (`provider`, `name`, `deleted`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '供应商密钥表';
