package com.virtheart.palink.service.impl;

import com.virtheart.palink.core.exception.BizException;
import com.virtheart.palink.core.file.ObjectStore;
import com.virtheart.palink.entity.vo.FileVO;
import com.virtheart.palink.service.FileService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.UUID;

/**
 * {@link FileService} 实现：校验扩展名 → 生成带用户前缀的对象键 → 原样落桶。
 *
 * <p><b>不压图</b>：原图进桶，尺寸由读取侧的 {@code Rendition} 按档现出（头像 216、聊天图 1280）。
 * 服务端解码重编码那一步整个消失了，EXIF 方向也交给存储服务在出图时修正——原来之所以要自己压，
 * 是因为自建存储没有数据处理能力，现在不是了。
 *
 * <p>响应里的 contentType 由服务端按扩展名判定，<b>不采用客户端声明的 type</b>：链接虽然带签名，
 * 浏览器仍然会直接渲染它，若照收 {@code text/html} 就等于在自己的域名上开存储型 XSS 的口子。
 * 同理白名单里没有 svg 与 html——svg 也能带脚本。
 *
 * <p>尺寸闸只有一道，就是 {@code spring.servlet.multipart.max-file-size}（当前 10MB），它卡的是编码后的
 * 字节数；七牛同步图片处理的原图上限是 20MB，这道闸正好在范围内。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class FileServiceImpl implements FileService {

    private static final Map<String, String> ALLOWED = Map.ofEntries(
            Map.entry("png", "image/png"),
            Map.entry("jpg", "image/jpeg"),
            Map.entry("jpeg", "image/jpeg"),
            Map.entry("gif", "image/gif"),
            Map.entry("webp", "image/webp"),
            Map.entry("pdf", "application/pdf"),
            Map.entry("txt", "text/plain; charset=utf-8"),
            Map.entry("md", "text/markdown"),
            Map.entry("docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document"));

    private static final DateTimeFormatter MONTH = DateTimeFormatter.ofPattern("yyyyMM");

    private final ObjectStore objectStore;

    @Override
    public FileVO upload(Long userId, MultipartFile file) {
        if (file == null || file.isEmpty()) {
            throw new BizException("文件为空");
        }
        String ext = extensionOf(file.getOriginalFilename());
        String contentType = ALLOWED.get(ext);
        if (contentType == null) {
            throw new BizException("不支持的文件类型：" + ext);
        }
        byte[] bytes;
        try {
            bytes = file.getBytes();
        } catch (IOException e) {
            log.warn("文件读取失败 filename={} 声明字节数={}", file.getOriginalFilename(), file.getSize(), e);
            throw new BizException(500, "文件读取失败，请重试");
        }
        String key = keyOf(userId, ext);
        objectStore.put(key, bytes, contentType);
        return new FileVO(key, bytes.length, contentType);
    }

    @Override
    public String storeGenerated(Long userId, byte[] bytes, String ext) {
        String contentType = ALLOWED.get(ext);
        if (contentType == null) {
            throw new BizException("不支持的文件类型：" + ext);
        }
        String key = keyOf(userId, ext);
        objectStore.put(key, bytes, contentType);
        return key;
    }

    /** 对象键：{@code users/{userId}/{yyyyMM}/{uuid}.{ext}}，两条写入路共用同一个形状与命名空间。 */
    private String keyOf(Long userId, String ext) {
        return "users/%d/%s/%s.%s".formatted(userId, LocalDate.now().format(MONTH),
                UUID.randomUUID().toString().replace("-", ""), ext);
    }

    /** 对象键的扩展名，小写；没有扩展名按空串处理，交给白名单拒绝。 */
    private String extensionOf(String filename) {
        if (filename == null) {
            return "";
        }
        int dot = filename.lastIndexOf('.');
        return dot < 0 ? "" : filename.substring(dot + 1).toLowerCase();
    }
}
