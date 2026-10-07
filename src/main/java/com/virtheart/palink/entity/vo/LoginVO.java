package com.virtheart.palink.entity.vo;

import lombok.AllArgsConstructor;
import lombok.Data;

/**
 * 登录结果：会话 token + 当前用户资料。
 *
 * <p>用户部分给的是 {@link UserVO} 而不是实体：散列不该出现在响应里（以前靠实体上的
 * {@code @JsonIgnore} 挡，现在靠 VO 没有这个字段挡），头像也在这一步展成可显示的地址。
 * token 有效期沿用 application.yaml 的 {@code sa-token.timeout}，不在此重复下发。
 */
@Data
@AllArgsConstructor
public class LoginVO {

    private String token;

    private UserVO user;
}
