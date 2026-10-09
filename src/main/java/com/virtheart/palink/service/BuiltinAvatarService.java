package com.virtheart.palink.service;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.github.yulichang.base.MPJBaseService;
import com.virtheart.palink.entity.BuiltinAvatar;
import com.virtheart.palink.entity.vo.BuiltinAvatarVO;

/**
 * 系统内置 Agent 默认头像：jar 里的成品图 → 桶里的对象 → 可选列表。
 */
public interface BuiltinAvatarService extends MPJBaseService<BuiltinAvatar> {

    /**
     * 把 jar 内 {@code agents/} 下的成品图上传进桶并登记成行，重复执行不产生新对象。
     *
     * <p>幂等靠两件事：对象 key 由文件名定死（{@code system/avatars/{name}.png}，覆盖写），
     * 表上 {@code uk_avatar_key} 唯一键挡住重复登记。
     *
     * @return 本次登记或刷新的行数
     */
    int install();

    /**
     * 这个 key 是不是一个<b>启用的</b>内置头像，供写入校验用（用户不能自己拼 {@code system/} 前缀）。
     *
     * @param key 待引用的对象 key
     * @return 表里存在且 enabled=1 时为 true
     */
    boolean registered(String key);

    /**
     * 分页查询启用的内置头像，按 {@code sort} 升序。
     *
     * @param current 页码，从 1 开始
     * @param size    每页条数
     * @return 每条带对象 key 与一条现签的、会过期的地址
     */
    IPage<BuiltinAvatarVO> page(long current, long size);
}
