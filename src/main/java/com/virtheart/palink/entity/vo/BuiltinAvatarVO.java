package com.virtheart.palink.entity.vo;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 一条系统内置的 Agent 默认头像。
 *
 * @param id  内置头像 ID
 * @param name 标识，来自内置文件名，如 coder
 * @param key 对象 key，端上拿它当图片缓存键
 * @param url 现签的地址，会过期，别存
 */
@Schema(description = "系统内置默认头像")
public record BuiltinAvatarVO(
        @Schema(description = "内置头像 ID") Long id,
        @Schema(description = "标识，如 coder/planner") String name,
        @Schema(description = "对象 key") String key,
        @Schema(description = "现签地址，会过期") String url) {
}
