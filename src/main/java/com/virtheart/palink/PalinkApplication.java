package com.virtheart.palink;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * PA联界 服务端启动类。
 *
 * <p>组件扫描根为 {@code com.virtheart.palink}，覆盖 controller / service / mapper 各子包；
 * Mapper 接口自带 {@code @Mapper}，因此不需要额外的 {@code @MapperScan}。
 *
 * <p>端口、数据源与 Sa-Token 配置在 {@code application.yaml}，其中数据库口令通过
 * {@code spring.config.import} 从同目录 {@code .env} 读取，与 docker-compose 共用同一份。
 */
@SpringBootApplication
public class PalinkApplication {

    public static void main(String[] args) {
        SpringApplication.run(PalinkApplication.class, args);
    }

}
