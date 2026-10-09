package com.virtheart.palink.entity.vo;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.List;

/**
 * Tokens 页的一次聚合结果：总量 + 按智能体的拆分。
 *
 * <p>所有合计都是<b>非空数字</b>：库里 token 列可以为空（"没报"与"报了 0"是两回事），
 * 但出口一律把空折成 0——端上要画的是数值，不是二义的占位。
 *
 * <p>{@link #total} 只认 {@code SUM(total_tokens)}（供应商原值），不从 input+output 重算：
 * 个别行 total 为空而 input/output 有值时两者会不等，这里选择与账一致，而不是与算式一致。
 */
@Data
@Schema(description = "Token 用量")
public class UsageTokensVO {

    @Schema(description = "总 token：SUM(total_tokens)，行里为空的不计")
    private long total;

    @Schema(description = "输入 token 合计")
    private long input;

    @Schema(description = "输出 token 合计")
    private long output;

    @Schema(description = "命中缓存的输入 token 合计；是 input 的子集，不参与相加")
    private long cached;

    @Schema(description = "模型调用次数：cue_model_call_log 一次尝试算一行")
    private long calls;

    @Schema(description = "按智能体拆分，total 降序；无 agent 的调用（如标题生成）只进总量")
    private List<UsageAgentVO> agents;
}
