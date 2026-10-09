package com.virtheart.palink.service.impl;

import cn.dev33.satoken.stp.StpUtil;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.github.yulichang.base.MPJBaseServiceImpl;
import com.github.yulichang.wrapper.MPJLambdaWrapper;
import com.virtheart.palink.core.exception.BizException;
import com.virtheart.palink.core.file.ObjectKeys;
import com.virtheart.palink.core.file.AvatarView;
import com.virtheart.palink.core.file.DefaultAvatar;
import com.virtheart.palink.core.security.BuiltInRole;
import com.virtheart.palink.core.security.RoleCache;
import com.virtheart.palink.entity.dto.LoginDTO;
import com.virtheart.palink.entity.dto.ProfileUpdateDTO;
import com.virtheart.palink.entity.dto.RegisterDTO;
import com.virtheart.palink.entity.dto.UserUpdateDTO;
import com.virtheart.palink.entity.vo.LoginVO;
import com.virtheart.palink.entity.vo.UserVO;
import com.virtheart.palink.entity.Role;
import com.virtheart.palink.entity.User;
import com.virtheart.palink.entity.UserRole;
import com.virtheart.palink.mapper.UserMapper;
import com.virtheart.palink.mapper.UserRoleMapper;
import com.virtheart.palink.service.BuiltinAvatarService;
import com.virtheart.palink.service.RoleService;
import com.virtheart.palink.service.UserService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;

/**
 * {@link UserService} 的 MyBatis-Plus 实现。
 *
 * <p>{@link MPJBaseServiceImpl} 的泛型 {@code <UserMapper, User>} 让父类直接以 UserMapper 作为 baseMapper，
 * 用户单表读写不必再注入 Mapper 字段；{@code @TableLogic} 使这些查询自动带 deleted = 0。
 * 角色目录读的是 cue_role，归 {@link RoleService}；这里只管"某人和某角色的关系"，
 * 全局写 cue_user_role 的入口就是本类的 grantRole 与 revokeRole。
 */
@Service
@RequiredArgsConstructor
public class UserServiceImpl extends MPJBaseServiceImpl<UserMapper, User> implements UserService {

    /** 角色启用状态；禁用的角色不能通过 {@code @SaCheckRole} */
    private static final int ROLE_ENABLED = 1;

    /**
     * 密码散列。Sa-Token 的 {@code cn.dev33.satoken.secure.BCrypt} 整类已弃用且官方未提供替代
     * （SaSecureUtil 只剩 md5/sha/aes），改用 spring-security-crypto 的实现；
     * 两者同为 jBCrypt 血统，散列格式一致（{@code $2a$10$...}），60 字符落在 varchar(100) 里。
     */
    private static final BCryptPasswordEncoder PASSWORD_ENCODER = new BCryptPasswordEncoder();

    private final RoleService roleService;

    private final UserRoleMapper userRoleMapper;

    private final RoleCache roleCache;

    /** 头像 key → 可显示地址；对外形状只有 {@link UserVO} 这一个出口会用到它。 */
    private final AvatarView avatarView;

    private final DefaultAvatar defaultAvatar;

    /** 系统内置头像登记表：建号时允许直接引用内置段（{@code /init} 不给管理员传头像就走这条路）。 */
    private final BuiltinAvatarService builtinAvatarService;

    /**
     * 建号与授角色写两张表，必须在同一事务里：中途失败会留下一个没有任何角色的账号，
     * 它登得进来却什么都做不了，而且注册接口会告诉调用方"已被占用"，没法重试。
     */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public User register(RegisterDTO dto) {
        if (getByUsername(dto.getUsername()) != null) {
            throw new BizException("登录名已被占用");
        }
        // 没给头像就交给 DefaultAvatar 生成一张：对象键里有 userId，而它要 INSERT 回来才知道，
        // 所以先落一行空头像（空串满足 NOT NULL），生成成功再补一次 UPDATE。
        boolean generateAvatar = !StringUtils.hasText(dto.getAvatar());
        User user = new User();
        user.setUsername(dto.getUsername());
        user.setPassword(PASSWORD_ENCODER.encode(dto.getPassword()));
        user.setAvatar(generateAvatar ? "" : ObjectKeys.requireUploadedOrBuiltin(dto.getAvatar(),
                builtinAvatarService::registered));
        user.setNickname(blankToNull(dto.getNickname()));
        user.setEmail(blankToNull(dto.getEmail()));
        user.setPhone(blankToNull(dto.getPhone()));
        save(user);

        grantBuiltInRole(user.getId());
        if (generateAvatar) {
            // 放在授角色之后：默认头像只是张展示图，不该把账号本身可用的那步排在它后面。
            // 拉图最多多等 3s（DefaultAvatar 的超时天花板），拿不到就留空串，注册照样成功。
            String generated = defaultAvatar.generate(user.getId(), user.getUsername());
            if (!generated.isEmpty()) {
                User avatar = new User();
                avatar.setId(user.getId());
                avatar.setAvatar(generated);
                updateById(avatar);
                user.setAvatar(generated);
            }
        }
        return user;
    }

    @Override
    public LoginVO login(LoginDTO dto) {
        User user = getByUsername(dto.getUsername());
        // "用户不存在"和"密码错误"合并成同一句提示，否则这个接口就是用户枚举器
        if (user == null || !PASSWORD_ENCODER.matches(dto.getPassword(), user.getPassword())) {
            throw new BizException(HttpStatus.UNAUTHORIZED.value(), "登录名或密码错误");
        }
        if (user.getStatus() == null || user.getStatus() == 0) {
            throw new BizException(HttpStatus.FORBIDDEN.value(), "账号已被禁用");
        }
        StpUtil.login(user.getId());

        User touch = new User();
        touch.setId(user.getId());
        touch.setLastLoginTime(LocalDateTime.now());
        updateById(touch);

        return new LoginVO(StpUtil.getTokenValue(), UserVO.of(user, avatarView));
    }

