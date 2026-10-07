package com.virtheart.palink.entity.vo;

/**
 * 初始化状态。前端据此决定展示"设置管理员"引导页还是登录页。
 *
 * @param initialized admin 角色是否已授予给至少一个账号
 */
public record InitStatusVO(boolean initialized) {
}
