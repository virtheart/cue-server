package com.virtheart.palink.entity.vo;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/**
 * 模型探测结果：这一句是谁答的、试了几个候选、花了多少 token。
 */
@Data
@Schema(description = "模型探测结果")
public class ModelProbeVO {

    @Schema(description = "实际回答的型号名")
    private String modelCode;

    @Schema(description = "实际回答的厂商")
    private String provider;

    @Schema(description = "本次一共试了几个候选，1 表示首选即成功")
    private Integer attemptsUsed;

    @Schema(description = "模型正文，不含思考内容")
    private String reply;

    @Schema(description = "供应商返回的 finishReason 原值")
    private String finishReason;

    @Schema(description = "输入 token，供应商未报则为空")
    private Integer inputTokens;

    @Schema(description = "输出 token，供应商未报则为空")
    private Integer outputTokens;

    @Schema(description = "命中缓存的输入 token，是输入的子集")
    private Integer cachedTokens;

    @Schema(description = "总 token，供应商报的原值")
    private Integer totalTokens;

    @Schema(description = "本服务侧端到端耗时毫秒")
    private Long latencyMs;

    @Schema(description = "首字耗时毫秒")
    private Long firstTokenMs;
}
