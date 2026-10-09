-- 首次线上部署的基线（V1）：原 sql/ 下 10 张表 DDL + sql/migration/ 两个增量的终态，合并为一份。
-- 结构迁移自此归 Flyway 执行：仓库里这份就是运维执行的那份，不再存在两份需要对齐的问题。

-- 用户表
-- 目标库由 compose 的 MYSQL_DATABASE=cue 决定，这里不重复建库
CREATE TABLE IF NOT EXISTS `cue_user` (
    `id`              BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '用户ID',
    `username`        VARCHAR(64)     NOT NULL COMMENT '登录名',
    `password`        VARCHAR(100)    NOT NULL COMMENT '密码散列，不落明文',
    `nickname`        VARCHAR(64)     DEFAULT NULL COMMENT '昵称',
    `avatar`          VARCHAR(255)    NOT NULL COMMENT '头像：本桶对象 key（users/{userId}/…）；空串=还没有头像；展示用的地址由服务端在出口现签，会过期，所以不落库',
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

-- 智能体实例：一个用户可建多个，所有查询强制按 user_id 收口
-- 目标库由 compose 的 MYSQL_DATABASE=cue 决定，这里不重复建库
-- 名称不加唯一键：产品没要求同名互斥，加了反而撞上"逻辑删除后同名建不回来"
CREATE TABLE IF NOT EXISTS `cue_agent` (
    `id`               BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '智能体ID',
    `user_id`          BIGINT UNSIGNED NOT NULL COMMENT '归属用户ID，指向 cue_user.id；跨用户访问一律拒绝',
    `name`             VARCHAR(64)     NOT NULL COMMENT '智能体名称，界面展示与提示词里用',
    `avatar`           VARCHAR(255)    NOT NULL COMMENT '头像：本桶对象 key（users/{userId}/… 或内置的 system/avatars/…）；空串=还没有头像；展示用的地址由服务端在出口现签，会过期，所以不落库',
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

-- 系统内置的 Agent 默认头像：由 /init 从 jar 里那批成品图上传，一行一个对象。
-- 只存 key 不存 URL（桶私有，链接会过期）；也不存字节数与宽高——展示形状由端上决定。
-- 数据不在这里种：/init 是初始化的唯一入口，SQL 只管结构。
CREATE TABLE IF NOT EXISTS `cue_default_avatar` (
    `id`          BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '内置头像ID',
    `name`        VARCHAR(64)     NOT NULL COMMENT '标识，来自内置文件名，如 coder/planner',
    `avatar_key`  VARCHAR(255)    NOT NULL COMMENT '本桶对象 key（system/avatars/{name}.png）；不存 URL',
    `sort`        INT             NOT NULL DEFAULT 0 COMMENT '展示顺序，小的在前',
    `enabled`     TINYINT         NOT NULL DEFAULT 1 COMMENT '0=停用：已引用它的 Agent 照常显示，新的选择里不再出现',
    `create_time` DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
    `update_time` DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '更新时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_avatar_key` (`avatar_key`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '系统内置 Agent 默认头像';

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

-- 模型目录：一行 = 一个可以直接调起来的"型号 + 入口 + 密钥"组合，调度就靠这张表的 status、priority、max_concurrency。
-- 目标库由 compose 的 MYSQL_DATABASE=cue 决定，这里不重复建库。
-- 状态承载调度事实而不是删除事实：COOLDOWN/QUOTA_EXHAUSTED 都是"暂时别选我"，与 deleted 是两件事各一列。
-- 在途调用数不入库：它是运行态，存成列就与真实值必然漂移；由调度器自己数——单实例下内存计数就是准的，
--   真要多个实例那天再换成跨节点租约（Redis），现在不预置。
-- 没有价格、额度、用量列：只对接阿里百炼、开发期全型号共用一把 key，账目口径未定；用量另见 cue_model_call_log。
CREATE TABLE IF NOT EXISTS `cue_model_config` (
    `id`               BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '型号配置ID',
    `provider`         VARCHAR(32)     NOT NULL COMMENT '厂商标识，小写归一，如 bailian=阿里百炼；协议前缀看 base_url，本字段不承载',
    `model_code`       VARCHAR(100)    NOT NULL COMMENT '供应商侧型号名，如 qwen3.8-max；与 provider 一起定位一个可调用型号',
    `display_name`     VARCHAR(100)    DEFAULT NULL COMMENT '展示名称，管理端与Agent选模型时用；为空则回退显示 model_code',
    `credential_id`    BIGINT UNSIGNED NOT NULL COMMENT '引用 cue_api_credential.id；一把key被多个型号用是常态，密钥不在这里复制',
    `base_url`         VARCHAR(255)    NOT NULL DEFAULT '' COMMENT '服务地址，空串表示沿用厂商默认地址；OpenAI 兼容网关填到版本段为止，如 https://host/compatible-mode/v1',
    `api_style`        VARCHAR(32)     NOT NULL DEFAULT 'OPENAI_COMPAT' COMMENT '调用协议：OPENAI_COMPAT 走兼容模式 DASHSCOPE_NATIVE 走百炼原生；决定 SDK 与参数名',
    `priority`         INT             NOT NULL DEFAULT 100 COMMENT '优先级，1最高、N递增；调度按 status 过滤后从 priority 最小往下找',
    `max_concurrency`  INT             NOT NULL DEFAULT 10 COMMENT '并发上限：同一时刻允许在途的调用数。调度条件=status可用 且 在途数<本值，取 priority 最小的第一个空闲型号',
    `status`           VARCHAR(16)     NOT NULL DEFAULT 'ACTIVE' COMMENT '状态：ACTIVE 可调度 DISABLED 人工禁用 COOLDOWN 连续失败冷却 QUOTA_EXHAUSTED 上游账号额度耗尽（后三者在调度时跳过）',
    `cooldown_until`   DATETIME(3)     DEFAULT NULL COMMENT '放回候选的时间：COOLDOWN 与 QUOTA_EXHAUSTED 都用它，到期由调度器自动放回；ACTIVE/DISABLED 时忽略',
    `stream`           TINYINT         NOT NULL DEFAULT 1 COMMENT '是否流式调用：0否 1是',
    `enable_thinking`  TINYINT         NOT NULL DEFAULT 1 COMMENT '思考模式：0关 1开。本期一律下发1；调用侧读这一列而不是写死，将来出现必须关思考才稳的型号不必改结构。不支持思考的型号不入本表',
    `context_window`   INT             DEFAULT NULL COMMENT '上下文窗口token，为空表示按供应商默认',
    `max_output_tokens` INT            DEFAULT NULL COMMENT '单次输出token上限，为空表示不限制',
    `gen_options`      JSON            DEFAULT NULL COMMENT '调用默认值JSON：temperature、topP、maxTokens、timeout、maxAttempts 等，缺字段即不传',
    `create_time`      DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
    `update_time`      DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '更新时间',
    `deleted`          TINYINT         NOT NULL DEFAULT 0 COMMENT '逻辑删除：0正常 1已删除；删除态不放进 status',
    PRIMARY KEY (`id`),
    KEY `idx_select` (`deleted`, `status`, `priority`),
    KEY `idx_provider_model` (`provider`, `model_code`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '模型配置表';

-- 模型调用日志：所有 token 统计、限额判断与排障的唯一事实源，一次调用一行，只增不改。
-- 目标库由 compose 的 MYSQL_DATABASE=cue 决定，这里不重复建库。
-- 不做逻辑删除：账和凭证不能"删了还在表里"；要清就是归档，不是置 deleted。
-- 统计不建汇总表：照 vhsys 的做法查询时一次 SQL 聚合（AiTokenStatsServiceImpl），日志到几十万行仍然够快，真慢了再加日粒度 rollup。
CREATE TABLE IF NOT EXISTS `cue_model_call_log` (
    `id`                BIGINT UNSIGNED NOT NULL AUTO_INCREMENT COMMENT '日志ID',
    `user_id`           BIGINT UNSIGNED NOT NULL COMMENT '发起调用的用户，取自会话；统计的第一维度',
    `agent_id`          BIGINT UNSIGNED DEFAULT NULL COMMENT '归属智能体，指向 cue_agent.id；非Agent链路（如标题生成）为空',
    `conversation_id`   VARCHAR(64)     DEFAULT NULL COMMENT '会话标识，与 IM 侧 conversationId 一致；无会话上下文时为空',
    `message_id`        VARCHAR(64)     DEFAULT NULL COMMENT '触发本次调用的消息ID，用于把 token 落到具体一轮',
    `scene`             VARCHAR(32)     NOT NULL DEFAULT 'AGENT_RUN' COMMENT '调用用途：AGENT_RUN 对话执行、TITLE 标题生成、COMPRESS 上下文压缩等，由调用点传',
    `attempt_no`        INT             NOT NULL DEFAULT 1 COMMENT '第几次尝试，从1开始；同一次业务调用失败换型号会留下多行',
    `model_config_id`   BIGINT UNSIGNED NOT NULL COMMENT '命中的 cue_model_config.id 行，事后可对上当时的入口与密钥',
    `provider`          VARCHAR(32)     NOT NULL COMMENT '厂商快照，取自命中行；改配置不影响历史账',
    `model_code`        VARCHAR(100)    NOT NULL COMMENT '型号名快照，同上',
    `request_id`        VARCHAR(64)     DEFAULT NULL COMMENT '供应商侧请求ID，对账与工单用',
    `stream`            TINYINT         NOT NULL DEFAULT 1 COMMENT '本次是否流式调用',
    `options_snapshot`  JSON            DEFAULT NULL COMMENT '本次实际生效的调用参数JSON快照（含 enableThinking 实发值）',
    `input_msg_count`   INT             DEFAULT NULL COMMENT '请求消息条数',
    `input_chars`       INT             DEFAULT NULL COMMENT '请求正文字符数，估算口径与实测口径对不上时用它的比例',
    `tool_schema_count` INT             DEFAULT NULL COMMENT '下发给模型的工具定义数',
    `status`            VARCHAR(16)     NOT NULL COMMENT '结果：SUCCESS 成功 UPSTREAM_ERROR 供应商报错 TIMEOUT 超时 CANCELED 已取消 REJECTED 被调度拒绝',
    `finish_reason`     VARCHAR(32)     DEFAULT NULL COMMENT '供应商返回的 finishReason 原值，length 截断在这里能看出来',
    `tool_use_count`    INT             DEFAULT NULL COMMENT '响应里的工具调用数量',
    `input_tokens`      INT             DEFAULT NULL COMMENT '输入token；取不到留空，不填0——0是观测值，空是没报',
    `output_tokens`     INT             DEFAULT NULL COMMENT '输出token，同上',
    `cached_tokens`     INT             DEFAULT NULL COMMENT '命中缓存的输入token，是 input_tokens 的子集，不参与相加',
    `reasoning_tokens`  INT             DEFAULT NULL COMMENT '思考链输出token，本期强制开思考所以要看得到它；供应商不报则留空',
    `total_tokens`      INT             DEFAULT NULL COMMENT '总token，供应商报的原值',
    `start_time`        DATETIME(3)     NOT NULL COMMENT '调用开始时间，统计按它分组',
    `latency_ms`        BIGINT          DEFAULT NULL COMMENT '本服务侧端到端耗时毫秒',
    `first_token_ms`    BIGINT          DEFAULT NULL COMMENT '流式首字耗时毫秒，非流式为空',
    `provider_time_ms`  BIGINT          DEFAULT NULL COMMENT '供应商侧执行耗时毫秒，由 usage 里的秒值换算',
    `error_type`        VARCHAR(64)     DEFAULT NULL COMMENT '异常类名',
    `http_status`       INT             DEFAULT NULL COMMENT 'HTTP状态码，429与5xx是冷却与额度判定的依据；成功调用供应商不给状态码时留空，不写死200',
    `error_msg`         VARCHAR(512)    DEFAULT NULL COMMENT '错误摘要，不含密钥与请求正文',
    `metadata`          JSON            DEFAULT NULL COMMENT '供应商响应里的私有附加信息原样快照，加列之前先落这里',
    `create_time`       DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '日志写入时间',
    PRIMARY KEY (`id`),
    KEY `idx_user_time` (`user_id`, `start_time`),
    KEY `idx_user_agent_time` (`user_id`, `agent_id`, `start_time`),
    KEY `idx_model_time` (`model_config_id`, `start_time`),
    KEY `idx_conversation` (`conversation_id`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = '模型调用日志表';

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
    `stop_reason`  VARCHAR(512)    NOT NULL DEFAULT '' COMMENT '停止/失败原因；是否正常停止以终态 RELEASED（released_at 已落）为准，不看本列空否；回收器覆盖空串是刻意的（那是调用方 finally 没跑成的证据）',
    `released_at`  DATETIME(3)     DEFAULT NULL COMMENT '进入终态的时刻',
    `create_time`  DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
    `update_time`  DATETIME(3)     NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '更新时间',
    `deleted`      TINYINT         NOT NULL DEFAULT 0 COMMENT '逻辑删除：0正常 1已删除；删掉就不占 1:1 额度',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_agent_active` (`agent_id`, `active_flag`),
    KEY `idx_state_expires` (`state`, `expires_at`),
    KEY `idx_conn_state` (`conn_code`, `state`)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci COMMENT = 'Agent 沙盒账本';

-- 百炼 Coding Plan 模型种子：与 vhsys db/migration/boot/s008 同源（脚本原样提取，未手抄），三型号共用一把 key。
-- 目标库由 compose 的 MYSQL_DATABASE=cue 决定，这里不重复建库。
-- cue_model_config 没有唯一键（见建表注释），幂等靠 NOT EXISTS 而不是 INSERT IGNORE：
--   INSERT IGNORE 会把任何行级错误降级成 warning 并静默跳过整行，插没进去看不出来。

INSERT INTO `cue_api_credential` (`provider`, `name`, `api_key`, `status`, `remark`)
SELECT 'bailian', 'bailian-dev', 'sk-sp-H.DYMMHR.J2i7.MEYCIQCmiDuDwNc2Y6vo_VqaySI5QyU-XnHe-xZg2cakvmDxNgIhAP7zbQbxlpnyYeMzjxL2iYYsbs7RR88OwyBE2BZF5PyN', 'ACTIVE', '阿里百炼 Coding Plan 资源包，三个型号共用'
  FROM DUAL
 WHERE NOT EXISTS (SELECT 1 FROM `cue_api_credential` k
       WHERE k.`provider` = 'bailian' AND k.`name` = 'bailian-dev' AND k.`deleted` = 0);

INSERT INTO `cue_model_config` (`provider`, `model_code`, `display_name`, `credential_id`, `base_url`, `api_style`, `priority`, `status`, `stream`, `enable_thinking`)
SELECT 'bailian', 'deepseek-v4.1-flash', 'DeepSeek V4.1 Flash', c.`id`, 'https://token-plan.cn-beijing.maas.aliyuncs.com/compatible-mode/v1', 'OPENAI_COMPAT', 1, 'ACTIVE', 1, 1
  FROM `cue_api_credential` c
 WHERE c.`provider` = 'bailian' AND c.`name` = 'bailian-dev' AND c.`deleted` = 0
   AND NOT EXISTS (SELECT 1 FROM `cue_model_config` m
        WHERE m.`provider` = 'bailian' AND m.`model_code` = 'deepseek-v4.1-flash' AND m.`deleted` = 0);

INSERT INTO `cue_model_config` (`provider`, `model_code`, `display_name`, `credential_id`, `base_url`, `api_style`, `priority`, `status`, `stream`, `enable_thinking`)
SELECT 'bailian', 'qwen3.8-max', 'Qwen3.8 Max', c.`id`, 'https://token-plan.cn-beijing.maas.aliyuncs.com/compatible-mode/v1', 'OPENAI_COMPAT', 2, 'ACTIVE', 1, 1
  FROM `cue_api_credential` c
 WHERE c.`provider` = 'bailian' AND c.`name` = 'bailian-dev' AND c.`deleted` = 0
   AND NOT EXISTS (SELECT 1 FROM `cue_model_config` m
        WHERE m.`provider` = 'bailian' AND m.`model_code` = 'qwen3.8-max' AND m.`deleted` = 0);

INSERT INTO `cue_model_config` (`provider`, `model_code`, `display_name`, `credential_id`, `base_url`, `api_style`, `priority`, `status`, `stream`, `enable_thinking`)
SELECT 'bailian', 'qwen3.8-flash', 'Qwen3.8 Flash', c.`id`, 'https://token-plan.cn-beijing.maas.aliyuncs.com/compatible-mode/v1', 'OPENAI_COMPAT', 3, 'ACTIVE', 1, 1
  FROM `cue_api_credential` c
 WHERE c.`provider` = 'bailian' AND c.`name` = 'bailian-dev' AND c.`deleted` = 0
   AND NOT EXISTS (SELECT 1 FROM `cue_model_config` m
        WHERE m.`provider` = 'bailian' AND m.`model_code` = 'qwen3.8-flash' AND m.`deleted` = 0);
