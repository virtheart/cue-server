package com.virtheart.palink.service.impl;

import com.virtheart.palink.core.exception.BizException;
import com.virtheart.palink.core.file.ImageCompressor;
import com.virtheart.palink.core.file.ObjectUrl;
import com.virtheart.palink.entity.vo.FileVO;
import com.virtheart.palink.service.FileService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;

import java.io.IOException;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.UUID;

/**
 * {@link FileService} 实现：校验扩展名 → 图片先压成限宽 1024 的一张 → 生成带用户前缀的对象键 → 落桶。
 *
 * <p>压缩只有 jpg/jpeg/png 走（判据是 {@link ImageCompressor#handles(String)}）：gif 重编码只剩第一帧、
 * webp 在 JDK 的 ImageIO 里没有解码器，文档更不是图片，这三类一律原样存字节。
 *
 * <p>响应里的 contentType 由服务端按扩展名判定，<b>不采用客户端声明的 type</b>：桶是公有读的，
 * 浏览器直接打开这个地址，若照收 {@code text/html} 就等于在 oss 域名上开了存储型 XSS 的口子。
 * 同理白名单里没有 svg 与 html——svg 也能带脚本。
 *
 * <p>只存一张，没有派生档要回滚：一次 PUT 就是全部副作用，失败即什么都没写进去。
 *
 * <p>尺寸闸只有一道，就是 {@code spring.servlet.multipart.max-file-size}（当前 10MB），它卡的是编码后的
 * 字节数；像素数不设预检，一张几百 KB 的 PNG 理论上能解出很大的位图，MVP 阶段接受这个取舍。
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

    private final S3Client s3Client;

    private final ObjectUrl objectUrl;

    @Value("${rustfs.bucket}")
    private String bucket;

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
        int width = 0;
        int height = 0;
        if (ImageCompressor.handles(ext)) {
            ImageCompressor.Result compressed = ImageCompressor.compress(bytes, ext);
            bytes = compressed.data();
            width = compressed.width();
            height = compressed.height();
        }
        String key = keyOf(userId, ext);
        put(key, bytes, contentType);
        return new FileVO(key, objectUrl.publicUrl(key), bytes.length, width, height, contentType);
    }

    @Override
    public String storeGenerated(Long userId, byte[] bytes, String ext) {
        String contentType = ALLOWED.get(ext);
        if (contentType == null) {
            throw new BizException("不支持的文件类型：" + ext);
        }
        // 不进 ImageCompressor：服务端自己产出的是一张 200×200 的成品，重编码只会把 800 字节变成几千字节
        String key = keyOf(userId, ext);
        put(key, bytes, contentType);
        return key;
    }

    /** 对象键：{@code users/{userId}/{yyyyMM}/{uuid}.{ext}}，两条写入路共用同一个形状与命名空间。 */
    private String keyOf(Long userId, String ext) {
        return "users/%d/%s/%s.%s".formatted(userId, LocalDate.now().format(MONTH),
                UUID.randomUUID().toString().replace("-", ""), ext);
    }

    /** 落桶。S3 的异常不外泄细节，只给一句可重试的提示。 */
    private void put(String key, byte[] bytes, String contentType) {
        try {
            s3Client.putObject(PutObjectRequest.builder()
                            .bucket(bucket)
                            .key(key)
                            .contentType(contentType)
                            .contentLength((long) bytes.length)
                            .build(),
                    RequestBody.fromBytes(bytes));
        } catch (RuntimeException e) {
            log.warn("对象写入失败 key={} 原因={}", key, e.getMessage(), e);
            throw new BizException(500, "文件保存失败，请重试");
        }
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
