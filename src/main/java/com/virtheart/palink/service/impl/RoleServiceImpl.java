package com.virtheart.palink.service.impl;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.github.yulichang.base.MPJBaseServiceImpl;
import com.github.yulichang.wrapper.MPJLambdaWrapper;
import com.virtheart.palink.core.exception.BizException;
import com.virtheart.palink.core.security.BuiltInRole;
import com.virtheart.palink.core.security.RoleCache;
import com.virtheart.palink.entity.Role;
import com.virtheart.palink.entity.User;
import com.virtheart.palink.entity.UserRole;
import com.virtheart.palink.entity.dto.RoleCreateDTO;
import com.virtheart.palink.entity.dto.RoleUpdateDTO;
import com.virtheart.palink.entity.vo.RoleVO;
import com.virtheart.palink.entity.vo.UserBriefVO;
import com.virtheart.palink.mapper.RoleMapper;
import com.virtheart.palink.mapper.UserMapper;
import com.virtheart.palink.mapper.UserRoleMapper;
import com.virtheart.palink.service.RoleService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.List;
import java.util.Objects;

/**
 * {@link RoleService} 实现。
 *
 * <p>泛型 {@code <RoleMapper, Role>} 让父类以 RoleMapper 作为 baseMapper，cue_role 的单表读写不必再注入字段；
 * 需要跨表的（成员数、成员列表）才用 mybatis-plus-join。
 */
@Service
@RequiredArgsConstructor
public class RoleServiceImpl extends MPJBaseServiceImpl<RoleMapper, Role> implements RoleService {

    private final UserMapper userMapper;

    private final UserRoleMapper userRoleMapper;

    private final RoleCache roleCache;

    /**
     * 一条 SQL 出结果：cue_role 左连 cue_user_role 后按角色分组 COUNT，
     * 左连是必须的——用内连的话一个新建的、暂时没人持有的角色就不会出现在列表里，
     * 而"建了角色却看不到"正是管理员最先会报的问题。
     *
     * <p>主表的 deleted = 0 由 mybatis-plus-join 自动带上（cue_user_role 没有逻辑删除位，副表不产生条件）。
     */
    @Override
    public IPage<RoleVO> page(String code, Integer status, long current, long size) {
        MPJLambdaWrapper<Role> wrapper = new MPJLambdaWrapper<Role>()
                .select(Role::getId, Role::getCode, Role::getName, Role::getRemark, Role::getStatus, Role::getCreateTime)
                .selectCount(UserRole::getId, RoleVO::getUserCount)
                .leftJoin(UserRole.class, UserRole::getRoleId, Role::getId)
                .like(StringUtils.hasText(code), Role::getCode, code)
                .eq(status != null, Role::getStatus, status)
                .groupBy(Role::getId)
                .orderByAsc(Role::getId);
        return baseMapper.selectJoinPage(new Page<>(current, size), RoleVO.class, wrapper);
    }

    @Override
    public Role getRequired(Long id) {
        Role role = getById(id);
        if (role == null) {
            throw BizException.notFound("角色不存在");
        }
        return role;
    }

    @Override
    public Role create(RoleCreateDTO dto) {
        if (BuiltInRole.isBuiltIn(dto.getCode())) {
            throw new BizException(HttpStatus.CONFLICT.value(), "该标识是内置角色，不能重复创建");
        }
        if (getByCode(dto.getCode()) != null) {
            throw new BizException(HttpStatus.CONFLICT.value(), "角色标识已存在");
        }
        Role role = new Role();
        role.setCode(dto.getCode());
        role.setName(dto.getName());
        role.setRemark(blankToNull(dto.getRemark()));
        save(role);
        // status 与两个时间列都是数据库默认值，MP 的 insert 不会回填，直接返回入参对象等于告诉调用方"状态为空"
        return getById(role.getId());
    }

    @Override
    public void updateInfo(Long id, RoleUpdateDTO dto) {
        getRequired(id);

        Role update = new Role();
        update.setId(id);
        update.setName(dto.getName());
        update.setRemark(blankToNull(dto.getRemark()));
        update.setStatus(dto.getStatus());

        // MyBatis-Plus 按 NOT_NULL 拼 SET 子句：全部为 null 时语句会没有 SET 部分，直接空转返回
        if (Objects.isNull(update.getName()) && Objects.isNull(update.getRemark())
                && Objects.isNull(update.getStatus())) {
            return;
        }
        updateById(update);

        // 状态一改就清缓存：否则被禁用的角色在 TTL 内还能过 @SaCheckRole，反过来启用也要等过期才管用
        if (dto.getStatus() != null) {
            evictHolders(id);
        }
    }

    @Override
    public void remove(Long id) {
        Role role = getRequired(id);
        if (BuiltInRole.isBuiltIn(role.getCode())) {
            throw new BizException(HttpStatus.CONFLICT.value(), "内置角色不可删除");
        }
        long members = countMembers(id);
        if (members > 0) {
            throw new BizException(HttpStatus.CONFLICT.value(), "该角色还有 " + members + " 个成员，请先撤销授予");
        }
        removeById(id);
    }

    @Override
    public IPage<UserBriefVO> pageMembers(Long roleId, long current, long size) {
        getRequired(roleId);

        // uk_user_role 保证一人一行，所以内连不会产生重复记录
        MPJLambdaWrapper<User> wrapper = new MPJLambdaWrapper<User>()
                .select(User::getId, User::getUsername, User::getNickname)
                .innerJoin(UserRole.class, UserRole::getUserId, User::getId)
                .eq(UserRole::getRoleId, roleId)
                .orderByDesc(User::getId);
        return userMapper.selectJoinPage(new Page<>(current, size), User.class, wrapper)
                .convert(UserBriefVO::of);
    }

    /**
     * uk_code 全表唯一，所以最多一行；deleted = 0 由 {@code @TableLogic} 自动追加。
     */
    @Override
    public Role getByCode(String code) {
        return getOne(Wrappers.<Role>lambdaQuery().eq(Role::getCode, code));
    }

    @Override
    public long countMembers(Long roleId) {
        return userRoleMapper.selectCount(Wrappers.<UserRole>lambdaQuery().eq(UserRole::getRoleId, roleId));
    }

    private List<Long> listHolderIds(Long roleId) {
        return userRoleMapper.selectList(Wrappers.<UserRole>lambdaQuery().eq(UserRole::getRoleId, roleId))
                .stream()
                .map(UserRole::getUserId)
                .toList();
    }

    private void evictHolders(Long roleId) {
        listHolderIds(roleId).forEach(roleCache::evict);
    }

    /**
     * 空串归一成 null：备注列可空，存 "" 的话界面会显示成一片空白而不是"未填写"。
     */
    private String blankToNull(String value) {
        return StringUtils.hasText(value) ? value : null;
    }
}
