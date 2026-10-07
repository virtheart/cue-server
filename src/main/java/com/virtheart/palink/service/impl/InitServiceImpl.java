package com.virtheart.palink.service.impl;

import com.virtheart.palink.core.exception.BizException;
import com.virtheart.palink.core.security.BuiltInRole;
import com.virtheart.palink.entity.Role;
import com.virtheart.palink.entity.User;
import com.virtheart.palink.entity.dto.RegisterDTO;
import com.virtheart.palink.service.InitService;
import com.virtheart.palink.service.RoleService;
import com.virtheart.palink.service.UserService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * {@link InitService} 实现：先补齐内置角色，再建管理员账号并绑定 admin。
 *
 * <p>建表 SQL 只负责结构，角色数据由这里种——初始化这件事只有一处入口，不会出现"跑了 SQL 忘了点初始化"
 * 或两处各维护一份角色清单。
 */
@Service
@RequiredArgsConstructor
public class InitServiceImpl implements InitService {

    private final UserService userService;

    private final RoleService roleService;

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

        // register 会先授 user 角色：管理员同样是 PA联界 任务与资料库的归属主体，两个角色并存
        User user = userService.register(dto);
        userService.grantRole(user.getId(), admin.getId());
        return user;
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
