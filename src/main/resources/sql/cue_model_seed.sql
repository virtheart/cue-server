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
