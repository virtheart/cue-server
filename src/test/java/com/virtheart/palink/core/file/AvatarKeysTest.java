package com.virtheart.palink.core.file;

import com.virtheart.palink.core.exception.BizException;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AvatarKeysTest {

    @Test
    void 注册只校形状并去掉首尾空白() {
        assertThat(AvatarKeys.requireUploaded("  users/19/202610/abc.png  "))
            .isEqualTo("users/19/202610/abc.png");
        // 注册时还没有 userId，别人的前缀在这一跳放行，登录后的 update 会拒
        assertThat(AvatarKeys.requireUploaded("users/20/a.png")).isEqualTo("users/20/a.png");
    }

    @Test
    void 注册时外链与空值都拒() {
        assertThatThrownBy(() -> AvatarKeys.requireUploaded("https://oss.example.com/a.png"))
            .isInstanceOf(BizException.class)
            .hasMessageContaining("上传");
        assertThatThrownBy(() -> AvatarKeys.requireUploaded("  ")).isInstanceOf(BizException.class);
        assertThatThrownBy(() -> AvatarKeys.requireUploaded(null)).isInstanceOf(BizException.class);
    }

    @Test
    void 路径穿越在任何入口都拒() {
        assertThatThrownBy(() -> AvatarKeys.requireUploaded("users/19/../../x.png"))
            .isInstanceOf(BizException.class);
        assertThatThrownBy(() -> AvatarKeys.requireOwned("users/19/../../x.png", 19L))
            .isInstanceOf(BizException.class);
    }

    @Test
    void 登录后只能指向自己的前缀() {
        assertThat(AvatarKeys.requireOwned("users/19/a.png", 19L)).isEqualTo("users/19/a.png");
        assertThatThrownBy(() -> AvatarKeys.requireOwned("users/20/a.png", 19L))
            .isInstanceOf(BizException.class)
            .hasMessageContaining("头像");
    }

    /**
     * 前缀必须带结尾斜杠才算完整的一段 id：少了它，19 就能把 199 的对象认成自己的
     * （两个调用点传的分别是 users/19/… 与 users/199/…，都是真实存在的命名空间）。
     */
    @Test
    void 数字撞号不算自己的前缀() {
        assertThatThrownBy(() -> AvatarKeys.requireOwned("users/199/202610/a.png", 19L))
            .isInstanceOf(BizException.class)
            .hasMessageContaining("头像");
        // 反过来也一样：199 的名下没有 19 的对象
        assertThatThrownBy(() -> AvatarKeys.requireOwned("users/19/202610/a.png", 199L))
            .isInstanceOf(BizException.class);
        assertThat(AvatarKeys.requireOwned("users/199/202610/a.png", 199L))
            .isEqualTo("users/199/202610/a.png");
    }

    @Test
    void 登录后空值与null都拒() {
        assertThatThrownBy(() -> AvatarKeys.requireOwned("  ", 19L)).isInstanceOf(BizException.class);
        assertThatThrownBy(() -> AvatarKeys.requireOwned("", 19L)).isInstanceOf(BizException.class);
        assertThatThrownBy(() -> AvatarKeys.requireOwned(null, 19L)).isInstanceOf(BizException.class);
    }

    @Test
    void 历史外链只在读取侧认() {
        assertThat(AvatarKeys.isLegacyUrl("https://oss.virtheart.com/cue/a.png")).isTrue();
        assertThat(AvatarKeys.isLegacyUrl("http://x/y")).isTrue();
        assertThat(AvatarKeys.isLegacyUrl("users/19/a.png")).isFalse();
        assertThat(AvatarKeys.isLegacyUrl(null)).isFalse();
    }
}
