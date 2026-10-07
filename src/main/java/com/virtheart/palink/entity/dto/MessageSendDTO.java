package com.virtheart.palink.entity.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * 发消息的入参。发送方身份由会话决定，不接受入参。
 *
 * <p>{@code content} 的形态按 type 分：TEXT 就是正文本身；其余类型一律是 JSON 对象字符串
 * （IMAGE = {@code {"url":..,"text":..}}，FILE = {@code {"url":..,"name":..,"size":..}}，
 * ORDER = 卡片自己的字段）。这样加新类型只加一个渲染分支，不用给消息表加列。
 * 没有 VIDEO：Agent 不产出视频，收一种渲染不了的类型不如不收。
 */
@Data
@Schema(description = "发送消息入参")
public class MessageSendDTO {

    @Pattern(regexp = "^(TEXT|IMAGE|FILE|ORDER)$", message = "类型只能是 TEXT、IMAGE、FILE 或 ORDER")
    @Schema(description = "内容类型，缺省按 TEXT", defaultValue = "TEXT", allowableValues = {"TEXT", "IMAGE", "FILE", "ORDER"})
    private String type;

    @NotBlank(message = "消息内容不能为空")
    @Size(max = 20000, message = "单条消息不能超过 20000 字")
    @Schema(description = "TEXT 是正文；其它类型是 JSON 对象字符串", requiredMode = Schema.RequiredMode.REQUIRED)
    private String content;
}
