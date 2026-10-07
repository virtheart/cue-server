-- K8s 集群注册表：一行一个集群，沙盒与调度日志都按 conn_code 引用它
-- 目标库由 compose 的 MYSQL_DATABASE=cue 决定，这里不重复建库
-- 一期没有管理端界面：这一表由运维写库维护（沿用 cue_model_config 的口径），注入口子是门控测试类
-- conn_code 的唯一性走"生成列 + 联合唯一键"而不是裸 UNIQUE(conn_code)：
-- cue_api_credential.sql 与 cue_agent.sql 都写明了裸唯一键会撞上"逻辑删除后同码再也建不回来"，
-- 而这一表的 conn_code 是业务身份（沙盒行引用它），既不能没有唯一约束，也不能挡住重登记
CREATE TABLE IF NOT EXISTS `cue_k8s_cluster` (
    `id`                   BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '自增主键，仅库内使用',
    `conn_code`            VARCHAR(64)     NOT NULL COMMENT '业务码，创建后不可改；沙盒按它引用集群',
    `display_name`         VARCHAR(64)     NOT NULL COMMENT '展示名',
    `vendor`               VARCHAR(32)     NOT NULL DEFAULT '' COMMENT '厂商：ORBSTACK/ALIYUN 等，仅展示与路由辅助',
    `region`               VARCHAR(32)     NOT NULL DEFAULT '' COMMENT '地域，仅调度辅助',
    `api_server_url`       VARCHAR(255)    NOT NULL COMMENT 'API Server 地址，服务端解析 kubeconfig 派生，不接受入参',
    `default_namespace`    VARCHAR(63)     NOT NULL DEFAULT '' COMMENT '默认命名空间，空串表示用 palink.sandbox.namespace',
    `allowed_uses`         VARCHAR(255)    NOT NULL DEFAULT '' COMMENT '允许用途，逗号分隔；含 AGENT_SANDBOX 才进沙箱池',
    `kubeconfig_cipher`    TEXT            NOT NULL COMMENT 'kubeconfig 的 AES-256-GCM 密文，base64(iv||ct||tag)',
    `connect_timeout_ms`   INT UNSIGNED    NOT NULL DEFAULT 5000 COMMENT '建连超时毫秒',
    `request_timeout_ms`   INT UNSIGNED    NOT NULL DEFAULT 30000 COMMENT '单请求超时毫秒',
    `capacity_cpu_millis`  BIGINT UNSIGNED NOT NULL DEFAULT 0 COMMENT '兜底声明容量（毫核），仅在读不到节点容量时使用',
    `capacity_memory_mb`   BIGINT UNSIGNED NOT NULL DEFAULT 0 COMMENT '兜底声明容量（MB），同上',
    `priority`             INT             NOT NULL DEFAULT 100 COMMENT '调度升序：先试小值',
    `status`               VARCHAR(16)     NOT NULL DEFAULT 'ACTIVE' COMMENT 'ACTIVE 在用 DISABLED 停用（停用不参与调度）',
    `verify_status`        VARCHAR(16)     NOT NULL DEFAULT 'UNKNOWN' COMMENT 'UNKNOWN/PASSED/FAILED；凭据一改就打回 UNKNOWN',
    `cluster_version`      VARCHAR(32)     NOT NULL DEFAULT '' COMMENT '验证时读到的 K8s 版本',
    `verified_at`          DATETIME(3)     DEFAULT NULL COMMENT '最近一次验证时刻',
    `last_error`           VARCHAR(512)    NOT NULL DEFAULT '' COMMENT '最近一次失败原因，空串=没失败过（不用 NULL，免得"没查过"与"查过没问题"挤在同一列）',
    `create_time`          DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
    `update_time`          DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '更新时间；客户端缓存键用它，改一行就换客户端',
    `deleted`              TINYINT         NOT NULL DEFAULT 0 COMMENT '逻辑删除：0正常 1已删除',
    `conn_active_flag`     TINYINT GENERATED ALWAYS AS (IF(`deleted` = 0, 1, NULL)) STORED COMMENT '未删=1 已删=NULL；配 UNIQUE(conn_code, conn_active_flag) 让业务码在活行里唯一',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_conn_code_active` (`conn_code`, `conn_active_flag`),
    KEY `idx_schedule` (`status`, `verify_status`, `priority`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = 'K8s 集群注册表';
