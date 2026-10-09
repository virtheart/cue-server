package com.virtheart.palink.core.file;

import com.virtheart.palink.core.exception.BizException;
import org.junit.jupiter.api.Test;

import java.util.function.Predicate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 对象 key 的写入口径：只认 key，且必须落在提交者自己的命名空间里；系统内置段要查得到才放行。
 *
 * <p>"只认 key"这一条现在是物理性的：桶私有、链接会过期，写进库的链接会在几小时后变成一片打不开的资源，
 * 所以这里拒绝外链不是因为形状不对，而是因为那种值根本不该长期存在。
 */
class ObjectKeysTest {

    /** 内置段永远放真的谓词，只有"这条 key 没登记"这一种拒绝被单独测。 */
    private static final Predicate<String> ALL_REGISTERED = key -> true;

    @Test
    void 建号入口认本人形状或已登记的内置段() {
        assertThat(ObjectKeys.requireUploadedOrBuiltin("  users/19/202610/abc.png  ", ALL_REGISTERED))
                .isEqualTo("users/19/202610/abc.png");
        assertThat(ObjectKeys.requireUploadedOrBuiltin("users/20/a.png", ALL_REGISTERED))
                .isEqualTo("users/20/a.png");
        assertThat(ObjectKeys.requireUploadedOrBuiltin("system/avatars/coder.png", ALL_REGISTERED))
                .isEqualTo("system/avatars/coder.png");
    }

    @Test
    void 外链空值与穿越在建号就被拒() {
        assertThatThrownBy(() -> ObjectKeys.requireUploadedOrBuiltin("https://oss.example.com/a.png", ALL_REGISTERED))
                .isInstanceOf(BizException.class);
        assertThatThrownBy(() -> ObjectKeys.requireUploadedOrBuiltin("  ", ALL_REGISTERED))
                .isInstanceOf(BizException.class);
        assertThatThrownBy(() -> ObjectKeys.requireUploadedOrBuiltin(null, ALL_REGISTERED))
                .isInstanceOf(BizException.class);
    }

    @Test
    void 路径穿越三种写法都拒() {
        assertThatThrownBy(() -> ObjectKeys.requireUploadedOrBuiltin("users/19/../../x.png", ALL_REGISTERED))
                .isInstanceOf(BizException.class);
        assertThatThrownBy(() -> ObjectKeys.requireOwned("users/19/../../x.png", 19L))
                .isInstanceOf(BizException.class);
        assertThatThrownBy(() -> ObjectKeys.requireOwnedOrBuiltin("users/19/../../x.png", 19L, ALL_REGISTERED))
                .isInstanceOf(BizException.class);
    }

    @Test
    void 归属前缀按段位判不是按前缀判() {
        assertThat(ObjectKeys.requireOwned("users/19/a.png", 19L)).isEqualTo("users/19/a.png");
        assertThatThrownBy(() -> ObjectKeys.requireOwned("users/20/a.png", 19L))
                .isInstanceOf(BizException.class);
        // 19 不能借 users/199/ 探别人的东西：字符串前缀命中不算数
        assertThatThrownBy(() -> ObjectKeys.requireOwned("users/199/202610/a.png", 19L))
                .isInstanceOf(BizException.class);
        assertThatThrownBy(() -> ObjectKeys.requireOwned("users/19/202610/a.png", 199L))
                .isInstanceOf(BizException.class);
        assertThat(ObjectKeys.requireOwned("users/199/202610/a.png", 199L))
                .isEqualTo("users/199/202610/a.png");
    }

    @Test
    void 空值与null在requireOwned也拒() {
        assertThatThrownBy(() -> ObjectKeys.requireOwned("  ", 19L)).isInstanceOf(BizException.class);
        assertThatThrownBy(() -> ObjectKeys.requireOwned("", 19L)).isInstanceOf(BizException.class);
        assertThatThrownBy(() -> ObjectKeys.requireOwned(null, 19L)).isInstanceOf(BizException.class);
    }

    /**
     * 内置段是给 Agent 头像用的第二条路：形状对就放行，但<b>必须查得到</b>——
     * 否则任何人都能拼一个 {@code system/avatars/xxx.png} 引用一张没发布过的图。
     */
    @Test
    void 内置段查得到才放行() {
        assertThat(ObjectKeys.requireOwnedOrBuiltin(" system/avatars/coder.png ", 19L, ALL_REGISTERED))
                .isEqualTo("system/avatars/coder.png");

        assertThatThrownBy(() -> ObjectKeys.requireOwnedOrBuiltin("system/avatars/ghost.png", 19L,
                key -> false))
            .isInstanceOf(BizException.class)
            .hasMessageContaining("ghost.png");
    }

    /** 别人的命名空间与内置段都不沾，仍然拒。 */
    @Test
    void 内置段之外仍按归属判() {
        assertThat(ObjectKeys.requireOwnedOrBuiltin("users/19/a.png", 19L, ALL_REGISTERED))
                .isEqualTo("users/19/a.png");
        assertThatThrownBy(() -> ObjectKeys.requireOwnedOrBuiltin("users/20/a.png", 19L, ALL_REGISTERED))
                .isInstanceOf(BizException.class);
        assertThatThrownBy(() -> ObjectKeys.requireOwnedOrBuiltin("system/avatars/../x.png", 19L, ALL_REGISTERED))
                .isInstanceOf(BizException.class);
    }
}
