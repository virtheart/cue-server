-- 恢复任务要知道自己在恢复哪一条未决授权。列可空：USER/TIMER/WEBHOOK 三种触发都没有它。
-- 不并进 V3 是因为 V3 可能已被某个库应用过——Flyway 不许改已应用的迁移。
ALTER TABLE `cue_task`
    ADD COLUMN `pending_confirm_id` BIGINT UNSIGNED DEFAULT NULL COMMENT 'CONFIRM 任务挂的 cue_pending_confirm.id；其余触发为 NULL' AFTER `seq`;
