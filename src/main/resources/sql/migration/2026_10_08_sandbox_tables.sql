-- 2026-10-08 沙盒与 K8s 底座：三张新表，不改动任何既有表
-- 1) 顺序：cue_k8s_cluster（集群注册表）→ cue_task（队列）→ cue_sandbox（账本，引用前两者的业务码）
-- 2) 三张表都只建不改，脚本可重复执行（CREATE TABLE IF NOT EXISTS），正式库由他执行
-- 3) cue_k8s_cluster 建出来是空的：没有集群行 = 沙盒一律起不来，先跑 K8sClusterRegisterTest 登记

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

-- Agent 沙盒账本：1 个 Agent 同时只允许一个非终态沙盒，这条规则落在数据库而不是代码里
CREATE TABLE IF NOT EXISTS `cue_sandbox` (
    `id`           BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '沙盒ID',
    `agent_id`     BIGINT UNSIGNED NOT NULL COMMENT '归属智能体，指向 cue_agent.id；1:1 就钉在这一列',
    `user_id`      BIGINT UNSIGNED NOT NULL COMMENT '归属用户，跨用户访问一律拒绝',
    `task_id`      BIGINT UNSIGNED DEFAULT NULL COMMENT '建它或最后使用它的任务，指向 cue_task.id',
    `conn_code`    VARCHAR(64)     NOT NULL COMMENT '所在集群业务码，指向 cue_k8s_cluster.conn_code',
    `namespace`    VARCHAR(63)     NOT NULL COMMENT 'Pod 命名空间',
    `pod_name`     VARCHAR(63)     NOT NULL COMMENT 'Pod 名，同 Agent 重建时换名',
    `pod_uid`      VARCHAR(64)     NOT NULL DEFAULT '' COMMENT 'Pod UID，对账用：同名重建要能认出不是同一个',
    `profile`      VARCHAR(16)     NOT NULL DEFAULT 'DEV' COMMENT '档位，一期只有 DEV',
    `image`        VARCHAR(255)    NOT NULL COMMENT '建时镜像，事后改配置不影响已跑的行',
    `cpu_millis`   INT UNSIGNED    NOT NULL COMMENT '实配 CPU 毫核，余量求和按它',
    `memory_mb`    INT UNSIGNED    NOT NULL COMMENT '实配内存 MB，同上',
    `state`        VARCHAR(16)     NOT NULL DEFAULT 'RESERVED' COMMENT 'RESERVED 占位 STARTING 建Pod RUNNING 可用 RELEASING 停中 RELEASED 已停 FAILED 建失败 LOST 对账丢失',
    `active_flag`  TINYINT GENERATED ALWAYS AS (IF(`state` IN ('RESERVED','STARTING','RUNNING','RELEASING') AND `deleted` = 0, 1, NULL)) STORED COMMENT '非终态=1 终态=NULL；配 UNIQUE(agent_id, active_flag) 做 1:1',
    `expires_at`   DATETIME(3)     NOT NULL COMMENT '兜底回收时刻，建时=now+TTL，每次执行顺延',
    `stop_reason`  VARCHAR(512)    NOT NULL DEFAULT '' COMMENT '停止/失败原因，空串=正常停止',
    `released_at`  DATETIME(3)     DEFAULT NULL COMMENT '进入终态的时刻',
    `create_time`  DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
    `update_time`  DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '更新时间',
    `deleted`      TINYINT         NOT NULL DEFAULT 0 COMMENT '逻辑删除：0正常 1已删除；删掉就不占 1:1 额度',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_agent_active` (`agent_id`, `active_flag`),
    KEY `idx_state_expires` (`state`, `expires_at`),
    KEY `idx_conn_state` (`conn_code`, `state`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = 'Agent 沙盒账本';
