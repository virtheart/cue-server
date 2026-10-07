package com.virtheart.palink.entity.dto;

import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * 更新智能体入参（PUT /agent/{id}）。
 *
 * <p>每个字段都可为 null，null 表示保持原值——与 {@link RoleUpdateDTO} 一致。
 * 代价是没法把头像或提示词"清空"，真要清空时再单独开一个显式动作，不拿 null 当暗号。
 */
@Data
public class AgentUpdateDTO {

    @Size(max = 64, message = "长度不能超过 64")
    private String name;

    @Size(max = 255, message = "长度不能超过 255")
    private String avatar;

    @Size(max = 4000, message = "长度不能超过 4000")
    private String systemPrompt;

    @Size(max = 255, message = "长度不能超过 255")
    private String toolsAllow;

    @Size(max = 255, message = "长度不能超过 255")
    private String toolsDeny;

    /**
     * 状态：启停就是改这一列，不另开 /suspend 端点。
     *
     * <p>这里不收 BANNED——封禁是平台侧的处置动作，被处置的一方既不能自我解封，
     * 也不能改自己的实例（服务层对已封禁的行一律拒绝）。删除走 DELETE，不在这里。
     */
    @Pattern(regexp = "^$|^(CREATED|RUNNING|SUSPENDED)$", message = "只能是 CREATED、RUNNING、SUSPENDED")
    private String status;
}
