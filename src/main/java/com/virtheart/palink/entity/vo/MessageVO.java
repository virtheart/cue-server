package com.virtheart.palink.entity.vo;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 会话里的一条消息。
 */
@Data
@Schema(description = "会话消息")
public class MessageVO {

    @Schema(description = "消息 ID")
    private String id;

    @Schema(description = "会话 ID")
    private String conversationId;

    @Schema(description = "会话内单调序号，客户端按它排序与判连续性")
    private Long seq;

    @Schema(description = "发送方类型：USER 用户、AGENT 智能体、SYSTEM 系统")
    private String senderType;

    @Schema(description = "发送方 ID，按 senderType 分别指向 cue_user.id 或 cue_agent.id")
    private Long senderId;

    @Schema(description = "内容类型：TEXT 正文、IMAGE 图文、FILE 文件、ORDER 卡片")
    private String type;

    @Schema(description = "TEXT 是正文本身；IMAGE/FILE 是含 key 的 JSON 对象字符串，出口会补一条会过期的 url；其它类型是 JSON 对象字符串")
    private String content;

    @Schema(description = "状态：STREAMING 生成中、FINAL 已定稿、FAILED 失败")
    private String status;

    @Schema(description = "创建时间")
    private LocalDateTime createTime;

    @Schema(description = "更新时间，流式覆盖同一条时才变")
    private LocalDateTime updateTime;
}
