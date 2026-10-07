package com.virtheart.palink.service;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.github.yulichang.base.MPJBaseService;
import com.virtheart.palink.entity.Role;
import com.virtheart.palink.entity.dto.RoleCreateDTO;
import com.virtheart.palink.entity.dto.RoleUpdateDTO;
import com.virtheart.palink.entity.vo.RoleVO;
import com.virtheart.palink.entity.vo.UserBriefVO;

/**
 * 角色目录本身的服务：标识唯一、内置角色保护、成员数聚合、禁用/删除的即时生效。
 *
 * <p>它和被删掉的那批薄 Service 的区别在于这里每一条都有要拦的事：翻页要一条 join 才能带上成员数，
 * 新建要挡内置标识，改名要禁止动 code，删除要先确认没人持有。授予与撤销关系不在这里——
 * 那是"某人多了个角色"的动作，归 {@link UserService#grantRole} 与 {@link UserService#revokeRole}，
 * 全局只留一个能写 cue_user_role 的入口。
 */
public interface RoleService extends MPJBaseService<Role> {

    /**
     * 角色分页，按 id 升序（内置角色在最前），每行带"当前被授予的用户数"。
     *
     * @param code   角色标识模糊匹配，空则不过滤
     * @param status 状态精确匹配（1 启用 / 0 禁用），null 则不过滤
     * @return records 是 {@link RoleVO}；没有成员的角色 userCount 为 0 而不是缺席
     */
    IPage<RoleVO> page(String code, Integer status, long current, long size);

    /**
     * 按 id 查角色，查不到或已逻辑删除直接抛 404。
     */
    Role getRequired(Long id);

    /**
     * 按角色标识查角色。uk_code 全表唯一，所以最多一行。
     *
     * @param code 角色标识，如 admin、user
     * @return 命中的角色；不存在或已逻辑删除时返回 null
     */
    Role getByCode(String code);

    /**
     * 统计被授予该角色的用户数，用于"内置角色/仍有成员的角色不可删"这类判断和列表提示。
     */
    long countMembers(Long roleId);

    /**
     * 新建角色：内置标识（admin、user）由系统维护，不接受手工重复创建。
     *
     * @return 落库后的角色（含自增 id，status 走数据库默认值 1）
     */
    Role create(RoleCreateDTO dto);

    /**
     * 更新角色名称、备注与状态；dto 中为 null 的字段保持原值，code 不可改。
     *
     * <p>状态变化会清掉该角色下所有用户的角色缓存，禁用或启用都立刻生效。
     */
    void updateInfo(Long id, RoleUpdateDTO dto);

    /**
     * 逻辑删除角色。内置角色不可删除；仍有成员时拒绝并报出人数，避免把人的角色静默抽走。
     */
    void remove(Long id);

    /**
     * 查某个角色下的成员，按用户 id 倒序。
     *
     * @param roleId 角色 id
     * @return 只含 id、登录名、昵称的轻量列表
     */
    IPage<UserBriefVO> pageMembers(Long roleId, long current, long size);
}
