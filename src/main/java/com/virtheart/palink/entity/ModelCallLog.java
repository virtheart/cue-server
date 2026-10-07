package com.virtheart.palink.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 模型调用日志，对应表 cue_model_call_log：一次尝试一行，只增不改。
 *
 * <p>这张表是 token 统计、故障排查和未来账目的唯一原始凭证，所以没有逻辑删除列——
 * 凭证不能被"删了但还在表里"。统计走查询时聚合，不建汇总表。
 *
 * <p>{@link #userId} 与 {@link #agentId} 必须由调用方显式带上：写日志的线程常在 Reactor 工作线程上，
 * 任何依赖请求上下文自动填充的字段在那里都是空的（vhsys 实测 292 行日志里 290 行的操作人为空，
 * 只有走请求线程的连通性测试有值）。
 */
@Data
@TableName("cue_model_call_log")
public class ModelCallLog {

    /** 日志 ID，数据库自增。 */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 发起调用的用户，统计的第一维度。 */
    private Long userId;

    /** 归属智能体，指向 cue_agent.id；非 Agent 链路（如标题生成）为空。 */
    private Long agentId;

    /** 会话标识，与 IM 侧 conversationId 一致；无会话上下文时为空。 */
    private String conversationId;

    /** 触发本次调用的消息 ID，用于把 token 落到具体一轮。 */
    private String messageId;

    /** 调用用途：AGENT_RUN 对话执行、TITLE 标题生成、COMPRESS 上下文压缩、PROBE 连通性测试等。 */
    private String scene;

    /** 第几次尝试，从 1 开始；一次业务调用失败换型号会留下多行。 */
    private Integer attemptNo;

    /** 命中的 cue_model_config 行，事后可对上当时的入口与密钥。 */
    private Long modelConfigId;

    /** 厂商快照。改配置不影响历史账。 */
    private String provider;

    /** 型号名快照，同上。 */
    private String modelCode;

    /** 供应商侧请求 ID，对账与提工单用。 */
    private String requestId;

    /** 本次是否流式调用：0 否、1 是。 */
    private Integer stream;

    /** 本次实际生效的调用参数 JSON 快照，含 enable_thinking 的实发值。 */
    private String optionsSnapshot;

    /** 请求消息条数。 */
    private Integer inputMsgCount;

    /** 请求正文字符数，用来校核估算口径与实测口径的比例。 */
    private Integer inputChars;

    /** 下发给模型的工具定义数。 */
    private Integer toolSchemaCount;

    /** 结果：SUCCESS、UPSTREAM_ERROR、TIMEOUT、CANCELED、REJECTED。 */
    private String status;

    /** 供应商返回的 finishReason 原值；length 截断在这里才看得出来。 */
    private String finishReason;

    /** 响应里的工具调用数量。 */
    private Integer toolUseCount;

    /**
     * 输入 token。
     *
     * <p>取不到就留空，不填 0：0 是"供应商报了 0"这个观测值，空是"没报"，两者混了就统计失真。
     */
    private Integer inputTokens;

    /** 输出 token，同上。 */
    private Integer outputTokens;

    /** 命中缓存的输入 token，是 inputTokens 的子集，不参与相加。 */
    private Integer cachedTokens;

    /** 思考链输出 token。本期一律开思考所以要看得到它；供应商不报则留空。 */
    private Integer reasoningTokens;

    /** 总 token，供应商报的原值。 */
    private Integer totalTokens;

    /** 调用开始时间，统计按它分组。 */
    private LocalDateTime startTime;

    /** 本服务侧端到端耗时毫秒。 */
    private Long latencyMs;

    /** 流式首字耗时毫秒；非流式时它贴近总耗时，这是定义本身而不是漏量。 */
    private Long firstTokenMs;

    /** 供应商侧执行耗时毫秒，由 usage 里的秒值换算。 */
    private Long providerTimeMs;

    /** 异常类名。 */
    private String errorType;

    /**
     * HTTP 状态码，429 与 5xx 是冷却与额度判定的依据。
     *
     * <p>成功时框架不回状态码就留空，不写死 200——那是推断不是观测。
     */
    private Integer httpStatus;

    /** 错误摘要，不含密钥与请求正文。 */
    private String errorMsg;

    /** 供应商响应里的私有附加信息原样快照；加列之前先落这里。 */
    private String metadata;

    /** 日志写入时间，由 MySQL 默认值维护。 */
    private LocalDateTime createTime;
}
