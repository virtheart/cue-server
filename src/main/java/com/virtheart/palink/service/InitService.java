package com.virtheart.palink.service;

import com.virtheart.palink.entity.dto.RegisterDTO;
import com.virtheart.palink.entity.User;

/**
 * 系统初始化服务：补齐内置角色，并把第一个管理员账号建出来。
 */
public interface InitService {

    /**
     * 系统是否已经初始化过——即 admin 角色是否已经授予了至少一个账号。
     *
     * @return true 表示管理员已存在，{@link #initAdmin} 会拒绝再建一个
     */
    boolean isInitialized();

    /**
     * 创建管理员账号并绑定 admin 角色。
     *
     * @param dto 管理员的用户名、密码与可选资料
     * @return 新管理员用户
     */
    User initAdmin(RegisterDTO dto);
}
