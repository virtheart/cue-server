package com.virtheart.palink.core.k8s;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.ThrowableProxy;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * "读不到就退回声明容量"这条降级只能靠这句日志被发现——返回值只是个 null，看不出是哪个集群、为什么。
 * 所以钉两件事：日志带集群名，异常整个交给 SLF4J（栈留得下来）。
 */
class NodeCapacityReaderTest {

    private final ListAppender<ILoggingEvent> logs = new ListAppender<>();

    @BeforeEach
    void attachAppender() {
        logs.start();
        Logger logger = logger();
        logger.addAppender(logs);
        logger.setAdditive(false);     // 只收进内存里的列表，不把带栈的 warn 刷进裸跑输出
    }

    @AfterEach
    void detachAppender() {
        Logger logger = logger();
        logger.detachAppender(logs);
        logger.setAdditive(true);
        logs.stop();
    }

    private static Logger logger() {
        return (Logger) LoggerFactory.getLogger(NodeCapacityReader.class);
    }

    @Test
    void 读不到容量时日志带上集群名并把异常交给SLF4J() {
        NodeCapacityReader reader = new NodeCapacityReader(null);

        // 客户端为空是"RBAC 不给 list nodes / 工厂没交出客户端"的最省事探针：load 在里面抛，read 收成 null
        assertThat(reader.read(null, "orb-prod")).isNull();

        assertThat(logs.list).singleElement().satisfies(event -> {
            assertThat(event.getLevel().levelStr).isEqualTo("WARN");
            assertThat(event.getFormattedMessage()).contains("退回集群声明容量");
            // 子串 "orb-prod" 到处都是（异常消息里也可能有），要钉的是格式化参数里那个独立的集群名
            assertThat(event.getArgumentArray()).contains("orb-prod");
            // 只插 getMessage() 的话这里就是 null：NPE 的 message 是字面量 null，栈也一起丢了
            assertThat(event.getThrowableProxy()).isInstanceOf(ThrowableProxy.class);
        });
    }
}
