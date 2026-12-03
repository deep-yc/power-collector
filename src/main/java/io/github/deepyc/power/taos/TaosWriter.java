package io.github.deepyc.power.taos;

import io.github.deepyc.power.domain.Quality;
import io.github.deepyc.power.domain.Reading;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;

/**
 * 批量写：每秒 drain 一次，把同一类（YC/YX）的多个点合并成一条多表 INSERT：
 * INSERT INTO t1 USING stb TAGS(...) VALUES(...) t2 USING stb TAGS(...) VALUES(...)
 * 避免"一个点一条语句"把 REST 调用打成几百次。
 */
@Component
public class TaosWriter {

    private static final Logger log = LoggerFactory.getLogger(TaosWriter.class);
    private static final String DEV = "dev01";
    private static final int CHUNK = 100;

    private final BlockingQueue<Reading> queue = new LinkedBlockingQueue<>(50_000);
    private final TaosClient taos;

    public TaosWriter(TaosClient taos) {
        this.taos = taos;
    }

    public void enqueue(Reading r) {
        if (!queue.offer(r)) {
            log.warn("taos queue full, drop {}", r.code());
        }
    }

    @Scheduled(fixedDelay = 1000)
    public void flush() {
        List<Reading> batch = new ArrayList<>();
        queue.drainTo(batch, 20_000);
        if (batch.isEmpty()) {
            return;
        }

        List<Reading> yc = new ArrayList<>();
        List<Reading> yx = new ArrayList<>();
        for (Reading r : batch) {
            if (r.quality() != Quality.GOOD) {
                continue;
            }
            if ("YX".equals(r.type())) {
                yx.add(r);
            } else {
                yc.add(r);
            }
        }

        write("yc", yc, true);
        write("yx", yx, false);
    }

    private void write(String table, List<Reading> rows, boolean withRaw) {
        for (int from = 0; from < rows.size(); from += CHUNK) {
            int to = Math.min(from + CHUNK, rows.size());
            StringBuilder sb = new StringBuilder("INSERT INTO ");
            for (int i = from; i < to; i++) {
                Reading r = rows.get(i);
                if (i > from) {
                    sb.append(' ');
                }
                sb.append("power.t_").append(safe(r.code()))
                        .append(" USING power.").append(table)
                        .append(" TAGS ('").append(DEV).append("','").append(r.code()).append("') VALUES (");
                if (withRaw) {
                    sb.append(r.ts()).append(',').append(r.raw()).append(',')
                            .append(r.val()).append(',').append(r.quality());
                } else {
                    sb.append(r.ts()).append(',').append((int) r.val()).append(',')
                            .append(r.quality());
                }
                sb.append(')');
            }
            taos.exec(sb.toString());
        }
    }

    private static String safe(String code) {
        return code.toLowerCase().replaceAll("[^a-z0-9_]", "_");
    }
}
