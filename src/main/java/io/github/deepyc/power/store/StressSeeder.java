package io.github.deepyc.power.store;

import io.github.deepyc.power.collect.CollectorService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 压测种子：生成 N 个虚拟测点（HR100 起），用于验证 500 测点/秒 的采集吞吐。
 * 通过 --stress.points=500 开启，默认 0 不生效。
 */
@Component
public class StressSeeder implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(StressSeeder.class);

    private final JdbcTemplate jdbc;
    private final int points;
    private final CollectorService collector;

    public StressSeeder(JdbcTemplate jdbc, @Value("${stress.points:0}") int points,
                        CollectorService collector) {
        this.jdbc = jdbc;
        this.points = points;
        this.collector = collector;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (points <= 0) {
            return;
        }
        jdbc.update("DELETE FROM point WHERE code LIKE 'S%'");
        List<Object[]> rows = new ArrayList<>(points);
        for (int i = 0; i < points; i++) {
            rows.add(new Object[]{
                    String.format("S%03d", i), "YC", 3, 100 + i, "u16", 1, 0.1, 0.0, null, "V"
            });
        }
        jdbc.batchUpdate("INSERT INTO point(code, type, func, addr, raw_type, qty, scale_k, offset_b, deadband, unit) "
                + "VALUES (?,?,?,?,?,?,?,?,?,?)", rows);
        log.warn("stress seed: {} virtual points inserted (HR100..{})", points, 100 + points - 1);
        collector.reloadPoints();
    }
}
