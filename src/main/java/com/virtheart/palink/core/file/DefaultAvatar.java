package com.virtheart.palink.core.file;

import com.virtheart.palink.service.FileService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Locale;

/**
 * 默认头像：按用户名向 Cravatar 取一张生成图，落进本桶。
 *
 * <p>为什么要生成而不是共用一张占位图：默认头像一旦全一样，列表里就分不出是谁，
 * "谁在线"这件事只能靠昵称读。Cravatar 按 seed 稳定生成，同一个用户名永远同一张图。
 *
 * <p>三个口径各自钉住一件事：
 * <ul>
 *   <li><b>seed 用合成地址，不用真实邮箱。</b>Gravatar 系的地址是 {@code md5(邮箱)}，
 *       而邮箱 md5 可以被彩虹表反推——把用户邮箱算成 hash 发出去，等于把邮箱本身交给了第三方。
 *       这里发的是 {@code palink:{用户名}@avatar.local}，用户名唯一（uk_username），
 *       既一人一图，也不外送任何个人信息。</li>
 *   <li><b>带 {@code f=y}（强制生成档）。</b>不带它就会取到该邮箱在 Cravatar 上挂的真人头像，
 *       那是别人的照片，不是我们的默认头像。</li>
 *   <li><b>取不到就返回空串，注册照常成功。</b>空串满足 {@code avatar NOT NULL}，读取侧
 *       {@link AvatarView#url} 给 null，端上退回首字占位。为一个第三方抖动把建号顶死不值。</li>
 * </ul>
 *
 * <p>{@code MD5} 在这里是 Cravatar 的寻址协议（Gravatar 同款），不是安全用途，别拿它去散列密码。
 */
@Slf4j
@Component
public class DefaultAvatar {

    /** 直链域名。{@code cravatar.cn} 每次先 301 到这里（实测），直接用后者省掉那一跳。 */
    private static final String HOST = "https://cn.cravatar.com/avatar/";

    /** 端上最大展示 72 逻辑像素，200 物理像素够 3x 屏；再大只是白占桶。 */
    private static final int SIZE = 200;

    /** 生成风格：retro 是双色像素半身像，实测一张 640~1000 字节，40px 下仍能一人一图。 */
    private static final String STYLE = "retro";

    static final String EXT = "png";

    /** 上限防的是第三方给回来一个不该落进桶的东西（一页 HTML、一张超大的图），不是防我们自己。 */
    private static final int MAX_BYTES = 1024 * 1024;

    /** 拉图与落桶都在注册的事务里，这个天花板就是建号最多多等的时间。 */
    private static final Duration TIMEOUT = Duration.ofSeconds(3);

    /** 取一张远端图：拿不到返回 null。测试里换成假的。 */
    interface Fetch {
        byte[] fetch(String url);
    }

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(TIMEOUT)
            .build();

    private final FileService fileService;

    private final Fetch fetch;

    @Autowired
    public DefaultAvatar(FileService fileService) {
        this(fileService, DefaultAvatar::httpFetch);
    }

    DefaultAvatar(FileService fileService, Fetch fetch) {
        this.fileService = fileService;
        this.fetch = fetch;
    }

    /**
     * 用户名 → seed。
     *
     * <p>先 trim 再小写：{@code uk_username} 建在 utf8mb4_0900_ai_ci 上，{@code Alice} 与 {@code alice}
     * 在库里共存不了，seed 若按字面量大小写敏感，同一个账号就会算出两张不同的图。
     *
     * @param username 登录名，非空
     * @return 合成邮箱形态的 seed
     */
    static String seedOf(String username) {
        return "palink:" + username.trim().toLowerCase(Locale.ROOT) + "@avatar.local";
    }

    /**
     * @param username 登录名
     * @return seed 的 MD5 小写十六进制，即 Cravatar 路径里的那段 hash
     */
    static String hashOf(String username) {
        try {
            MessageDigest digest = MessageDigest.getInstance("MD5");
            return HexFormat.of().formatHex(digest.digest(seedOf(username).getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            // JDK 规范要求 MD5 必须可得，走到这里说明运行时本身坏了，不是业务分支
            throw new IllegalStateException("运行时不支持 MD5", e);
        }
    }

    /**
     * 这个用户名对应的生成图地址。
     *
     * @param username 登录名
     * @return 带尺寸、风格与强制生成档的完整 URL
     */
    public static String urlFor(String username) {
        return HOST + hashOf(username) + "." + EXT + "?s=" + SIZE + "&d=" + STYLE + "&f=y";
    }

    /**
     * 取图并落进该用户的命名空间。
     *
     * @param userId   归属用户，决定对象键前缀；注册时这个 id 已经 INSERT 回来了
     * @param username 登录名，seed 的来源
     * @return 对象 key；第三方不可达、返回非图片或超上限时返回空串（= 还没有头像）
     */
    public String generate(Long userId, String username) {
        byte[] bytes = fetch.fetch(urlFor(username));
        if (bytes == null || bytes.length == 0 || bytes.length > MAX_BYTES) {
            return "";
        }
        return fileService.storeGenerated(userId, bytes, EXT);
    }

    /** 真网络那一条路：非 200、非图片一律当"没拿到"，不抛出去。 */
    private static byte[] httpFetch(String url) {
        try {
            HttpResponse<byte[]> response = HTTP.send(
                    HttpRequest.newBuilder(URI.create(url)).timeout(TIMEOUT).GET().build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            if (response.statusCode() != 200) {
                log.warn("默认头像拉取失败 status={} url={}", response.statusCode(), url);
                return null;
            }
            String type = response.headers().firstValue("content-type").orElse("");
            if (!type.startsWith("image/")) {
                log.warn("默认头像返回的不是图片 contentType={} url={}", type, url);
                return null;
            }
            return response.body();
        } catch (IOException e) {
            log.warn("默认头像拉取异常 url={} 原因={}", url, e.getMessage());
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }
}
