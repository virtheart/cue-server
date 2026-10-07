package com.virtheart.palink.service;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.github.yulichang.base.MPJBaseService;
import com.virtheart.palink.entity.dto.LoginDTO;
import com.virtheart.palink.entity.dto.ProfileUpdateDTO;
import com.virtheart.palink.entity.vo.LoginVO;
import com.virtheart.palink.entity.vo.UserVO;
import com.virtheart.palink.entity.dto.RegisterDTO;
import com.virtheart.palink.entity.dto.UserUpdateDTO;
import com.virtheart.palink.entity.User;

import java.util.List;

/**
 * 用户业务服务：注册登录、密码加密存储、数据隔离归属，以及用户的角色授予。
 *
 * <p>继承 {@link MPJBaseService} 后已自带 save / getById / list / removeById 等单表能力
 * 与联表查询入口，这里只声明通用方法覆盖不到的入口。角色关系不再单设 Service，
 * 读写都收在这里，避免出现第二个能改授权关系的口子。
 */
public interface UserService extends MPJBaseService<User> {

    /**
     * 注册：校验登录名未被占用、密码散列后落库，并自动授予内置的 user 角色。
     *
     * @return 落库后的用户（含自增 id）；password 字段是散列值，靠 {@code @JsonIgnore} 不会被序列化出去
     */
    User register(RegisterDTO dto);

    /**
     * 登录：校验密码与账号状态，通过后建立 Sa-Token 会话。
     *
     * @return token 与当前用户资料
     */
    LoginVO login(LoginDTO dto);

    /**
     * 按登录名查用户，用于登录校验与注册查重。
     *
     * <p>列排序规则是 {@code utf8mb4_0900_ai_ci}（大小写、重音不敏感），所以 {@code Tom} 与
     * {@code tom} 命中同一行——查重直接依赖它，不要在调用方先 lowerCase 再比较。
     *
     * @param username 登录名
     * @return 命中的用户；不存在或已被逻辑删除（deleted = 1）时返回 null
     */
    User getByUsername(String username);

    /**
     * 按 id 查用户，查不到直接抛 404，省掉每个调用方各写一次空判断。
     *
     * @return 实体本体（含密码散列，靠 {@code @JsonIgnore} 不会被序列化出去）；
     *         要给响应的调用方自己换成 {@link UserVO}，别把实体直接铺进 {@code Result}
     */
    User getRequired(Long id);

    /**
     * 用户分页查询，按创建时间倒序。
     *
     * <p>给的是 {@link UserVO} 而不是实体：这一页是要直接铺进响应的，头像得展成地址，
     * 而散列无论如何都不该出现在翻页结果里。
     *
     * @param username 登录名模糊匹配，空则不过滤
     * @param status   账号状态精确匹配，null 则不过滤
     */
    IPage<UserVO> page(String username, Integer status, long current, long size);

    /**
     * 更新用户资料与状态；dto 中为 null 的字段保持原值。
     *
     * <p>{@code id} 是被改那一行的 id，{@code operatorId} 是发起这次写入的当前登录用户：
     * 头像 key 必须落在<b>操作者自己</b>的 {@code users/{operatorId}/} 命名空间下（{@code /file/upload}
     * 按调用者分目录），所以管理员替别人换头像时传的是自己上传得到的 key。与
     * {@link AgentService#updateInfo(Long, Long, com.virtheart.palink.entity.dto.AgentUpdateDTO)} 同一口径。
     * 这两个 id 都由控制层从会话取出后传入，本方法自己不读 Sa-Token 会话（服务层唯一碰会话的是
     * {@link #login}，而且只写不读：建会话时把 {@code StpUtil.login(id)} 塞进去）。
     */
    void updateInfo(Long id, Long operatorId, UserUpdateDTO dto);

    /**
     * 当前登录用户改自己的头像。
     *
     * <p>与 {@link #updateInfo(Long, Long, UserUpdateDTO)} 分开：那条是管理员面，字段宽到
     * status；这一条只接受头像，且 key 必须属于操作者本人。
     *
     * @param userId 会话里的当前登录用户 id，不接受外部传入
     * @param dto    头像 key
     * @return 写库后回读的那一行，交给控制器展开成 UserVO
     */
    User updateProfile(Long userId, ProfileUpdateDTO dto);

    /**
     * 查某个用户启用中的角色码，一条 join 完成。
     *
     * <p>这是 Sa-Token 角色校验的数据源，因此必须自己带上 {@code status = 1}：
     * {@code @TableLogic} 只会帮你过滤 deleted，不管禁用。
     */
    List<String> listEnabledRoleCodes(Long userId);

    /**
     * 授予角色，重复授予视为成功；成功后清掉该用户的角色缓存，立即生效。
     */
    void grantRole(Long userId, Long roleId);

    /**
     * 撤销角色（物理删除关系行），同样立即生效。
     */
    void revokeRole(Long userId, Long roleId);
}
