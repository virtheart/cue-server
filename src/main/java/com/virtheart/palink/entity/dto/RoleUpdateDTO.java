package com.virtheart.palink.entity.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * 角色更新入参（PUT /role/{id}）。
 *
 * <p>刻意不含 code：它是 Sa-Token 比对用的身份标识，改了等于换了一个角色，
 * 已经授予的关系会静默失效。要换标识就新建一个再撤销旧的。
 *
 * <p>字段为 null 表示"不改这一项"；remark 传空串表示清空备注。
 */
@Data
public class RoleUpdateDTO {

    @Size(max = 64, message = "长度不能超过 64")
    private String name;

    @Size(max = 255, message = "长度不能超过 255")
    private String remark;

    @Min(value = 0, message = "只能是 0 或 1")
    @Max(value = 1, message = "只能是 0 或 1")
    private Integer status;
}
