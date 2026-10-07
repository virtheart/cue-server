package com.virtheart.palink.entity.dto;

import jakarta.validation.constraints.NotBlank;
import lombok.Data;

/**
 * 登录入参。
 *
 * <p>password 不加 @Size 下限：长度规则属于注册约束，登录只要按原样交给 BCrypt 校验，
 * 否则老数据或改过规则后会把人锁在门外。
 */
@Data
public class LoginDTO {

    @NotBlank(message = "不能为空")
    private String username;

    @NotBlank(message = "不能为空")
    private String password;
}
