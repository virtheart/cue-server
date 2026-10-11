package com.virtheart.palink;

import com.virtheart.palink.core.agent.ConfirmReaper;
import com.virtheart.palink.core.agent.TaskPoller;
import com.virtheart.palink.core.sandbox.SandboxReaper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.scheduling.annotation.Scheduled;
import org.yaml.snakeyaml.Yaml;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 把几条今天只靠注释维持的事实钉成断言——不起 Spring 上下文（照 {@code SandboxPropertiesBindingTest} 的读法）。
 *
 * <p>为什么这几条值得单独一个类：它们红的时候都不是"这个功能坏了"，而是"某个测试或某个环境会静悄悄地
 * 开始真的领任务、真的扫库删 Pod"，那种事只能靠回归拦住：
 * <ul>
 *   <li>删掉 {@code spring.task.scheduling.pool.size} 那四行 yaml，全套测试照绿 ——
 *       而 Boot 默认只给调度器 1 个线程，Task 14 的回收器一落地就回到"两条 @Scheduled 互相饿死"（Ruling 12）。</li>
 *   <li>把 {@code @Scheduled} 的占位符键名改一个字母，注解读不到 yaml 里那两行，退回默认值
 *       "5 秒后真的开跑"；各测试类里那条停轮询的属性同时也对不上键了，上下文测试会开始每 2 秒读写开发库。</li>
 *   <li>门控类少带那条属性，{@code -Dpalink.sandbox.live=true} 那一跑就会抢走自己种的 QUEUED 行；
 *       回收器那一档更糟——{@code K8sClusterRegisterTest} / {@code AvatarBackfillTest} 连的是 {@code .env}
 *       那个库，一轮扫描会去删<b>真实用户</b>的 Pod。</li>
 *   <li>清单少写一个 {@code @SpringBootTest} 类：那条测试带着活调度器起上下文，而全套输出看着仍是绿的
 *       ——这条由 {@link #扫出来的上下文测试类就是清单里那几个()} 用类路径扫描双向对账（Ruling 33 的"单向有效"）。</li>
 * </ul>
 *
 * <p>这里读的是 classpath 上那份 {@code application.yaml}（{@code target/classes}），也就是生产真正用的那一份，
 * 不是复制出来的副本 —— 副本会被改旧，那就成了第二套真相。
 */
class TaskPollerSchedulingTest {

    private static final String POLL_INITIAL_DELAY_KEY = "palink.sandbox.poll-initial-delay-ms";

    private static final String POLL_INTERVAL_KEY = "palink.sandbox.poll-interval-ms";

    /** 回收器只有一个旋钮：首轮与两轮之间都读它，所以一条属性同时停住"开始扫"和"接着扫"。 */
    private static final String REAPER_INTERVAL_KEY = "palink.sandbox.reaper-interval-ms";

    /** 未决授权回收器（Task 10）的同一个形状的旋钮：卡的时限本身在 {@code ConfirmPolicy}，不在这里。 */
    private static final String CONFIRM_REAPER_INTERVAL_KEY = "palink.confirm.reaper-interval-ms";

    /** 上面那一行的环境变量名：与同级 {@code SANDBOX_REAPER_INTERVAL_MS} 同形，不调镜像就能改间隔。 */
    private static final String CONFIRM_REAPER_ENV_VAR = "PALINK_CONFIRM_REAPER_INTERVAL_MS";

    /** 停轮询的写法：首轮推迟一天，比任何一次测试跑的都久。 */
    private static final String DEFUSE = POLL_INITIAL_DELAY_KEY + "=86400000";

    /** 停回收器的写法（与 {@link #DEFUSE} 同一个旋钮的形状，只是键不同）：一小时后才首轮。 */
    private static final String DEFUSE_REAPER = REAPER_INTERVAL_KEY + "=3600000";

    /**
     * 所有会真的起上下文的测试类。<b>新增 {@code @SpringBootTest} 类时要加进这一列</b>：
     * 少一个就是"那条测试跑起来时在开发库上领真任务、删真 Pod"，而这件事在它的输出里看不见
     * （Task 16 的 {@code SandboxLiveTest} 也在这个口径内，它同样要带上 {@link #DEFUSE} 与 {@link #DEFUSE_REAPER}）。
     *
     * <p>这张手写清单不是靠自觉维持的：{@link #扫出来的上下文测试类就是清单里那几个()} 拿扫描结果跟它对账，
     * "新增一个 {@code @SpringBootTest} 却没进清单"会直接红。
     */
    private static final List<Class<?>> CONTEXT_TESTS = List.of(
        PalinkApplicationTests.class,
        SandboxConstraintTest.class,
        SandboxLiveTest.class,
        K8sClusterRegisterTest.class,
        AvatarBackfillTest.class,
        RealtimeLiveTest.class,
        // Task 7 fix round 1：真 Mongo 写探针从 RealtimeLiveTest 搬出来单立一个类（一次性库），
        // 它同样是 @SpringBootTest 且连的是 .env 那套，照样要停住两条 @Scheduled。
        MessageWriterLiveTest.class,
        UsageStatsConstraintTest.class,
        PersonaSchemaConstraintTest.class,
        // Task 11 的门控端到端：同样带那条 spring.mongodb.uri 覆盖（一次性库 cue_probe_t11），
        // 上下文连的还是 .env 那套 Mongo——三条 @Scheduled 一起停在这里也是它的要求，不是偏好。
        PersonaConfirmLiveTest.class);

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
     * 占位符带默认值（{@code :5000} / {@code :2000} / {@code :60000}），所以键名写错不会报错也不会被绑定测试发现
     * ——{@code poll-*} 与 {@code reaper-interval-ms} 这三个键都<b>不是</b> {@code SandboxProperties} 的字段
     * （避免第二套真相，Ruling 50 为此删掉了 {@code reaperIntervalMs}），全仓库只有 {@code @Scheduled}
     * 的占位符读它们。这一条把两边钉成同一个名字：
     * 改 yaml 那三行或改注解那几个占位符，另一边就对不上。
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

    /**
     * 回收器首轮与间隔必须读<b>同一个键</b>，而那个键必须是 <b>yaml 里真实存在的那一行</b>。
     * 这两半合起来才是 Ruling 50 删掉 {@code SandboxProperties.reaperIntervalMs} 之后还剩的那一份真相：
     * <ul>
     *   <li>谁把首轮拆成第二个键，前半就红——那时门控类那一条 {@link #DEFUSE_REAPER} 只放慢了两轮之间的间隔，
     *       上下文一起来仍然会真的扫一次库，而 {@code K8sClusterRegisterTest} 那种连真库的类
     *       会去删<b>真实用户</b>的 Pod。</li>
     *   <li>谁把注解或 yaml 里的键名改一个字母，后半就红——占位符读不到 yaml 那一行就静默退回注解里的
     *       {@code :60000}，运维那把旋钮（{@code SANDBOX_REAPER_INTERVAL_MS}）当场失效，
     *       而这种事在启动日志里一个字都看不见。删字段之前这一半没处可钉，因为字段本身就是第二套真相。</li>
     * </ul>
     */
    @Test
    void 回收器的首轮与间隔读的是yaml里同一个键() throws NoSuchMethodException {
        Scheduled scheduled = reaperScheduled();

        assertThat(placeholderKeys(scheduled.initialDelayString()))
            .as("回收器的 initialDelayString 读的不是间隔那个键").containsExactly(REAPER_INTERVAL_KEY);
        assertThat(placeholderKeys(scheduled.fixedDelayString()))
            .as("回收器的 fixedDelayString 读的不是间隔那个键").containsExactly(REAPER_INTERVAL_KEY);
        assertThat(propertiesFromYaml()).as("yaml 里没有回收器那一行：占位符会静默退回注解里的默认值")
            .containsKeys(REAPER_INTERVAL_KEY);
    }

    /**
     * 未决授权回收器（Task 10）：有间隔、首轮与间隔读同一个键、那个键在 yaml 里，且默认值是一分钟。
     *
     * <p>默认值也要钉：这个旋钮管的是"没人表态的卡最坏挂多久"，占位符里的 {@code :60000} 是它在
     * yaml 那一行被人删掉时唯一还生效的值——那一行删了不会报错，只会静默变成"每分钟扫一次开发库"
     * 或"退成别的数"，与 {@link #回收器的首轮与间隔读的是yaml里同一个键()} 钉的是同一类事故。
     *
     * <p>yaml 那一行本身必须是<b>带默认值的环境占位</b>（{@code ${PALINK_CONFIRM_REAPER_INTERVAL_MS:60000}}），
     * 与同级 {@code palink.sandbox.*} 那三条同形：裸写 {@code 60000} 的话调这个间隔要重打镜像，
     * 而注解里的 {@code :60000} 只是那一行被删掉时的兜底、不是运维的旋钮。
     */
    @Test
    void 未决授权回收器有间隔且默认一分钟() throws NoSuchMethodException {
        Scheduled scheduled = confirmReaperScheduled();

        assertThat(scheduled.fixedDelayString()).isEqualTo("${" + CONFIRM_REAPER_INTERVAL_KEY + ":60000}");
        assertThat(scheduled.initialDelayString()).isEqualTo("${" + CONFIRM_REAPER_INTERVAL_KEY + ":60000}");
        assertThat(placeholderKeys(scheduled.initialDelayString()))
            .as("授权回收器的 initialDelayString 读的不是间隔那个键").containsExactly(CONFIRM_REAPER_INTERVAL_KEY);
        assertThat(placeholderKeys(scheduled.fixedDelayString()))
            .as("授权回收器的 fixedDelayString 读的不是间隔那个键").containsExactly(CONFIRM_REAPER_INTERVAL_KEY);
        Map<String, Object> yaml = propertiesFromYaml();
        assertThat(yaml).as("yaml 里没有授权回收器那一行：占位符会静默退回注解里的默认值")
            .containsKeys(CONFIRM_REAPER_INTERVAL_KEY);
        assertThat(String.valueOf(yaml.get(CONFIRM_REAPER_INTERVAL_KEY)))
            .as("yaml 那一行退成裸数就只能重打镜像才能调间隔：它得是带默认值的环境占位")
            .isEqualTo("${" + CONFIRM_REAPER_ENV_VAR + ":60000}");
    }

    @Test
    void 每个起上下文的测试类都把自己那份轮询与回收停掉() throws NoSuchMethodException {
        // 用注解里的键名拼出这几条属性，而不是写两遍字面量：门控类停的是"注解读的那个键"，
        // 占位符改名时这里跟着红，否则上下文测试会悄悄变成真的每 2 秒读写开发库、每分钟删一次 Pod
        List<String> defuse = defuseProperties();

        for (Class<?> testClass : CONTEXT_TESTS) {
            SpringBootTest annotation = testClass.getAnnotation(SpringBootTest.class);
            assertThat(annotation).as(testClass.getSimpleName() + " 已经不是 @SpringBootTest 了？记得同步这一列").isNotNull();
            assertThat(List.of(annotation.properties()))
                .as(testClass.getSimpleName() + " 没停活调度器：上下文一起来就会领走真任务、并把真实用户的 Pod 删掉")
                .containsAll(defuse);
        }
    }

    /** 清单与扫描双向对账：少写（新增 @SpringBootTest 没进清单）与多写（那个类不再起上下文）都红。 */
    @Test
    void 扫出来的上下文测试类就是清单里那几个() {
        assertThat(scannedSpringBootTestClasses())
            .as("有 @SpringBootTest 类没进 CONTEXT_TESTS 清单：它会带着活调度器去连开发库（真领任务、真删 Pod）")
            .isEqualTo(expectedNames());
    }

    /**
     * 该停的那几条属性从三个注解自己的占位符推出来。
     *
     * <p>轮询器的首轮仍是"推迟一天"（Task 9 原样不动），间隔与两条回收器推迟一小时——都比任何一次测试跑的都久；
     * 键名从注解上读，所以改键名时这条会跟着红而不是悄悄失效。
     */
    private static List<String> defuseProperties() throws NoSuchMethodException {
        Scheduled poll = pollScheduled();
        Scheduled reaper = reaperScheduled();
        Scheduled confirmReaper = confirmReaperScheduled();
        List<String> defuse = new ArrayList<>();
        defuse.add(placeholderKeys(poll.initialDelayString()).get(0) + "=86400000");
        defuse.add(placeholderKeys(poll.fixedDelayString()).get(0) + "=3600000");
        placeholderKeys(reaper.initialDelayString()).forEach(key -> defuse.add(key + "=3600000"));
        placeholderKeys(reaper.fixedDelayString()).forEach(key -> defuse.add(key + "=3600000"));
        placeholderKeys(confirmReaper.initialDelayString()).forEach(key -> defuse.add(key + "=3600000"));
        placeholderKeys(confirmReaper.fixedDelayString()).forEach(key -> defuse.add(key + "=3600000"));
        return defuse.stream().distinct().toList();
    }

    private static Scheduled pollScheduled() throws NoSuchMethodException {
        Scheduled scheduled = TaskPoller.class.getMethod("poll").getAnnotation(Scheduled.class);
        assertThat(scheduled).as("poll() 上的 @Scheduled 被删了：领取轮询根本不会跑").isNotNull();
        return scheduled;
    }

    private static Scheduled reaperScheduled() throws NoSuchMethodException {
        Scheduled scheduled = SandboxReaper.class.getMethod("sweep").getAnnotation(Scheduled.class);
        assertThat(scheduled).as("sweep() 上的 @Scheduled 被删了：兜底回收根本不会跑，1:1 额度会被卡死").isNotNull();
        return scheduled;
    }

    /**
     * 未决授权回收器（Task 10）的第三条 {@code @Scheduled}。
     *
     * @return sweep() 上的注解；被删掉时断言直接红并说清后果
     */
    private static Scheduled confirmReaperScheduled() throws NoSuchMethodException {
        Scheduled scheduled = ConfirmReaper.class.getMethod("sweep").getAnnotation(Scheduled.class);
        assertThat(scheduled)
            .as("ConfirmReaper.sweep() 上的 @Scheduled 被删了：没人表态的卡会永远挂着待确认").isNotNull();
        return scheduled;
    }

    private static List<String> expectedNames() {
        return CONTEXT_TESTS.stream().map(Class::getName).sorted().toList();
    }

    /**
     * 扫测试 classpath（{@code target/test-classes} 就在上头）找带 {@code @SpringBootTest} 的类。
     *
     * <p>为什么扫而不是只维护清单：手写清单只会漏不会红——少写一个类，那条测试照样起上下文、
     * 照样领真任务删真 Pod，而全套输出看上去一片绿。
     */
    private static List<String> scannedSpringBootTestClasses() {
        ClassPathScanningCandidateComponentProvider scanner =
            new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(SpringBootTest.class));
        return scanner.findCandidateComponents("com.virtheart.palink").stream()
            .map(BeanDefinition::getBeanClassName)
            .filter(Objects::nonNull)
            .sorted()
            .toList();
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
