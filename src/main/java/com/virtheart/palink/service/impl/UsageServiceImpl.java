package com.virtheart.palink.service.impl;

import com.virtheart.palink.core.exception.BizException;
import com.virtheart.palink.core.file.AvatarView;
import com.virtheart.palink.entity.vo.UsageAgentVO;
import com.virtheart.palink.entity.vo.UsageTokensVO;
import com.virtheart.palink.mapper.UsageMapper;
import com.virtheart.palink.service.UsageService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

/**
 * {@link UsageService} 实现。
 *
 * <p>两条聚合各一条 SQL（{@link UsageMapper}），这里只做三件事：
 * 把 range 翻成起点时刻、把聚合行搬进 VO、把头像 key 用 {@link AvatarView} 展成 URL——
 * 与 {@code ConversationVO} / {@code AgentVO} 是同一个展开口，不在这里立第二套 URL 规则。
 *
 * <p>时间口径：起点用 {@code LocalDate.now()} 的当地零点。JVM 默认时区由
 * {@code TimeZoneInitializer} 统一成 {@code palink.time-zone}，JDBC 连接池每条连接
 * 也把会话时区设成同一个区（{@code spring.datasource.hikari.connection-init-sql}），
 * 所以"当地零点"与库里 {@code create_time} 的墙上时间是同一个口径，直接比即可。
 *
 * <p>range 只认契约那三个字面量（小写），不认大小写混写也不给默认值：
 * 端点少传 range 是客户端的 bug，静默按 {@code today} 处理只会让那个 bug 更难发现。
 */
@Service
@RequiredArgsConstructor
public class UsageServiceImpl implements UsageService {

    /** cue_agent 里查无此行时的占位名；对端只能显示这个名字，不能编一个。 */
    static final String NAME_MISSING = "—";

    private static final String RANGE_UNSUPPORTED = "range 只支持 today/7d/all";

    private final UsageMapper usageMapper;

    /** 列表项里的头像与对话列表同一条展开规则（库里存 key，出口展 URL）。 */
    private final AvatarView avatarView;

    @Override
    public UsageTokensVO tokens(Long userId, String range) {
        LocalDateTime from = fromOf(range, LocalDate.now());
        UsageMapper.TotalsRow totals = usageMapper.sumTotals(userId, from);
        UsageTokensVO vo = new UsageTokensVO();
        vo.setTotal(totals.total());
        vo.setInput(totals.input());
        vo.setOutput(totals.output());
        vo.setCached(totals.cached());
        vo.setCalls(totals.calls());
        List<UsageMapper.AgentRow> rows = usageMapper.sumByAgent(userId, from);
        vo.setAgents(rows.stream().map(this::toAgentVO).toList());
        return vo;
    }

    /**
     * range → 起点时刻的纯函数（不碰时钟之外的世界，测试拿固定日期直接钉）。
     *
     * <p>{@code today} = 当天零点；{@code 7d} = 今天减 6 天的零点——是"整段窗口的第一个零点"，
     * 不是"此刻减 7×24 小时"那种滑窗（后者在一天里的多数时刻会漏掉第 7 天早段的账）。
     * {@code all} 返回 null，SQL 侧连条件都不出现。
     *
     * @param range {@code today} / {@code 7d} / {@code all}
     * @param today 调用方的"今天"（当地日期），注入进来是为了让边界可测
     * @return 起点（含），{@code all} 为 null
     * @throws BizException range 不是那三个字面量之一（含 null）
     */
    static LocalDateTime fromOf(String range, LocalDate today) {
        if (range == null) {
            throw new BizException(RANGE_UNSUPPORTED);
        }
        return switch (range) {
            case "today" -> today.atStartOfDay();
            case "7d" -> today.minusDays(6).atStartOfDay();
            case "all" -> null;
            default -> throw new BizException(RANGE_UNSUPPORTED);
        };
    }

    private UsageAgentVO toAgentVO(UsageMapper.AgentRow row) {
        UsageAgentVO vo = new UsageAgentVO();
        vo.setAgentId(row.agentId());
        vo.setName(row.name() == null ? NAME_MISSING : row.name());
        // 缺行与空头像在这里合流：avatarView 对 null/空串都回 null，端上画占位
        vo.setAvatar(avatarView.url(row.avatar()));
        vo.setAvatarKey(avatarView.key(row.avatar()));
        vo.setTotal(row.total());
        vo.setInput(row.input());
        vo.setOutput(row.output());
        vo.setCalls(row.calls());
        return vo;
    }
}
