package com.virtheart.palink;

import com.virtheart.palink.core.agent.TaskPoller;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.scheduling.annotation.Scheduled;
import org.yaml.snakeyaml.Yaml;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 把三条今天只靠注释维持的事实钉成断言——不起 Spring 上下文（照 {@code SandboxPropertiesBindingTest} 的读法）。
 *
 * <p>为什么这三条值得单独一个类：它们红的时候都不是"这个功能坏了"，而是"某个测试或某个环境会静悄悄地
 * 开始真的领任务"，那种事只能靠回归拦住：
 * <ul>
 *   <li>删掉 {@code spring.task.scheduling.pool.size} 那四行 yaml，全套测试照绿 ——
 *       而 Boot 默认只给调度器 1 个线程，Task 14 的回收器一落地就回到"两条 @Scheduled 互相饿死"（Ruling 12）。</li>
 *   <li>把 {@code @Scheduled} 的占位符键名改一个字母，注解读不到 yaml 里那两行，退回默认值
 *       "5 秒后真的开跑"；各测试类里那条停轮询的属性同时也对不上键了，上下文测试会开始每 2 秒读写开发库。</li>
 *   <li>门控类少带那条属性，{@code -Dpalink.sandbox.live=true} 那一跑就会抢走自己种的 QUEUED 行。</li>
 * </ul>
 *
 * <p>这里读的是 classpath 上那份 {@code application.yaml}（{@code target/classes}），也就是生产真正用的那一份，
 * 不是复制出来的副本 —— 副本会被改旧，那就成了第二套真相。
 */
class TaskPollerSchedulingTest {

    private static final String POLL_INITIAL_DELAY_KEY = "palink.sandbox.poll-initial-delay-ms";

    private static final String POLL_INTERVAL_KEY = "palink.sandbox.poll-interval-ms";

    /** 停轮询的写法：首轮推迟一天，比任何一次测试跑的都久。 */
    private static final String DEFUSE = POLL_INITIAL_DELAY_KEY + "=86400000";

    /**
     * 所有会真的起上下文的测试类。<b>新增 {@code @SpringBootTest} 类时要加进这一列</b>：
     * 少一个就是"那条测试跑起来时在开发库上领真任务"，而这件事在它的输出里看不见
     * （Task 16 的 {@code SandboxLiveTest} 也在这个口径内，它同样要带上 {@link #DEFUSE}）。
     */
    private static final List<Class<?>> CONTEXT_TESTS = List.of(
        PalinkApplicationTests.class,
        SandboxConstraintTest.class,
        K8sClusterRegisterTest.class,
        AvatarBackfillTest.class);

    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{([^:}]+)");

    @Test
    void 调度线程数与轮询键名必须对得上() throws NoSuchMethodException {
        Map<String, Object> flat = propertiesFromYaml();

        Object poolSize = flat.get("spring.task.scheduling.pool.size");
        assertThat(poolSize).as("application.yaml 里那四行被删了：Boot 默认给调度器 1 个线程").isNotNull();
        assertThat(Integer.parseInt(String.valueOf(poolSize)))
            .as("Boot 默认是单线程：poll 与回收器会互相饿死").isGreaterThanOrEqualTo(2);

        Scheduled scheduled = pollScheduled();
        assertThat(scheduled.initialDelayString()).contains(POLL_INITIAL_DELAY_KEY);
        assertThat(scheduled.fixedDelayString()).contains(POLL_INTERVAL_KEY);
    }

    /**
     * 占位符带默认值（{@code :5000} / {@code :2000}），所以键名写错不会报错也不会被绑定测试发现
     * ——{@code poll-*} 这两个键不是 {@code SandboxProperties} 的字段（避免第二套真相），
     * 全仓库只有 {@code @Scheduled} 的占位符读它们。这一条把两边钉成同一个名字：
     * 改 yaml 那两行或改注解那两个占位符，另一边就对不上。
     */
    @Test
    void 注解读的那两个键就是yaml里的两行() throws NoSuchMethodException {
        Scheduled scheduled = pollScheduled();

        assertThat(placeholderKeys(scheduled.initialDelayString()))
            .as("initialDelayString 里读的不是 yaml 那个键").containsExactly(POLL_INITIAL_DELAY_KEY);
        assertThat(placeholderKeys(scheduled.fixedDelayString()))
            .as("fixedDelayString 里读的不是 yaml 那个键").containsExactly(POLL_INTERVAL_KEY);
        assertThat(propertiesFromYaml()).as("yaml 里查不到注解读的键：占位符会静默退回默认值").containsKeys(
            POLL_INITIAL_DELAY_KEY, POLL_INTERVAL_KEY);
    }

    @Test
    void 每个起上下文的测试类都把自己那份轮询停掉() throws NoSuchMethodException {
        // 用注解里的键名拼出这条属性，而不是写两遍字面量：门控类停的是"注解读的那个键"，
        // 占位符改名时这里跟着红，否则上下文测试会悄悄变成真的每 2 秒读写开发库
        String defuse = placeholderKeys(pollScheduled().initialDelayString()).get(0) + "=86400000";

        for (Class<?> testClass : CONTEXT_TESTS) {
            SpringBootTest annotation = testClass.getAnnotation(SpringBootTest.class);
            assertThat(annotation).as(testClass.getSimpleName() + " 已经不是 @SpringBootTest 了？记得同步这一列").isNotNull();
            assertThat(List.of(annotation.properties()))
                .as(testClass.getSimpleName() + " 没停活轮询：上下文一起来就会领走真任务").contains(defuse);
        }
    }

    private static Scheduled pollScheduled() throws NoSuchMethodException {
        Scheduled scheduled = TaskPoller.class.getMethod("poll").getAnnotation(Scheduled.class);
        assertThat(scheduled).as("poll() 上的 @Scheduled 被删了：领取轮询根本不会跑").isNotNull();
        return scheduled;
    }

    private static List<String> placeholderKeys(String raw) {
        List<String> keys = new ArrayList<>();
        Matcher matcher = PLACEHOLDER.matcher(raw);
        while (matcher.find()) {
            keys.add(matcher.group(1).trim());
        }
        return keys;
    }

    /**
     * 从 classpath 上的 application.yaml 取出全部键，摊平成 {@code spring.task.scheduling.pool.size} 这样的 property 名。
     *
     * <p>摊平写法与 {@code core/sandbox/SandboxPropertiesBindingTest} 一致（含 {@code _} → {@code -} 的键名归一）。
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> propertiesFromYaml() {
        try (InputStream in = TaskPollerSchedulingTest.class.getClassLoader().getResourceAsStream("application.yaml")) {
            assertThat(in).as("application.yaml 必须在 classpath 上").isNotNull();
            Map<String, Object> root = new Yaml().load(in);
            Map<String, Object> flat = new LinkedHashMap<>();
            root.forEach((key, value) -> flat.putAll(flatten(key, value)));
            return flat;
        }
        catch (java.io.IOException ex) {
            throw new IllegalStateException(ex);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> flatten(String prefix, Object node) {
        Map<String, Object> flat = new LinkedHashMap<>();
        if (node instanceof Map) {
            ((Map<String, Object>) node).forEach((key, value) ->
                flat.putAll(flatten(prefix + "." + key.replace('_', '-'), value)));
        }
        else if (node != null) {
            flat.put(prefix, node);
        }
        return flat;
    }
}
