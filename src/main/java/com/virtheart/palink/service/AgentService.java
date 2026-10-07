package com.virtheart.palink.service;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.github.yulichang.base.MPJBaseService;
import com.virtheart.palink.entity.Agent;
import com.virtheart.palink.entity.dto.AgentCreateDTO;
import com.virtheart.palink.entity.dto.AgentUpdateDTO;
import com.virtheart.palink.entity.vo.AgentVO;

/**
 * 智能体实例的服务：归属隔离下的增删改查。
 *
 * <p>这个接口的每一条都带 {@code userId}，不是装饰——多租户的数据隔离要在这一层收口，
 * 靠前端不显示别人的 id 或者控制器藏入口都不算数（同 {@link UserService} 的处理方式）。
 * 越权访问别人的智能体按"不存在"处理，不返回 403，免得给外人一个探测 id 是否被占用的信号。
 */
public interface AgentService extends MPJBaseService<Agent> {

    /**
     * 分页查询当前用户的智能体，按 id 倒序（新建的在最前）。
     *
     * <p>给的是 {@link AgentVO}：这一页直接铺进响应，头像要在服务层展成地址，
     * 归属的 {@code userId} 也不跟着出去。
     *
     * @param userId 归属用户，必填
     * @param name   名称模糊匹配，空则不过滤
     * @param status 状态精确匹配（CREATED/RUNNING/SUSPENDED），空则不过滤
     */
    IPage<AgentVO> page(Long userId, String name, String status, long current, long size);

    /**
     * 按 id 查当前用户的智能体；不存在、已删除、或属于别人，都是 404。
     *
     * @return 实体本体（含 {@code userId}）：更新与删除要拿它判封禁态，给响应的调用方自己换成 {@link AgentVO}
     */
    Agent getRequired(Long id, Long userId);

    /**
     * 在当前用户名下新建智能体。
     *
     * @return 落库后的智能体（含自增 id；status 未传时走数据库默认值 CREATED）
     */
    Agent create(Long userId, AgentCreateDTO dto);

    /**
     * 更新名称、头像、提示词、工具权限与状态；dto 中为 null 的字段保持原值。
     *
     * <p>不存在或不属于该用户报 404；该实例已被封禁报 409。
     */
    void updateInfo(Long id, Long userId, AgentUpdateDTO dto);

    /**
     * 逻辑删除。历史任务与审计日志仍指向这一行，所以不物理删。
     *
     * <p>不存在或不属于该用户报 404；该实例已被封禁报 409——封禁期间不该让被处置的一方抹掉现场。
     */
    void remove(Long id, Long userId);
}
