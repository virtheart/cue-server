package com.virtheart.palink.entity.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * 新建智能体入参（POST /agent）。
 *
 * <p>不含 id、user_id、status、deleted 与时间戳：归属由登录态决定，状态与时间交给数据库默认值，
 * 免得客户端造出一个"一上线就是运行中"的实例。
 */
@Data
public class AgentCreateDTO {

    @NotBlank(message = "不能为空")
    @Size(max = 64, message = "长度不能超过 64")
    private String name;

    @NotBlank(message = "不能为空")
    @Size(max = 255, message = "长度不能超过 255")
    @Schema(description = "头像对象 key，必填", requiredMode = Schema.RequiredMode.REQUIRED)
    private String avatar;

    @Size(max = 4000, message = "长度不能超过 4000")
    private String systemPrompt;

    @Size(max = 255, message = "长度不能超过 255")
    private String toolsAllow;

    @Size(max = 255, message = "长度不能超过 255")
    private String toolsDeny;
}
