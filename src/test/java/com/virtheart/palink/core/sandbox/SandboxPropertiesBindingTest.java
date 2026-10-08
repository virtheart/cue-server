package com.virtheart.palink.core.sandbox;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.yaml.snakeyaml.Yaml;

import java.io.InputStream;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 把 src/main/resources/application.yaml 里那段 palink.sandbox 真读出来绑一次。
 *
 * <p>验的是"键名与前缀对得上"，不是"默认值对不对"——默认值有一条 Java 侧的字段初始化就够了，
 * 而 yaml 写错（前缀、层级、拼写）不会有任何报错，只会让 ${SANDBOX_NAMESPACE}
 * 这类环境变量入口静默失效。这一条测试就是那个静默的探测器。
 */
class SandboxPropertiesBindingTest {

    /**
     * 从 classpath 上的 application.yaml 取出 palink.* 那一段，摊平成 property 名。
     *
     * @return 形如 {@code palink.sandbox.agent-port=8000} 的键值对
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> palinkPropertiesFromYaml() {
        try (InputStream in = SandboxPropertiesBindingTest.class.getClassLoader()
            .getResourceAsStream("application.yaml")) {
            assertThat(in).as("application.yaml 必须在 classpath 上").isNotNull();
            Map<String, Object> root = new Yaml().load(in);
            Map<String, Object> palink = (Map<String, Object>) root.get("palink");
            assertThat(palink).as("application.yaml 里要有 palink 这一段").isNotNull();
            return flatten("palink", palink);
        }
        catch (java.io.IOException ex) {
            throw new IllegalStateException(ex);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> flatten(String prefix, Map<String, Object> node) {
        Map<String, Object> flat = new java.util.LinkedHashMap<>();
        node.forEach((key, value) -> {
            String path = prefix + "." + key.replace('_', '-');
            if (value instanceof Map) {
                flat.putAll(flatten(path, (Map<String, Object>) value));
            }
            else if (value != null) {
                flat.put(path, value);
            }
        });
        return flat;
    }

    @Test
    void yaml里的palink_sandbox能绑进bean且键名对得上() {
        Map<String, Object> flat = palinkPropertiesFromYaml();
        // 占位符在测试里不会被解析（那是 Spring 环境的事），这里把它们换成哨兵值，
        // 目的是验"这三个键存在且落在正确的位置上"
        flat.replaceAll((key, value) -> String.valueOf(value).contains("${") ? "SENTINEL" : value);
        Binder binder = new Binder(new MapConfigurationPropertySource(flat));

        SandboxProperties bound = binder.bind("palink.sandbox", Bindable.of(SandboxProperties.class))
            .orElseThrow(() -> new AssertionError("palink.sandbox 没绑出任何东西：前缀或层级写错了"));

        assertThat(bound.getNamespace()).isEqualTo("SENTINEL");   // 来自 ${SANDBOX_NAMESPACE:...}
        assertThat(bound.getImage()).isEqualTo("SENTINEL");       // 来自 ${SANDBOX_IMAGE:...}
        assertThat(bound.getMasterKey()).isEqualTo("SENTINEL");   // 来自 ${K8S_MASTER_KEY:}
        // 没写进 yaml 的项必须退回 Java 默认值，而不是被绑成 null/0
        assertThat(bound.getAgentPort()).isEqualTo(8000);
        assertThat(bound.getPodReadyTimeoutSeconds()).isEqualTo(120L);
        assertThat(bound.getExecTimeoutSeconds()).isEqualTo(60L);
        assertThat(bound.getStdoutLimitBytes()).isEqualTo(65536);
        // 这里【不】断言扫描间隔：palink.sandbox.reaper-interval-ms 不是本类的字段，
        // 它只被 @Scheduled 的占位符读（Ruling 50 删掉了那个没人读过的 reaperIntervalMs，
        // 免得同一个数字留两套真相）。键名与 yaml 那一行的对账由 TaskPollerSchedulingTest 钉。
    }
}
