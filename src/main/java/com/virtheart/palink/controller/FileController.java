package com.virtheart.palink.controller;

import cn.dev33.satoken.annotation.SaCheckLogin;
import cn.dev33.satoken.stp.StpUtil;
import com.virtheart.palink.core.web.Result;
import com.virtheart.palink.entity.vo.FileVO;
import com.virtheart.palink.service.FileService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/**
 * 文件上传：落到对象存储的 cue 桶，归属当前登录用户。
 *
 * <p>只要求登录，不要求角色——头像是人人都要用的能力。返回的是对象 key，<b>不是地址</b>：
 * 桶是私有的，能打开的链接由读取侧现签（{@code AvatarView} 与消息出口），存活时间以小时计，
 * 上传响应里给一条只会诱导端上把它存起来。
 *
 * <p>不含资料库语义（解析、切片、检索）与删除：那是 {@code /library/*} 的事，等文档解析链路一起做。
 */
@RestController
@SaCheckLogin
@RequestMapping("/file")
@RequiredArgsConstructor
@Tag(name = "文件", description = "当前登录用户的文件上传")
public class FileController {

    private final FileService fileService;

    /**
     * 上传一个文件。
     *
     * @param file multipart 文件；扩展名限 png/jpg/jpeg/gif/webp/pdf/txt/md/docx，
     *             大小上限由 {@code spring.servlet.multipart} 决定（当前 10MB）
     * @return 对象键、字节数与服务端判定的 contentType，图片另附真实宽高（gif/webp 给 0，见 {@link FileVO}）
     */
    @PostMapping("/upload")
    @Operation(summary = "上传文件", description = "对象键自动加 users/{userId}/ 前缀；不支持的扩展名返回 400")
    public Result<FileVO> upload(@Parameter(description = "multipart 文件字段名固定为 file") @RequestParam("file") MultipartFile file) {
        return Result.ok(fileService.upload(StpUtil.getLoginIdAsLong(), file));
    }
}
