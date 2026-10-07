package com.virtheart.palink.service;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.virtheart.palink.entity.vo.ConversationVO;
import com.virtheart.palink.entity.vo.MessageVO;

import java.util.List;

/**
 * 一对一会话：用户与某个 Agent 的单聊，消息落在 MongoDB。
 *
 * <p>每个方法都带 {@code userId}：会话归属是这道门的唯一凭据，少传一个参数就等于允许
 * 猜到 conversationId 的人读别人的聊天记录。服务层不给出默认值。
 *
 * <p>分页载体故意用 MyBatis-Plus 的 {@link Page}：它的 JSON 形状（records/total/current/size/pages）
 * 与 {@code /agent/page} 完全一致，移动端一套解码就能吃两个接口，不必为 Mongo 那侧再造一个分页类。
 */
public interface ConversationService {

    /**
     * 分页查本人会话，按最近一条消息的时间倒序。
     *
     * @param current 页码，从 1 开始
     * @param size    每页条数，最大 100
     * @return 会话列表，含未读数与摘要
     */
    Page<ConversationVO> page(Long userId, long current, long size);

    /**
     * 打开与某个 Agent 的单聊：已存在就返回既有会话，不重复建。
     *
     * @param agentId 必须属于该用户，否则 404
     * @return 会话视图
     */
    ConversationVO open(Long userId, Long agentId);

    /**
     * 查会话详情；不属于当前用户一律 404，不区分"不存在"和"是别人的"。
     *
     * @param conversationId 会话 ID
     * @return 会话视图
     */
    ConversationVO get(Long userId, String conversationId);

    /**
     * 按游标取消息，返回一律 seq 升序。三种取法互斥，优先级如下：
     *
     * <ol>
     *   <li>{@code sinceSeq > 0}：只要比游标新的（断线补齐）。问同一个游标结果相同。</li>
     *   <li>{@code beforeSeq != null}：取比它旧的——历史向前翻。</li>
     *   <li>都不给：取最近这一页。会话很长时客户端不该为了"打开就能看到最近一屏"而从头拉。</li>
     * </ol>
     *
     * @param sinceSeq  客户端已收到的最大 seq，0 表示不按补齐取
     * @param beforeSeq 向前翻的锚点，null 表示不向前翻
     * @param limit     本次最多返回多少条
     * @return 消息列表，seq 升序
     */
    List<MessageVO> messages(Long userId, String conversationId, long sinceSeq, Long beforeSeq, int limit);

    /**
     * 用户发一条消息：取号、写消息、更新会话摘要，三步在同一条 $inc 更新里带上后两步的字段。
     *
     * @param type    TEXT 或 FILE，FILE 的 content 是对象存储直链
     * @param content 正文
     * @return 落库后的消息，含分配到的 seq
     */
    MessageVO appendUserMessage(Long userId, String conversationId, String type, String content);

    /**
     * 推进已读游标。
     *
     * <p>只许前进不许后退：往回写会让已读的消息重新变成未读，客户端任何一次误传都不该造成这种后果。
     *
     * @param seq 客户端已经看到的最大 seq
     */
    void markRead(Long userId, String conversationId, long seq);
}
