package com.virtheart.palink.core.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationContextInitializer;
import org.springframework.context.ConfigurableApplicationContext;

import java.time.ZoneId;
import java.util.TimeZone;

/**
 * 把 JVM 默认时区统一到配置的那一个（{@code palink.time-zone}）。
 *
 * <p>放在 Initializer 而不是 Bean：它必须早于任何 Bean 创建——连接池建连接、Jackson 建 ObjectMapper、
 * 第一条日志打时间戳都会各读一次默认时区，晚一步就是"有的地方新口径有的地方旧口径"。
 * 注册在 {@code META-INF/spring.factories}，所以 {@code main()} 与 {@code @SpringBootTest} 吃的是同一份。
 *
 * <p>同一个键还管着另外两处（{@code application.yaml} 里指过来）：
 * Hikari 的 {@code connection-init-sql: "SET time_zone = '${palink.time-zone}'"}（每条连接把会话
 * {@code time_zone} 设成同一区，{@code NOW(3)}/DEFAULT {@code CURRENT_TIMESTAMP} 于是与 Java 同口径），
 * 以及 {@code spring.jackson.time-zone}（对外序列化）。
 *
 * <p>认不出来就抛：{@code TimeZone.getTimeZone} 对未知 ID 会静默返回 GMT——那等于把全库时间口径
 * 悄悄挪到格林尼治，比启动失败难查得多。
 */
public class TimeZoneInitializer implements ApplicationContextInitializer<ConfigurableApplicationContext> {

    /** 三个消费点都指这个键。 */
    static final String TIME_ZONE_KEY = "palink.time-zone";

    private static final Logger log = LoggerFactory.getLogger(TimeZoneInitializer.class);

    @Override
    public void initialize(ConfigurableApplicationContext applicationContext) {
        String zone = applicationContext.getEnvironment().getProperty(TIME_ZONE_KEY);
        if (zone == null || zone.isBlank()) {
            throw new IllegalStateException(TIME_ZONE_KEY + " 没配：它是 JVM、JDBC 会话与 Jackson 共用的那一个时区");
        }
        zone = zone.trim();
        if (!ZoneId.getAvailableZoneIds().contains(zone)) {
            throw new IllegalStateException(TIME_ZONE_KEY + " 不是合法的时区 ID：" + zone);
        }
        TimeZone.setDefault(TimeZone.getTimeZone(zone));
        log.info("时区已统一为 {}（JVM 默认 + JDBC 会话 + Jackson 同一个键）", zone);
    }
}
