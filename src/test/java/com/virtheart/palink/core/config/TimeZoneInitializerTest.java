package com.virtheart.palink.core.config;

import org.junit.jupiter.api.Test;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.env.MapPropertySource;

import java.util.Map;
import java.util.TimeZone;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 三条口径：合法时区真的落成 JVM 默认；认不出来的必须抛（{@code TimeZone.getTimeZone} 对未知 ID
 * 静默返回 GMT 是这一层最危险的失败模式——全库时间口径会悄悄挪到格林尼治）；没配也抛。
 *
 * <p>这里改的是 JVM 全局状态，所以 {@code finally} 里原位还回去，别让后面的测试背着这个断言跑。
 */
class TimeZoneInitializerTest {

    @Test
    void 合法时区落成JVM默认时区() {
        TimeZone original = TimeZone.getDefault();
        try {
            new TimeZoneInitializer().initialize(context("Asia/Tokyo"));

            assertThat(TimeZone.getDefault().getID()).isEqualTo("Asia/Tokyo");
        }
        finally {
            TimeZone.setDefault(original);
        }
    }

    @Test
    void 认不出来的时区当场抛而不是静默落GMT() {
        TimeZone original = TimeZone.getDefault();
        try {
            assertThatThrownBy(() -> new TimeZoneInitializer().initialize(context("Nowhere/Nothing")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Nowhere/Nothing");

            assertThat(TimeZone.getDefault().getID()).isEqualTo(original.getID());
        }
        finally {
            TimeZone.setDefault(original);
        }
    }

    @Test
    void 没配也抛() {
        assertThatThrownBy(() -> new TimeZoneInitializer().initialize(new GenericApplicationContext()))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining(TimeZoneInitializer.TIME_ZONE_KEY);
    }

    private static GenericApplicationContext context(String zone) {
        GenericApplicationContext context = new GenericApplicationContext();
        context.getEnvironment().getPropertySources()
            .addFirst(new MapPropertySource("test", Map.of(TimeZoneInitializer.TIME_ZONE_KEY, zone)));
        return context;
    }
}
