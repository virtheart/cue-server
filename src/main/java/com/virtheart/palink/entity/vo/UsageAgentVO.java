package com.virtheart.palink.entity.vo;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/**
 * 按智能体拆分的用量行：Tokens 页的列表项。
 *
 * <p>名字与头像在服务层就补齐（{@code —} 与空头像兜住"cue_agent 里查无此行"），
 * 端上不再拿 agentId 去查一次型号。
 */
@Data
@Schema(description = "单个智能体的 Token 用量")
public class UsageAgentVO {

    @Schema(description = "智能体 ID")
    private Long agentId;

    @Schema(description = "智能体名称；cue_agent 里找不到这一行时为 —")
    private String name;

    @Schema(description = "头像地址，由对象 key 现签、会过期；无头像或 Agent 行缺失时为空")
    private String avatar;

    @Schema(description = "头像的对象 key，端上拿它当图片缓存键")
    private String avatarKey;

    @Schema(description = "该智能体的总 token：SUM(total_tokens)")
    private long total;

    @Schema(description = "该智能体的输入 token 合计")
    private long input;

    @Schema(description = "该智能体的输出 token 合计")
    private long output;

    @Schema(description = "该智能体的调用次数")
    private long calls;
}
