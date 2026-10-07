package com.virtheart.palink.entity.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * 自助改头像的入参：只有头像一项。
 *
 * <p>不放 nickname/email/phone/status——那些是管理员面 {@link UserUpdateDTO} 的字段，
 * 挂到自助接口上等于让用户自己填 status。
 */
@Data
public class ProfileUpdateDTO {

    /** {@code POST /file/upload} 返回的对象 key，必须落在自己的命名空间下。 */
    @NotBlank(message = "头像不能为空")
    @Size(max = 255, message = "长度不能超过 255")
    private String avatar;
}
