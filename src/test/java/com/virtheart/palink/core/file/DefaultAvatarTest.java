package com.virtheart.palink.core.file;

import com.virtheart.palink.service.FileService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link DefaultAvatar} 的 seed 口径与降级面。
 *
 * <p>三个 golden 值（{@code alice}/{@code bob} 的 md5）不是随手抄来的，是本轮用
 * {@code md5 -q} 对 {@code palink:alice@avatar.local} 实测得到的：seed 模板改一个字，
 * 全库已生成的默认头像都会换一张图，而这条测试会先红。
 *
 * <p>取图走 {@link DefaultAvatar.Fetch} 这个缝，不打真网络：这里要钉的是「算哪个 URL」
 * 和「取不到时怎么办」，至于 HTTP 客户端本身能不能用，交给门控回填测试去真跑。
 */
class DefaultAvatarTest {

    /** alice 的实测 hash，见类注释 */
    private static final String ALICE_HASH = "84650a8382a2c82108e934861a33556a";

    /** bob 的实测 hash */
    private static final String BOB_HASH = "f80f8d48db99b3de9efc2ebe14f25056";

    private static final byte[] GENERATED = {1, 2, 3, 4};

    private FileService fileService;

    private AtomicReference<String> requestedUrl;

    private DefaultAvatar avatar;

    @BeforeEach
    void setUp() {
        fileService = mock(FileService.class);
        requestedUrl = new AtomicReference<>();
        avatar = new DefaultAvatar(fileService, url -> {
            requestedUrl.set(url);
            return GENERATED;
        });
    }

    @Test
    void 同一个用户名每次算出同一个hash() {
        assertThat(DefaultAvatar.hashOf("alice")).isEqualTo(ALICE_HASH);
        assertThat(DefaultAvatar.hashOf("bob")).isEqualTo(BOB_HASH);
    }

    /**
     * 大小写与首尾空白不算两个人：{@code uk_username} 建在 utf8mb4_0900_ai_ci 上，
     * {@code Alice} 与 {@code alice} 在库里根本共存不了，seed 若按字面量大小写敏感，
     * 同一个账号在两个入口就会算出两张不同的图。
     */
    @Test
    void 用户名大小写与空白不改变结果() {
        assertThat(DefaultAvatar.hashOf("ALICE")).isEqualTo(ALICE_HASH);
        assertThat(DefaultAvatar.hashOf(" bob ")).isEqualTo(BOB_HASH);
    }

    /**
     * URL 形状整条钉住。三个点各有一次真实代价：
     * host 写成 {@code cravatar.cn} 每次要多一跳 301（实测）；少了 {@code f=y} 就会去取
     * 邮箱真身在 Cravatar 上挂的那张图——那是别人的照片，不是我们的默认头像。
     */
    @Test
    void 请求地址锁死直链域名与强制生成档() {
        assertThat(DefaultAvatar.urlFor("alice"))
                .isEqualTo("https://cn.cravatar.com/avatar/" + ALICE_HASH + ".png?s=200&d=retro&f=y");
    }

    @Test
    void 取到图就按本人命名空间落桶() {
        when(fileService.storeGenerated(anyLong(), any(), anyString())).thenReturn("users/19/202610/gen.png");

        String key = avatar.generate(19L, "alice");

        assertThat(key).isEqualTo("users/19/202610/gen.png");
        assertThat(requestedUrl.get()).endsWith(ALICE_HASH + ".png?s=200&d=retro&f=y");
        ArgumentCaptor<byte[]> bytes = ArgumentCaptor.forClass(byte[].class);
        verify(fileService).storeGenerated(org.mockito.ArgumentMatchers.eq(19L), bytes.capture(),
                org.mockito.ArgumentMatchers.eq("png"));
        assertThat(bytes.getValue()).isEqualTo(GENERATED);
    }

    @Test
    void 第三方拿不到时返回空串且不碰桶() {
        DefaultAvatar offline = new DefaultAvatar(fileService, url -> null);

        assertThat(offline.generate(19L, "alice")).isEmpty();
        verify(fileService, never()).storeGenerated(anyLong(), any(), anyString());
    }

    /** 上限是防第三方返回个不该落进桶的东西（一页 HTML、一张超大的图），不是防我们自己。 */
    @Test
    void 超过上限的响应不落桶() {
        DefaultAvatar tooBig = new DefaultAvatar(fileService, url -> new byte[1024 * 1024 + 1]);

        assertThat(tooBig.generate(19L, "alice")).isEmpty();
        verify(fileService, never()).storeGenerated(anyLong(), any(), anyString());
    }
}
