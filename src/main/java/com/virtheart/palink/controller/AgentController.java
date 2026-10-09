package com.virtheart.palink.controller;

import cn.dev33.satoken.annotation.SaCheckLogin;
import cn.dev33.satoken.stp.StpUtil;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.virtheart.palink.core.file.AvatarView;
import com.virtheart.palink.core.web.PageLimit;
import com.virtheart.palink.core.web.Result;
import com.virtheart.palink.entity.dto.AgentCreateDTO;
import com.virtheart.palink.entity.dto.AgentUpdateDTO;
import com.virtheart.palink.entity.vo.AgentVO;
import com.virtheart.palink.entity.vo.BuiltinAvatarVO;
import com.virtheart.palink.service.AgentService;
import com.virtheart.palink.service.BuiltinAvatarService;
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
 * 智能体管理：当前登录用户名下的实例增删改查。
 *
 * <p>只要求登录、不要求角色——每个用户都能建自己的智能体。数据隔离不在这里做，
 * 而是把 {@code StpUtil} 取出的 userId 一路传进 {@link AgentService}，由服务层给每条
 * SQL 加上 user_id 条件；这里少传一个参数就会变成越权，所以不提供服务层默认值。
 *
 * <p>不含云电脑绑定与任务查询：那是"这个智能体干了什么"，等运行时落地再单开接口。
 *
 * <p>封禁（status = BANNED）由平台侧置位，这里没有任何接口能写它：用户侧的更新只接受
 * CREATED/RUNNING/SUSPENDED，且对已封禁的实例改动与删除都返回 409。
 */
@RestController
@SaCheckLogin
@RequestMapping("/agent")
@RequiredArgsConstructor
@Tag(name = "智能体", description = "当前登录用户名下的智能体增删改查")
public class AgentController {

    private final AgentService agentService;

    private final BuiltinAvatarService builtinAvatarService;

    private final AvatarView avatarView;

    /**
     * 分页查询本人的智能体，按 id 倒序（新建在前）。
     *
     * <p>records 是 {@link AgentVO}：头像在服务层展成地址，归属的 {@code userId} 不在响应里。
     *
     * @param name   名称模糊匹配，不传则不过滤
     * @param status 状态精确匹配（CREATED/RUNNING/SUSPENDED/BANNED），不传则不过滤
     */
    @GetMapping("/page")
    @Operation(summary = "分页查询智能体", description = "只返回当前用户的；size 上限 100")
    public Result<IPage<AgentVO>> page(@Parameter(description = "页码，从 1 开始") @RequestParam(defaultValue = "1") long current,
                                       @Parameter(description = "每页条数，最大 100") @RequestParam(defaultValue = "20") long size,
                                       @Parameter(description = "名称，模糊匹配") @RequestParam(required = false) String name,
                                       @Parameter(description = "状态：CREATED/RUNNING/SUSPENDED/BANNED") @RequestParam(required = false) String status) {
        PageLimit.check(size);
        return Result.ok(agentService.page(StpUtil.getLoginIdAsLong(), name, status, current, size));
    }

    /**
     * 分页查询系统内置的默认头像，按 sort 升序，只回启用的那些。
     *
     * <p>这是平台资源、不是用户数据，所以不带 userId 条件；但 {@code url} 是现签的、会过期，
     * 端上要按 {@code key} 缓存、按 {@code key} 引用。
     *
     * @param current 页码，从 1 开始
     * @param size    每页条数，上限沿用 {@link PageLimit}
     */
    @GetMapping("/builtin-avatar/page")
    @Operation(summary = "分页查询内置默认头像", description = "平台自带的那批 Agent 头像；url 会过期，别存")
    public Result<IPage<BuiltinAvatarVO>> builtinAvatarPage(
            @Parameter(description = "页码，从 1 开始") @RequestParam(defaultValue = "1") long current,
            @Parameter(description = "每页条数，最大 100") @RequestParam(defaultValue = "20") long size) {
        PageLimit.check(size);
        return Result.ok(builtinAvatarService.page(current, size));
    }

    /**
     * 查详情；不存在、已删除或属于别人一律 404。
     */
    @GetMapping("/{id}")
    @Operation(summary = "查询智能体详情", description = "不存在或不属于当前用户返回 404")
    public Result<AgentVO> get(@PathVariable Long id) {
        return Result.ok(AgentVO.of(agentService.getRequired(id, StpUtil.getLoginIdAsLong()), avatarView));
    }

    /**
     * 新建智能体，归属自动落在当前登录用户上。
     *
     * @return 落库后的智能体，status 为 CREATED
     */
    @PostMapping
    @Operation(summary = "新建智能体", description = "user_id 取自会话，不接受入参")
    public Result<AgentVO> create(@Valid @RequestBody AgentCreateDTO dto) {
        return Result.ok(AgentVO.of(agentService.create(StpUtil.getLoginIdAsLong(), dto), avatarView));
    }

    /**
     * 更新名称、头像、提示词、工具权限与状态；字段为 null 表示不改。
     */
    @PutMapping("/{id}")
    @Operation(summary = "更新智能体", description = "启停就是改 status，不另开端点；已封禁的实例返回 409")
    public Result<Void> update(@PathVariable Long id, @Valid @RequestBody AgentUpdateDTO dto) {
        agentService.updateInfo(id, StpUtil.getLoginIdAsLong(), dto);
        return Result.ok();
    }

    /**
     * 逻辑删除；历史任务与审计日志仍指向这个实例。
     */
    @DeleteMapping("/{id}")
    @Operation(summary = "删除智能体（逻辑删除）", description = "行保留，deleted 置 1；已封禁的实例返回 409")
    public Result<Void> delete(@PathVariable Long id) {
        agentService.remove(id, StpUtil.getLoginIdAsLong());
        return Result.ok();
    }
}
