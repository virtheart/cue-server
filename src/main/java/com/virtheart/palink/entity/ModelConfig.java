package com.virtheart.palink.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 模型配置，对应表 cue_model_config：一行 = 一个可以直接调起来的"型号 + 入口 + 密钥"。
 *
 * <p>调度只读三件事：{@link #status} 可不可用、{@link #priority} 谁在前、{@link #maxConcurrency}
 * 还有没有空闲位。在途调用数不落在表里——那是运行态，存成列必然与真实值漂移。
 */
@Data
@TableName("cue_model_config")
public class ModelConfig {

    /** 型号配置 ID，数据库自增。 */
    @TableId(type = IdType.AUTO)
    private Long id;

    /**
     * 厂商标识，小写归一，如 bailian。
     *
     * <p>它只是厂商归属，不是 SDK 的分派键：分派看 {@link #apiStyle} 与 {@link #baseUrl}，
     * 同一个百炼账号既能走兼容模式也能走原生路径。
     */
    private String provider;

    /** 供应商侧型号名，如 qwen3.8-flash；与 provider 一起定位一个可调用型号。 */
    private String modelCode;

    /** 展示名称，为空时界面回退显示 modelCode。 */
    private String displayName;

    /** 引用的密钥行，指向 cue_api_credential.id。 */
    private Long credentialId;

    /**
     * 服务地址，空串表示沿用厂商默认。
     *
     * <p>兼容模式填到版本段为止（如 https://host/compatible-mode/v1），框架在其后自动接 /chat/completions。
     */
    private String baseUrl;

    /** 调用协议：OPENAI_COMPAT 走兼容模式、DASHSCOPE_NATIVE 走百炼原生。决定 SDK 与参数名。 */
    private String apiStyle;

    /** 优先级，1 最高、N 递增；调度从最小的往下找第一个空闲的。 */
    private Integer priority;

    /** 并发上限：同一时刻允许在途的调用数。默认 10。 */
    private Integer maxConcurrency;

    /**
     * 状态：ACTIVE 可调度、DISABLED 人工禁用、COOLDOWN 连续失败冷却、QUOTA_EXHAUSTED 上游账号额度耗尽。
     *
     * <p>后两者都是"暂时别选我"，到期由调度器按 {@link #cooldownUntil} 自动放回候选；
     * 删除是另一件事，看 deleted。
     */
    private String status;

    /** 放回候选的时间，COOLDOWN 与 QUOTA_EXHAUSTED 都用它；ACTIVE/DISABLED 时忽略。 */
    private LocalDateTime cooldownUntil;

    /** 是否流式调用：0 否、1 是。列是 TINYINT，与 deleted 一样按整型读，避免布尔语义猜。 */
    private Integer stream;

    /**
     * 思考模式：0 关、1 开。
     *
     * <p>调用侧读这一列并通过 additionalBodyParam 下发，不在代码里写死——本期策略是一律开启，
     * 不支持思考的型号不入这张表。OpenAI 兼容扩展不读 ModelCreationContext 上的思考开关，只能走 body。
     */
    private Integer enableThinking;

    /** 上下文窗口 token，为空表示按供应商默认。 */
    private Integer contextWindow;

    /** 单次输出 token 上限，为空表示不限制。 */
    private Integer maxOutputTokens;

    /** 调用默认值 JSON：temperature、topP、maxTokens、seed 等；缺字段即不传。 */
    private String genOptions;

    /** 创建时间，由 MySQL 默认值维护。 */
    private LocalDateTime createTime;

    /** 更新时间，由 MySQL 的 ON UPDATE 自动维护。 */
    private LocalDateTime updateTime;

    /** 逻辑删除标记：0 正常，1 已删除。查询自动追加 deleted = 0。 */
    @TableLogic
    @JsonIgnore
    private Integer deleted;
}
