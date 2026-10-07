package com.virtheart.palink.entity.dto;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * 用户资料与状态更新入参（PUT /user/{id}）。
 *
 * <p>刻意不含 password 与 username：改密码是认证域的事（要校验旧密码），登录名是身份标识不做可变资料。
 * 字段为 null 表示"不改这一项"，由 MyBatis-Plus 的 NOT_NULL 更新策略跳过该列。
 */
@Data
public class UserUpdateDTO {

    @Size(max = 64, message = "长度不能超过 64")
    private String nickname;

    // 上限跟着列宽走（cue_user.avatar 是 VARCHAR(255)，见 sql/cue_user.sql）：留 512 时 256~512 字符的值
    // 能过 Bean Validation，到写库那一步才被 MySQL 按"Data too long"顶回来（严格模式下是 1406），
    // 校验面比列宽还松等于把 400 变成 500。迁移脚本 sql/migration/2026_10_06_avatar_not_null.sql 收的就是这一列。
    @Size(max = 255, message = "长度不能超过 255")
    private String avatar;

    @Email(message = "格式不正确")
    @Size(max = 128, message = "长度不能超过 128")
    private String email;

    @Pattern(regexp = "^$|^1[3-9]\\d{9}$", message = "必须是 11 位手机号")
    private String phone;

    @Min(value = 0, message = "只能是 0 或 1")
    @Max(value = 1, message = "只能是 0 或 1")
    private Integer status;
}
