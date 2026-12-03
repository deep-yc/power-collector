package io.github.deepyc.power.taos;

import com.fasterxml.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

/** 启动时建库建超级表；TDengine 还没就绪时重试，避免容器启动顺序问题。 */
@Component
public class TaosInitializer implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(TaosInitializer.class);

    private final TaosClient taos;

    public TaosInitializer(TaosClient taos) {
        this.taos = taos;
    }

    @Override
    public void run(ApplicationArguments args) {
        waitReady();
        taos.exec("CREATE DATABASE IF NOT EXISTS power KEEP 365 DURATION 10");
        taos.exec("CREATE STABLE IF NOT EXISTS power.yc "
                + "(ts TIMESTAMP, raw BIGINT, val DOUBLE, q TINYINT) "
                + "TAGS (dev BINARY(32), pt BINARY(32))");
        taos.exec("CREATE STABLE IF NOT EXISTS power.yx "
                + "(ts TIMESTAMP, val TINYINT, q TINYINT) "
                + "TAGS (dev BINARY(32), pt BINARY(32))");
        log.info("TDengine schema ready (power.yc / power.yx)");
    }

    private void waitReady() {
        for (int i = 0; i < 30; i++) {
            JsonNode r = taos.exec("SHOW DATABASES");
            if (r != null && r.path("code").asInt(-1) == 0) {
                return;
            }
            try {
                Thread.sleep(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        log.warn("TDengine not ready after 30s, continue anyway");
    }
}
