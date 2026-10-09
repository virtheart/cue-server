package com.virtheart.palink.entity.vo;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 会话列表的一行：移动端点它进对话页，所以头像与名称要一起给出来，
 * 不让客户端再拿 agentId 去查一次型号。
 */
@Data
@Schema(description = "会话")
public class ConversationVO {

    @Schema(description = "会话 ID")
    private String id;

    @Schema(description = "对端 Agent ID")
    private Long agentId;

    @Schema(description = "对端 Agent 名称")
    private String agentName;

    @Schema(description = "对端 Agent 头像地址，现签、会过期")
    private String agentAvatar;

    @Schema(description = "对端 Agent 头像的对象 key，端上拿它当图片缓存键")
    private String agentAvatarKey;

    @Schema(description = "已分配的最大序号，客户端把它当游标存着")
    private Long lastSeq;

    @Schema(description = "未读条数 = lastSeq - 已读游标")
    private Long unread;

    @Schema(description = "最近一条消息的摘要")
    private String lastDigest;

    @Schema(description = "最近一条消息的类型：TEXT、FILE")
    private String lastType;

    @Schema(description = "最近一条消息的时间")
    private LocalDateTime lastMessageAt;
}
