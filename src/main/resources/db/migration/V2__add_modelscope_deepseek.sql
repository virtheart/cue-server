-- 接入 ModelScope 推理服务的两个型号，并让它们排在第一、第二顺位。
-- 换顺位的原因是阿里百炼 Coding Plan 的月度额度已耗尽（上游 429 insufficient_quota，10-21 16:00 UTC 才重置），
-- 百炼三个型号退到 3/4/5 继续作兜底，不删行——额度回来就自动接上，删了等于把 10-09 那套配置口径丢掉。
-- 幂等仍靠 NOT EXISTS（不用 INSERT IGNORE：它把行级错误降级成 warning，插没插进去看不出来）。

INSERT INTO `cue_api_credential` (`provider`, `name`, `api_key`, `status`, `remark`)
SELECT 'modelscope', 'modelscope-inference', 'ms-857074cf-bed9-45d1-acf2-ec8cbdb9d850', 'ACTIVE', 'ModelScope 魔搭推理服务，按量计费；两个型号共用'
  FROM DUAL
 WHERE NOT EXISTS (SELECT 1 FROM `cue_api_credential` k
       WHERE k.`provider` = 'modelscope' AND k.`name` = 'modelscope-inference' AND k.`deleted` = 0);

INSERT INTO `cue_model_config` (`provider`, `model_code`, `display_name`, `credential_id`, `base_url`, `api_style`, `priority`, `status`, `stream`, `enable_thinking`)
SELECT 'modelscope', 'Qwen/Qwen3.8-Flash-Next', 'Qwen3.8 Flash Next', c.`id`, 'https://api-inference.modelscope.cn/v1', 'OPENAI_COMPAT', 1, 'ACTIVE', 1, 1
  FROM `cue_api_credential` c
 WHERE c.`provider` = 'modelscope' AND c.`name` = 'modelscope-inference' AND c.`deleted` = 0
   AND NOT EXISTS (SELECT 1 FROM `cue_model_config` m
        WHERE m.`provider` = 'modelscope' AND m.`model_code` = 'Qwen/Qwen3.8-Flash-Next' AND m.`deleted` = 0);

INSERT INTO `cue_model_config` (`provider`, `model_code`, `display_name`, `credential_id`, `base_url`, `api_style`, `priority`, `status`, `stream`, `enable_thinking`)
SELECT 'modelscope', 'deepseek-ai/DeepSeek-V4.1-Flash', 'DeepSeek V4.1 Flash', c.`id`, 'https://api-inference.modelscope.cn/v1', 'OPENAI_COMPAT', 2, 'ACTIVE', 1, 1
  FROM `cue_api_credential` c
 WHERE c.`provider` = 'modelscope' AND c.`name` = 'modelscope-inference' AND c.`deleted` = 0
   AND NOT EXISTS (SELECT 1 FROM `cue_model_config` m
        WHERE m.`provider` = 'modelscope' AND m.`model_code` = 'deepseek-ai/DeepSeek-V4.1-Flash' AND m.`deleted` = 0);

-- 百炼三个型号往后挪，保持原有的相对顺序。按 model_code 写死目标值而不是 priority + N：
-- 这条迁移重复执行（比如手工补跑）也只会被赋成同一组值，不会每跑一次就往后抖一格。
UPDATE `cue_model_config` SET `priority` = 3
 WHERE `provider` = 'bailian' AND `model_code` = 'deepseek-v4.1-flash' AND `deleted` = 0;
UPDATE `cue_model_config` SET `priority` = 4
 WHERE `provider` = 'bailian' AND `model_code` = 'qwen3.8-max' AND `deleted` = 0;
UPDATE `cue_model_config` SET `priority` = 5
 WHERE `provider` = 'bailian' AND `model_code` = 'qwen3.8-flash' AND `deleted` = 0;
