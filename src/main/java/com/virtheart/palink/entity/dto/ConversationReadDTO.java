package com.virtheart.palink.entity.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotNull;
import lombok.Data;

/**
 * 推进已读游标的入参：客户端已经看到的最大 seq。
 */
@Data
@Schema(description = "标记已读入参")
public class ConversationReadDTO {

    @NotNull(message = "请给出已读到的序号")
    @Schema(description = "已看到的最大 seq，游标只前进不后退", requiredMode = Schema.RequiredMode.REQUIRED)
    private Long seq;
}
