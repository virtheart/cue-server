package com.virtheart.palink.entity.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * 新建角色入参（POST /role）。
 *
 * <p>不含 id、status、deleted 与时间戳：状态由 {@code PUT /role/{id}} 显式改，
 * 其余交给数据库默认值，免得客户端造出一个"一上线就禁用"的角色。
 */
@Data
public class RoleCreateDTO {

    @NotBlank(message = "不能为空")
    @Pattern(regexp = "^[a-z][a-z0-9_-]{1,63}$",
            message = "需以小写字母开头，只能由小写字母、数字、下划线、短横线组成，长度 2-64")
    private String code;

    @NotBlank(message = "不能为空")
    @Size(max = 64, message = "长度不能超过 64")
    private String name;

    @Size(max = 255, message = "长度不能超过 255")
    private String remark;
}
