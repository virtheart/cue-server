package com.virtheart.palink.core.file;

import com.qiniu.common.QiniuException;
import com.qiniu.storage.Configuration;
import com.qiniu.storage.DownloadUrl;
import com.qiniu.storage.Region;
import com.qiniu.storage.UploadManager;
import com.qiniu.util.Auth;
import com.virtheart.palink.core.exception.BizException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Set;

/**
 * {@link ObjectStore} 的七牛云 Kodo 实现：写入走上传凭证 + 表单上传，读取走私有下载凭证。
 *
 * <p>不用 S3 兼容入口，是因为出图这条路根本走不通：自 2026-04-08 起，用七牛的 CDN 测试域名或 S3 协议域名
 * 访问文件时浏览器不显示内容而是强制附件下载，只有绑定过的自定义域名不加那套响应头。而我们现在配的正是
 * 自定义域名。
 *
 * <p>尺寸档挂在链接上（{@code imageView2/…}），原图只存一份。<b>签名必须覆盖这段 query，且 {@code token}
 * 要放最后</b>——这两条 {@link DownloadUrl#buildURL(Auth, long)} 已经处理好了，不要自己拼字符串。
 *
 * <p>密钥缺失时不拦启动（对象存储是可选能力，不该让没配密钥的开发机连服务都起不来），只在真正读写时报错，
 * 并在启动时记一条警告说明缺哪两个键。
 */
@Slf4j
@Component
public class QiniuObjectStore implements ObjectStore {

    private final StorageProperties properties;

    private final Auth auth;

    private final UploadManager uploadManager;

    /** 访问域名去掉协议头那一段：七牛的下载凭证是按 {@code 域名 + key} 签的。 */
    private final String domain;

    private final boolean https;

    public QiniuObjectStore(StorageProperties properties) {
        this.properties = properties;
        String accessKey = properties.getAccessKey();
        String secretKey = properties.getSecretKey();
        if (accessKey == null || accessKey.isBlank() || secretKey == null || secretKey.isBlank()) {
            log.warn("storage 未配置访问密钥，上传与签发读取链接都会失败；请在 CueServer/.env 补 STORAGE_ACCESS_KEY 与 STORAGE_SECRET_KEY");
        }
        this.auth = Auth.create(accessKey, secretKey);
        // 区域 id 用七牛自己的口径（z0 华东 / z1 华北 / z2 华南 / cn-east-2），不是 S3 那种 cn-south-1：
        // SDK 会照着它拼出上传域名，拼错了就是 DNS 解析不到。
        this.uploadManager = new UploadManager(new Configuration(Region.createWithRegionId(properties.getRegion())));
        this.https = properties.getEndpoint().startsWith("https://");
        this.domain = properties.getEndpoint().replaceFirst("^https?://", "");
    }

    /** 能安全挂图片处理串的静图扩展名；gif 特意不在里面（同步处理会把它拍成静帧）。 */
    private static final Set<String> STILL_IMAGE_EXTENSIONS = Set.of("png", "jpg", "jpeg", "webp", "bmp");

    private static boolean isStillImage(String key) {
        int dot = key.lastIndexOf('.');
        return dot >= 0 && STILL_IMAGE_EXTENSIONS.contains(key.substring(dot + 1).toLowerCase(Locale.ROOT));
    }

    /**
     * 表单上传写入，同 key 覆盖。
     *
     * @param key         对象键
     * @param bytes       对象字节
     * @param contentType 服务端判定的类型
     */
    @Override
    public void put(String key, byte[] bytes, String contentType) {
        try {
            // 凭证绑到这一个具体 key 上：服务端持有的 AK/SK 不出进程，客户端拿到的 token 也只能写这一个对象
            uploadManager.put(bytes, key, auth.uploadToken(properties.getBucket(), key), null, contentType, false);
        } catch (QiniuException e) {
            log.warn("对象写入失败 key={} 原因={}", key, e.getMessage(), e);
            throw new BizException(500, "文件保存失败，请重试");
        }
    }

    /**
     * 签一条带有效期与尺寸档的读取链接。
     *
     * @param key       对象键
     * @param ttl       有效期
     * @param rendition 尺寸档；{@link Rendition#ORIGINAL} 表示不挂处理参数
     * @return 可直接放进 img src 的带签名地址
     */
    @Override
    public String accessUrl(String key, Duration ttl, Rendition rendition) {
        DownloadUrl url = new DownloadUrl(domain, https, key);
        // 处理串只给静图挂：pdf/docx 挂上去七牛直接判处理失败，gif 挂上去会被拍成静帧、动画没了。
        // 扩展名就在 key 里，不必回桶里探一次类型。
        if (rendition.fop() != null && isStillImage(key)) {
            url.setFop(rendition.fop());
        }
        try {
            return url.buildURL(auth, Instant.now().getEpochSecond() + ttl.toSeconds());
        } catch (QiniuException e) {
            log.warn("读取链接签发失败 key={} 原因={}", key, e.getMessage(), e);
            throw new BizException(500, "取图地址签发失败，请重试");
        }
    }
}
