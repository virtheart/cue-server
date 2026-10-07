package com.virtheart.palink.entity.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * 注册入参（POST /auth/register，同时也是 POST /user 的建号入参）。
 *
 * <p>这里不接收 id、status、deleted、时间戳——账号状态和审计时间由服务端与数据库默认值决定，
 * 客户端传不进来。
 */
@Data
public class RegisterDTO {

    @NotBlank(message = "不能为空")
    @Size(min = 3, max = 64, message = "长度需在 3-64 之间")
    @Pattern(regexp = "^[A-Za-z0-9_-]+$", message = "只能由字母、数字、下划线、短横线组成")
    private String username;

    @NotBlank(message = "不能为空")
    @Size(min = 8, max = 32, message = "长度需在 8-32 之间")
    private String password;

    @Size(max = 255, message = "长度不能超过 255")
    @Schema(description = "头像对象 key，必须是 /file/upload 返回的那个；留空则由服务端按用户名生成默认头像",
            requiredMode = Schema.RequiredMode.NOT_REQUIRED)
    private String avatar;

    @Size(max = 64, message = "长度不能超过 64")
    private String nickname;

    @Email(message = "格式不正确")
    @Size(max = 128, message = "长度不能超过 128")
    private String email;

    @Pattern(regexp = "^$|^1[3-9]\\d{9}$", message = "必须是 11 位手机号")
    private String phone;
}
