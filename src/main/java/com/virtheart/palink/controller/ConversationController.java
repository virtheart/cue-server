package com.virtheart.palink.controller;

import cn.dev33.satoken.annotation.SaCheckLogin;
import cn.dev33.satoken.stp.StpUtil;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.virtheart.palink.core.exception.BizException;
import com.virtheart.palink.core.web.PageLimit;
import com.virtheart.palink.core.web.Result;
import com.virtheart.palink.entity.dto.ConversationOpenDTO;
import com.virtheart.palink.entity.dto.ConversationReadDTO;
import com.virtheart.palink.entity.dto.MessageSendDTO;
import com.virtheart.palink.entity.vo.ConversationVO;
import com.virtheart.palink.entity.vo.MessageVO;
import com.virtheart.palink.service.ConversationService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 一对一会话与消息。
 *
 * <p>userId 一律从会话里取，与 {@code /agent} 同一套做法：身份一旦能从入参来，
 * 就成了"改个数字就能看别人聊天记录"。
 *
 * <p>没有删除会话的接口：本期产品没要求，而消息一旦能删，游标与未读数就要重算，那是另一件事。
 * 也没有流式接口：那是运行时的 Agent 往会话里写消息，不由本控制器承担。
 */
@RestController
@SaCheckLogin
@RequestMapping("/conversation")
@RequiredArgsConstructor
@Tag(name = "会话", description = "当前用户与单个 Agent 的一对一会话")
public class ConversationController {

    /** 一次补齐最多带回这么多条，与后端单页上限一致。 */
    private static final int MAX_MESSAGE_BATCH = 100;

    private final ConversationService conversationService;

    /**
     * 分页查本人会话，按最近一条消息时间倒序。
     */
    @GetMapping("/page")
    @Operation(summary = "分页查询会话", description = "只返回当前用户的；含未读数与摘要")
    public Result<IPage<ConversationVO>> page(
        @Parameter(description = "页码，从 1 开始") @RequestParam(defaultValue = "1") long current,
        @Parameter(description = "每页条数，最大 100") @RequestParam(defaultValue = "20") long size) {
        PageLimit.check(size);
        Page<ConversationVO> page = conversationService.page(StpUtil.getLoginIdAsLong(), current, size);
        return Result.ok(page);
    }

    /**
     * 打开与某个 Agent 的单聊；已存在就返回既有会话。
     */
    @PostMapping
    @Operation(summary = "打开单聊", description = "幂等：同一用户与同一 Agent 只有一条会话")
    public Result<ConversationVO> open(@Valid @RequestBody ConversationOpenDTO dto) {
        return Result.ok(conversationService.open(StpUtil.getLoginIdAsLong(), dto.getAgentId()));
    }

    /**
     * 查会话详情；不存在或不属于当前用户一律 404。
     */
    @GetMapping("/{id}")
    @Operation(summary = "查询会话详情")
    public Result<ConversationVO> get(@PathVariable String id) {
        return Result.ok(conversationService.get(StpUtil.getLoginIdAsLong(), id));
    }

    /**
     * 取消息：默认给最近一页；sinceSeq 向后补齐，beforeSeq 向前翻历史。返回一律 seq 升序。
     */
    @GetMapping("/{id}/messages")
    @Operation(summary = "拉取消息", description = "不给游标=最近一页；sinceSeq=补齐；beforeSeq=向前翻")
    public Result<List<MessageVO>> messages(@PathVariable String id,
                                            @Parameter(description = "已收到的最大序号，大于 0 时只返回更新的") @RequestParam(defaultValue = "0") long sinceSeq,
                                            @Parameter(description = "向前翻的锚点序号，与 sinceSeq 互斥") @RequestParam(required = false) Long beforeSeq,
                                            @Parameter(description = "本次最多返回条数，最大 100") @RequestParam(defaultValue = "50") int limit) {
        if (limit < 1 || limit > MAX_MESSAGE_BATCH) {
            throw new BizException(HttpStatus.BAD_REQUEST.value(), "一次最多取 " + MAX_MESSAGE_BATCH + " 条");
        }
        return Result.ok(conversationService.messages(StpUtil.getLoginIdAsLong(), id, sinceSeq, beforeSeq, limit));
    }

    /**
     * 用户发一条消息，返回落库后的那条（含分配到的 seq）。
     */
    @PostMapping("/{id}/messages")
    @Operation(summary = "发送消息", description = "发送方记为 USER，序号由会话内的原子计数分配")
    public Result<MessageVO> send(@PathVariable String id, @Valid @RequestBody MessageSendDTO dto) {
        return Result.ok(conversationService.appendUserMessage(StpUtil.getLoginIdAsLong(), id, dto.getType(),
            dto.getContent()));
    }

    /**
     * 推进已读游标；只前进不后退。
     */
    @PutMapping("/{id}/read")
    @Operation(summary = "标记已读", description = "游标用 $max 更新，回退无效")
    public Result<Void> markRead(@PathVariable String id, @Valid @RequestBody ConversationReadDTO dto) {
        conversationService.markRead(StpUtil.getLoginIdAsLong(), id, dto.getSeq());
        return Result.ok();
    }
}
