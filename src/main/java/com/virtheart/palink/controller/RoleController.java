package com.virtheart.palink.controller;

import cn.dev33.satoken.annotation.SaCheckRole;
import com.virtheart.palink.core.security.BuiltInRole;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.virtheart.palink.core.web.PageLimit;
import com.virtheart.palink.core.web.Result;
import com.virtheart.palink.entity.Role;
import com.virtheart.palink.entity.dto.RoleCreateDTO;
import com.virtheart.palink.entity.dto.RoleUpdateDTO;
import com.virtheart.palink.entity.vo.RoleVO;
import com.virtheart.palink.entity.vo.UserBriefVO;
import com.virtheart.palink.service.RoleService;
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
 * 角色管理 CRUD。
 *
 * <p>整个控制器要求 admin 角色：谁能拿到什么权限是平台级的配置，不对普通用户开放。
 *
 * <p>这里只管角色目录（建、改、停、删）。<b>给某人加/减角色不在这里</b>——那是
 * {@code PUT /user/{id}/roles/{roleId}} 与 {@code DELETE /user/{id}/roles/{roleId}}，
 * 全局只留一个能写 cue_user_role 的入口，免得两条路径各自维护一套缓存失效逻辑。
 *
 * <p>文档里"要带 token"由 {@code OpenApiConfig} 的全局安全方案统一声明，这里不再逐个标注。
 */
@RestController
@SaCheckRole(BuiltInRole.ADMIN_CODE)
@RequestMapping("/role")
@RequiredArgsConstructor
@Tag(name = "角色管理", description = "需 admin 角色；角色目录的增删改查与成员列表")
public class RoleController {

    private final RoleService roleService;

    /**
     * 分页查询，每行带成员数；按角色 id 升序，内置的 admin、user 排在最前。
     *
     * @param code   角色标识模糊匹配，不传则不过滤
     * @param status 状态精确匹配（1 启用 / 0 禁用），不传则不过滤
     */
    @GetMapping("/page")
    @Operation(summary = "分页查询角色", description = "每行带 userCount；size 上限 100")
    public Result<IPage<RoleVO>> page(@Parameter(description = "页码，从 1 开始") @RequestParam(defaultValue = "1") long current,
                                      @Parameter(description = "每页条数，最大 100") @RequestParam(defaultValue = "20") long size,
                                      @Parameter(description = "角色标识，模糊匹配") @RequestParam(required = false) String code,
                                      @Parameter(description = "状态：1 启用 0 禁用") @RequestParam(required = false) Integer status) {
        PageLimit.check(size);
        return Result.ok(roleService.page(code, status, current, size));
    }

    /**
     * 按 id 查详情；不存在或已逻辑删除返回 404。
     */
    @GetMapping("/{id}")
    @Operation(summary = "查询角色详情", description = "不存在或已逻辑删除返回 404")
    public Result<Role> get(@PathVariable Long id) {
        return Result.ok(roleService.getRequired(id));
    }

    /**
     * 新建角色；标识一旦确定不可修改，所以要换标识就新建再撤销旧的授予。
     *
     * @return 新角色，status 由数据库默认值为启用
     */
    @PostMapping
    @Operation(summary = "新建角色", description = "内置标识 admin、user 不可重复创建；标识已存在返回 409")
    public Result<Role> create(@Valid @RequestBody RoleCreateDTO dto) {
        return Result.ok(roleService.create(dto));
    }

    /**
     * 更新名称、备注与状态；字段为 null 表示不改，改状态会立刻对所有持有者生效。
     */
    @PutMapping("/{id}")
    @Operation(summary = "更新角色", description = "code 不可改；禁用/启用立即生效（清持有者角色缓存）")
    public Result<Void> update(@PathVariable Long id, @Valid @RequestBody RoleUpdateDTO dto) {
        roleService.updateInfo(id, dto);
        return Result.ok();
    }

    /**
     * 逻辑删除角色。内置角色一律拒绝；还有成员时也拒绝，避免把人正在用的权限静默抽走。
     */
    @DeleteMapping("/{id}")
    @Operation(summary = "删除角色（逻辑删除）", description = "内置角色或仍有成员时返回 409")
    public Result<Void> delete(@PathVariable Long id) {
        roleService.remove(id);
        return Result.ok();
    }

    /**
     * 该角色下的成员列表，够界面做"谁有这个权限"的展开。
     */
    @GetMapping("/{id}/users")
    @Operation(summary = "分页查询角色成员", description = "按用户 id 倒序；size 上限 100")
    public Result<IPage<UserBriefVO>> members(@PathVariable Long id,
                                              @Parameter(description = "页码，从 1 开始") @RequestParam(defaultValue = "1") long current,
                                              @Parameter(description = "每页条数，最大 100") @RequestParam(defaultValue = "20") long size) {
        PageLimit.check(size);
        return Result.ok(roleService.pageMembers(id, current, size));
    }
}
