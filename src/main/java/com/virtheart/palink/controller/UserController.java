package com.virtheart.palink.controller;

import cn.dev33.satoken.annotation.SaCheckRole;
import cn.dev33.satoken.stp.StpUtil;
import com.virtheart.palink.core.file.AvatarView;
import com.virtheart.palink.core.security.BuiltInRole;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.virtheart.palink.core.web.PageLimit;
import com.virtheart.palink.core.web.Result;
import com.virtheart.palink.entity.dto.RegisterDTO;
import com.virtheart.palink.entity.vo.UserBriefVO;
import com.virtheart.palink.entity.vo.UserVO;
import com.virtheart.palink.entity.dto.UserUpdateDTO;
import com.virtheart.palink.service.UserService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 用户管理 CRUD。
 *
 * <p>整个控制器要求 admin 角色：翻页、建号、改人、删人都是管理动作，多租户的数据隔离
 * 在这里收口，不靠前端藏入口。普通用户读自己的资料不走这个控制器——要自助接口就另开
 * {@code /user/profile}，而不是把这里的角色要求放开。
 *
 * <p>文档里"要带 token"由 {@code OpenApiConfig} 的全局安全方案统一声明，这里不再逐个标注。
 */
@RestController
@SaCheckRole(BuiltInRole.ADMIN_CODE)
@RequestMapping("/user")
@RequiredArgsConstructor
@Tag(name = "用户管理", description = "需 admin 角色；含角色授予与撤销")
public class UserController {

    private final UserService userService;

    /** 把详情响应里的头像 key 展成地址；分页那条路径服务层已经展过了，不必再经过这里。 */
    private final AvatarView avatarView;

    /**
     * 分页查询，data 是 MyBatis-Plus 的 Page 结构（records / total / current / size），
     * 入参名与响应字段同名，便于前端直接回填分页状态。
     *
     * <p>records 里是 {@link UserVO}：服务层已经换好了形状，头像在这一步展成地址，散列压根不在字段表里。
     *
     * @param username 登录名模糊匹配，不传则不过滤
     * @param status   账号状态精确匹配（1 启用 / 0 禁用），不传则不过滤
     */
    @GetMapping("/page")
    @Operation(summary = "分页查询用户", description = "按创建时间倒序；size 上限 100")
    public Result<IPage<UserVO>> page(@Parameter(description = "页码，从 1 开始") @RequestParam(defaultValue = "1") long current,
                                      @Parameter(description = "每页条数，最大 100") @RequestParam(defaultValue = "20") long size,
                                      @Parameter(description = "登录名，模糊匹配") @RequestParam(required = false) String username,
                                      @Parameter(description = "账号状态：1 启用 0 禁用") @RequestParam(required = false) Integer status) {
        PageLimit.check(size);
        return Result.ok(userService.page(username, status, current, size));
    }

    /**
     * 按 id 查详情；不存在或已逻辑删除返回 404。
     *
     * <p>响应给 {@link UserVO}：散列靠"VO 没有这个字段"挡住，比靠实体上的 {@code @JsonIgnore} 少一层意外。
     */
    @GetMapping("/{id}")
    @Operation(summary = "查询用户详情", description = "不存在或已逻辑删除返回 404")
    public Result<UserVO> get(@PathVariable Long id) {
        return Result.ok(UserVO.of(userService.getRequired(id), avatarView));
    }

    /**
     * 新建用户，复用注册的字段约束与密码散列逻辑。
     */
    @PostMapping
    @Operation(summary = "新建用户", description = "与注册同一套字段约束与密码散列")
    public Result<UserBriefVO> create(@Valid @RequestBody RegisterDTO dto) {
        return Result.ok(UserBriefVO.of(userService.register(dto)));
    }

    /**
     * 更新资料与状态；未传的字段保持原值，改密码请走认证域接口。
     *
     * <p>头像的 key 由服务层按<b>当前登录用户</b>的命名空间校验（{@code /file/upload} 只按调用者分目录），
     * 所以管理员替别人换头像时要传自己上传得到的那个 key。
     */
    @PutMapping("/{id}")
    @Operation(summary = "更新用户资料与状态", description = "字段为 null 表示不改；不含密码与登录名")
    public Result<Void> update(@PathVariable Long id, @Valid @RequestBody UserUpdateDTO dto) {
        userService.updateInfo(id, StpUtil.getLoginIdAsLong(), dto);
        return Result.ok();
    }

    /**
     * 逻辑删除：只把 deleted 置 1，历史任务与审计日志仍指向这个用户。
     */
    @DeleteMapping("/{id}")
    @Operation(summary = "删除用户（逻辑删除）", description = "物理行保留，历史任务与审计仍可归属")
    public Result<Void> delete(@PathVariable Long id) {
        userService.removeById(id);
        return Result.ok();
    }

    /**
     * 给用户授予角色，<b>立即生效</b>：服务层会清掉该用户的角色缓存，
     * 不用等他重新登录，也不用等缓存 TTL。
     */
    @PutMapping("/{id}/roles/{roleId}")
    @Operation(summary = "授予角色", description = "立即生效（清角色缓存，无需对方重新登录）")
    public Result<Void> grantRole(@PathVariable Long id, @PathVariable Long roleId) {
        userService.grantRole(id, roleId);
        return Result.ok();
    }

    /**
     * 撤销角色，同样立即生效。被撤销的人如果正拿着 token，下一个请求就过不去。
     */
    @DeleteMapping("/{id}/roles/{roleId}")
    @Operation(summary = "撤销角色", description = "立即生效；对方持有效 token 也过不去下一个请求")
    public Result<Void> revokeRole(@PathVariable Long id, @PathVariable Long roleId) {
        userService.revokeRole(id, roleId);
        return Result.ok();
    }
}