    @Override
    public User getByUsername(String username) {
        return getOne(Wrappers.<User>lambdaQuery().eq(User::getUsername, username));
    }

    @Override
    public User getRequired(Long id) {
        User user = getById(id);
        if (user == null) {
            throw BizException.notFound("用户不存在");
        }
        return user;
    }

    @Override
    public IPage<UserVO> page(String username, Integer status, long current, long size) {
        // convert 只换 records，total/current/size 原样留着——端上是按这三个字段铺分页状态的
        return page(new Page<>(current, size), Wrappers.<User>lambdaQuery()
                .like(StringUtils.hasText(username), User::getUsername, username)
                .eq(status != null, User::getStatus, status)
                .orderByDesc(User::getCreateTime))
                .convert(user -> UserVO.of(user, avatarView));
    }

    @Override
    public void updateInfo(Long id, Long operatorId, UserUpdateDTO dto) {
        getRequired(id);

        User update = new User();
        update.setId(id);
        update.setNickname(blankToNull(dto.getNickname()));
        // 头像列是 NOT NULL：给了才改，没给保持原值，绝不能写 null。
        // 命名空间认的是操作者（operatorId）而不是被改的那一行：/file/upload 只按调用者分目录，
        // 管理员替别人改头像时用的是自己上传得到的 key（与 AgentServiceImpl.updateInfo 同一口径）。
        if (StringUtils.hasText(dto.getAvatar())) {
            update.setAvatar(ObjectKeys.requireOwned(dto.getAvatar(), operatorId));
        }
        update.setEmail(blankToNull(dto.getEmail()));
        update.setPhone(blankToNull(dto.getPhone()));
        update.setStatus(dto.getStatus());

        // MyBatis-Plus 按 NOT_NULL 拼 SET 子句：全部为 null 时语句会没有 SET 部分，直接空转返回
        if (Objects.isNull(update.getNickname()) && Objects.isNull(update.getAvatar())
                && Objects.isNull(update.getEmail()) && Objects.isNull(update.getPhone())
                && Objects.isNull(update.getStatus())) {
            return;
        }
        updateById(update);
    }

    @Override
    public User updateProfile(Long userId, ProfileUpdateDTO dto) {
        // 先确认行还在：用户被逻辑删除时那条 UPDATE 带着 deleted=0 条件，只会空跑一次，
        // 404 要等末尾那次回读才给出——这里先问一句，省下一次必败的写（口径同 updateInfo）。
        getRequired(userId);
        User update = new User();
        update.setId(userId);
        update.setAvatar(ObjectKeys.requireOwned(dto.getAvatar(), userId));
        updateById(update);
        return getRequired(userId);
    }

    /**
     * 主表是 cue_role，被关联的 cue_user_role 用 {@code ur.role_id = t.id} 内连——
     * 一个用户有哪些角色是鉴权路径上最高频的查询，走两次单表再在内存里取交集没有意义。
     *
     * <p>{@code status = 1} 必须自己写：{@code @TableLogic} 只管 deleted，不管禁用。
     */
    @Override
    public List<String> listEnabledRoleCodes(Long userId) {
        List<Role> roles = roleService.selectJoinList(Role.class, new MPJLambdaWrapper<Role>()
                .select(Role::getCode)
                .innerJoin(UserRole.class, UserRole::getRoleId, Role::getId)
                .eq(UserRole::getUserId, userId)
                .eq(Role::getStatus, ROLE_ENABLED));
        return roles.stream().map(Role::getCode).toList();
    }

    @Override
    public void grantRole(Long userId, Long roleId) {
        getRequired(userId);
        if (roleService.getById(roleId) == null) {
            throw BizException.notFound("角色不存在");
        }
        insertRelation(userId, roleId);
        roleCache.evict(userId);
    }

    @Override
    public void revokeRole(Long userId, Long roleId) {
        userRoleMapper.delete(Wrappers.<UserRole>lambdaQuery()
                .eq(UserRole::getUserId, userId)
                .eq(UserRole::getRoleId, roleId));
        roleCache.evict(userId);
    }

    /**
     * 注册即成为普通用户。user 角色行还不存在（系统没跑过 {@code /init}）时不阻断注册——
     * 那时没有任何角色可授，初始化后由管理员补。
     */
    private void grantBuiltInRole(Long userId) {
        Role userRole = roleService.getByCode(BuiltInRole.USER_CODE);
        if (userRole != null) {
            insertRelation(userId, userRole.getId());
        }
    }

    /**
     * 重复授予直接跳过，让 uk_user_role 只用来兜并发窗口，而不是把用户顶到一个 409 上。
     */
    private void insertRelation(Long userId, Long roleId) {
        boolean granted = userRoleMapper.exists(Wrappers.<UserRole>lambdaQuery()
                .eq(UserRole::getUserId, userId)
                .eq(UserRole::getRoleId, roleId));
        if (granted) {
            return;
        }
        UserRole relation = new UserRole();
        relation.setUserId(userId);
        relation.setRoleId(roleId);
        userRoleMapper.insert(relation);
    }

    /**
     * 空串归一成 null。email、phone 上有唯一索引，而 {@code @Email}/{@code @Pattern} 都放行空串，
     * 若真把 "" 写进去，第二个提交空邮箱的用户就会撞 uk_email。
     */
    private String blankToNull(String value) {
        return StringUtils.hasText(value) ? value : null;
    }
}
