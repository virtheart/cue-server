package com.virtheart.palink.service.impl;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.github.yulichang.base.MPJBaseServiceImpl;
import com.virtheart.palink.core.exception.BizException;
import com.virtheart.palink.core.file.AvatarView;
import com.virtheart.palink.core.file.ObjectKeys;
import com.virtheart.palink.entity.Agent;
import com.virtheart.palink.entity.dto.AgentCreateDTO;
import com.virtheart.palink.entity.dto.AgentUpdateDTO;
import com.virtheart.palink.entity.vo.AgentVO;
import com.virtheart.palink.mapper.AgentMapper;
import com.virtheart.palink.service.AgentService;
import com.virtheart.palink.service.BuiltinAvatarService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/**
 * {@link AgentService} 实现。
 *
 * <p>全部是 cue_agent 单表操作，所以走 MyBatis-Plus 的普通条件构造器，不必动用 join。
 * 归属条件 {@code user_id = ?} 出现在每一条查询与更新里，这是多租户隔离的唯一执行点。
 */
@Service
@RequiredArgsConstructor
public class AgentServiceImpl extends MPJBaseServiceImpl<AgentMapper, Agent> implements AgentService {

    /** 封禁态：平台侧处置动作，用户既不能自我解封，也不能改动或删掉被处置的实例。 */
    private static final String STATUS_BANNED = "BANNED";

    /** 头像 key → 可显示地址，只在换成 {@link AgentVO} 的那一处用到。 */
    private final AvatarView avatarView;

    /** 内置头像登记表：Agent 允许引用 {@code system/avatars/} 下的图，引用前必须在这张表里查得到。 */
    private final BuiltinAvatarService builtinAvatarService;

    @Override
    public IPage<AgentVO> page(Long userId, String name, String status, long current, long size) {
        // convert 只换 records，total/current/size 原样留着：端上按 total 决定要不要再翻下一页
        return page(new Page<>(current, size), Wrappers.<Agent>lambdaQuery()
                .eq(Agent::getUserId, userId)
                .like(StringUtils.hasText(name), Agent::getName, name)
                .eq(StringUtils.hasText(status), Agent::getStatus, status)
                .orderByDesc(Agent::getId))
                .convert(agent -> AgentVO.of(agent, avatarView));
    }

    @Override
    public Agent getRequired(Long id, Long userId) {
        Agent agent = getOne(Wrappers.<Agent>lambdaQuery()
                .eq(Agent::getId, id)
                .eq(Agent::getUserId, userId));
        if (agent == null) {
            // 属于别人与不存在回同一句话：不给出"这个 id 确实有，只是不是你的"这种探测信号
            throw BizException.notFound("智能体不存在");
        }
        return agent;
    }

    @Override
    public Agent create(Long userId, AgentCreateDTO dto) {
        Agent agent = new Agent();
        agent.setUserId(userId);
        agent.setName(dto.getName());
        agent.setAvatar(ObjectKeys.requireOwnedOrBuiltin(dto.getAvatar(), userId, builtinAvatarService::registered));
        agent.setSystemPrompt(dto.getSystemPrompt());
        agent.setToolsAllow(dto.getToolsAllow());
        agent.setToolsDeny(dto.getToolsDeny());
        save(agent);
        // 状态与两个时间戳都是数据库给的，回读一次才拿得到真实值，不靠实体上的 null 去猜
        return getRequired(agent.getId(), userId);
    }

    @Override
    public void updateInfo(Long id, Long userId, AgentUpdateDTO dto) {
        Agent agent = getRequired(id, userId);
        rejectIfBanned(agent, "修改");
        if (StringUtils.hasText(dto.getName())) {
            agent.setName(dto.getName());
        }
        if (StringUtils.hasText(dto.getAvatar())) {
            agent.setAvatar(ObjectKeys.requireOwnedOrBuiltin(dto.getAvatar(), userId,
                    builtinAvatarService::registered));
        }
        if (dto.getSystemPrompt() != null) {
            agent.setSystemPrompt(dto.getSystemPrompt());
        }
        if (dto.getToolsAllow() != null) {
            agent.setToolsAllow(dto.getToolsAllow());
        }
        if (dto.getToolsDeny() != null) {
            agent.setToolsDeny(dto.getToolsDeny());
        }
        if (StringUtils.hasText(dto.getStatus())) {
            agent.setStatus(dto.getStatus());
        }
        updateById(agent);
    }

    @Override
    public void remove(Long id, Long userId) {
        Agent agent = getRequired(id, userId);
        rejectIfBanned(agent, "删除");
        // @TableLogic 生效后这是 UPDATE deleted = 1，历史任务与审计仍指向这一行
        removeById(agent.getId());
    }

    /**
     * 封禁期间禁止改动与删除：被处置的一方不该有机会抹掉现场或自我解封。
     */
    private void rejectIfBanned(Agent agent, String action) {
        if (STATUS_BANNED.equals(agent.getStatus())) {
            throw new BizException(HttpStatus.CONFLICT.value(), "该智能体已被封禁，不能" + action);
        }
    }
}
