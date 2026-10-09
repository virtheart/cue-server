package com.virtheart.palink.service.impl;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.virtheart.palink.core.exception.BizException;
import com.virtheart.palink.core.security.BuiltInRole;
import com.virtheart.palink.entity.BuiltinAvatar;
import com.virtheart.palink.entity.Role;
import com.virtheart.palink.entity.User;
import com.virtheart.palink.entity.dto.AgentCreateDTO;
import com.virtheart.palink.entity.dto.RegisterDTO;
import com.virtheart.palink.service.AgentService;
import com.virtheart.palink.service.BuiltinAvatarService;
import com.virtheart.palink.service.InitService;
import com.virtheart.palink.service.RoleService;
import com.virtheart.palink.service.UserService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/**
 * {@link InitService} 实现：补齐内置角色 → 装内置头像 → 建管理员 → 建默认智能体。
 *
 * <p>建表 SQL 只负责结构，角色与内置资源由这里种——初始化这件事只有一处入口，不会出现"跑了 SQL 忘了点初始化"
 * 或两处各维护一份清单。
 */
@Service
@RequiredArgsConstructor
public class InitServiceImpl implements InitService {

    /** 默认智能体的名字：测试期那 16 个由脚本造出来的实例已整体收掉，初始化只留这一条。 */
    private static final String DEFAULT_AGENT_NAME = "通用助手";

    private final UserService userService;

    private final RoleService roleService;

    private final BuiltinAvatarService builtinAvatarService;

    private final AgentService agentService;

    /**
     * 以"admin 角色是否已授给某人"为判据。角色行还不存在时同样算未初始化——
     * 现在这不意味着要先去跑 SQL，{@link #initAdmin} 会自己把角色补出来。
     */
    @Override
    public boolean isInitialized() {
        Role admin = roleService.getByCode(BuiltInRole.ADMIN_CODE);
        return admin != null && roleService.countMembers(admin.getId()) > 0;
    }

    /**
     * 一次性开关：只要 admin 角色已经授给了任何人就拒绝。
     *
     * <p>这个接口无需登录即可访问，所以靠"已初始化"来关闭它；
     * 判断与写入之间存在极小的并发窗口，按单实例部署处理，上线多实例前要把这个开关换成配置项。
     */
    @Override
    public User initAdmin(RegisterDTO dto) {
        ensureBuiltInRoles();

        Role admin = requireByCode(BuiltInRole.ADMIN_CODE);
        if (roleService.countMembers(admin.getId()) > 0) {
            throw new BizException(HttpStatus.CONFLICT.value(), "系统已初始化，管理员账号已存在");
        }

        // 内置头像排在前面：这一步会真去碰对象存储，没配密钥时会失败；而"授过 admin 就再也不让初始化"
        // 是个不可逆的开关。把不可逆的一步放最后，存储抖动就不会把系统卡在
        // "已经初始化、但一个智能体都没有、又再也调不动 /init" 的中间态。
        builtinAvatarService.install();
        BuiltinAvatar first = firstBuiltinAvatar();

        // 没传头像就落到系统内置那张上：管理员是平台自己的第一个账号，为该它去第三方生成一幅像素画
        // 不值得——Cravatar 那条路只留给普通注册。
        if (!StringUtils.hasText(dto.getAvatar())) {
            dto.setAvatar(first.getAvatarKey());
        }

        // register 会先授 user 角色：管理员同样是 PA联界 任务与资料库的归属主体，两个角色并存
        User user = userService.register(dto);
        userService.grantRole(user.getId(), admin.getId());
        createDefaultAgent(user.getId(), first);
        return user;
    }

    /**
     * 内置清单里 sort 最小的那张。装完必然有行，取不到说明 install 没真的写进去。
     *
     * @return 内置头像行
     */
    private BuiltinAvatar firstBuiltinAvatar() {
        BuiltinAvatar first = builtinAvatarService.getOne(Wrappers.<BuiltinAvatar>lambdaQuery()
                .eq(BuiltinAvatar::getEnabled, 1)
                .orderByAsc(BuiltinAvatar::getSort)
                .last("limit 1"));
        if (first == null) {
            throw new BizException(HttpStatus.INTERNAL_SERVER_ERROR.value(), "内置头像没登记成功，初始化无法继续");
        }
        return first;
    }

    /**
     * 给管理员建那一个默认智能体，头像用内置清单的第一张。
     *
     * @param userId 管理员的 id，默认智能体的归属
     * @param first  内置清单第一张
     */
    private void createDefaultAgent(Long userId, BuiltinAvatar first) {
        AgentCreateDTO dto = new AgentCreateDTO();
        dto.setName(DEFAULT_AGENT_NAME);
        dto.setAvatar(first.getAvatarKey());
        agentService.create(userId, dto);
    }

    /**
     * 缺哪个补哪个，已存在的不动，所以可以重复调用。
     */
    private void ensureBuiltInRoles() {
        for (BuiltInRole builtIn : BuiltInRole.values()) {
            saveIfAbsent(builtIn);
        }
    }

    private void saveIfAbsent(BuiltInRole builtIn) {
        if (roleService.getByCode(builtIn.getCode()) != null) {
            return;
        }
        Role role = new Role();
        role.setCode(builtIn.getCode());
        role.setName(builtIn.getName());
        role.setRemark(builtIn.getRemark());
        roleService.save(role);
    }

    private Role requireByCode(String code) {
        Role role = roleService.getByCode(code);
        if (role == null) {
            throw BizException.notFound("角色未初始化：" + code);
        }
        return role;
    }
}
