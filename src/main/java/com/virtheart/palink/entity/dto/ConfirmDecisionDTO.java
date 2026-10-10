package com.virtheart.palink.entity.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import lombok.Data;

/**
 * 一次授权表态。
 *
 * <p>{@link #confirmed} 是包装类型而不是原始 {@code boolean}：请求体没带这个字段时 Jackson 会给
 * 原始类型补上 {@code false}，于是"少写一个字段"静默变成一次<b>拒绝</b>——用户根本没表过态，
 * Agent 的提议却被记成 DENIED。null 加 {@link NotNull} 让它按 400 退回去，而不是替用户做决定。
 */
@Data
@Schema(description = "授权决策")
public class ConfirmDecisionDTO {

    @NotBlank
    @Schema(description = "卡片上带的 toolCallId", requiredMode = Schema.RequiredMode.REQUIRED)
    private String toolCallId;

    @NotNull
    @Schema(description = "true 同意，false 拒绝", requiredMode = Schema.RequiredMode.REQUIRED)
    private Boolean confirmed;
}
