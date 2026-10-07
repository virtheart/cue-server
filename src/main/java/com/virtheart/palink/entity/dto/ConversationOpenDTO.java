package com.virtheart.palink.entity.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import lombok.Data;

/**
 * 打开单聊的入参：只有对端 Agent。归属由会话决定，不接受前端传 userId。
 */
@Data
@Schema(description = "打开会话入参")
public class ConversationOpenDTO {

    @NotNull(message = "请选择智能体")
    @Schema(description = "对端 Agent ID", requiredMode = Schema.RequiredMode.REQUIRED)
    private Long agentId;
}
