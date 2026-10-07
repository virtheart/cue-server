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
