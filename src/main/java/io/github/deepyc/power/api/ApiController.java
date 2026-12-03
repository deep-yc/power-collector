package io.github.deepyc.power.api;

import io.github.deepyc.power.cache.RealtimeCache;
import io.github.deepyc.power.collect.CollectorService;
import io.github.deepyc.power.collect.Metrics;
import io.github.deepyc.power.domain.Alarm;
import io.github.deepyc.power.domain.AlarmRule;
import io.github.deepyc.power.domain.Point;
import io.github.deepyc.power.domain.Quality;
import io.github.deepyc.power.domain.Reading;
import io.github.deepyc.power.store.AlarmRepository;
import io.github.deepyc.power.store.ReadingStore;
import io.github.deepyc.power.taos.TaosClient;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api")
public class ApiController {

    private final CollectorService collector;
    private final ReadingStore store;
    private final RealtimeCache cache;
    private final TaosClient taos;
    private final AlarmRepository alarms;
    private final Metrics metrics;

    public ApiController(CollectorService collector, ReadingStore store,
                         RealtimeCache cache, TaosClient taos, AlarmRepository alarms,
                         Metrics metrics) {
        this.collector = collector;
        this.store = store;
        this.cache = cache;
        this.taos = taos;
        this.alarms = alarms;
        this.metrics = metrics;
    }

    /** 压测指标 */
    @GetMapping("/metrics")
    public Map<String, Object> metrics() {
        return metrics.snapshot();
    }

    @PostMapping("/metrics/reset")
    public Map<String, Object> resetMetrics() {
        metrics.reset();
        return Map.of("reset", true);
    }

    /** 告警：当前活动 + 最近历史 */
    @GetMapping("/alarms")
    public Map<String, Object> alarmList(@RequestParam(defaultValue = "20") int limit) {
        List<Alarm> active = alarms.active();
        List<Alarm> recent = alarms.recent(Math.max(1, Math.min(limit, 200)));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("active", active);
        m.put("recent", recent);
        return m;
    }

    @GetMapping("/rules")
    public List<AlarmRule> rules() {
        return alarms.rules();
    }

    /** 实时值：读 Redis（降级：内存） */
    @GetMapping("/realtime")
    public Collection<Reading> realtime() {
        List<Reading> cached = cache.all();
        return cached.isEmpty() ? collector.latest() : cached;
    }

    /** 历史值：读 TDengine（降级：H2） */
    @GetMapping("/history")
    public List<Reading> history(@RequestParam String code,
                                 @RequestParam(defaultValue = "100") int limit) {
        String c = safe(code);
        Point p = collector.point(c);
        boolean yx = p != null && "YX".equals(p.type());
        int lim = Math.max(1, Math.min(limit, 10_000));

        String sql = yx
                ? "SELECT ts, val, q FROM power.yx WHERE pt='" + c + "' ORDER BY ts DESC LIMIT " + lim
                : "SELECT ts, raw, val, q FROM power.yc WHERE pt='" + c + "' ORDER BY ts DESC LIMIT " + lim;

        List<Reading> rows = parse(sql, yx, c);
        return rows.isEmpty() ? store.history(c, lim) : rows;
    }

    /** 降采样趋势：TDengine INTERVAL 聚合 */
    @GetMapping("/trend")
    public List<Map<String, Object>> trend(@RequestParam String code,
                                           @RequestParam(defaultValue = "30") int minutes,
                                           @RequestParam(defaultValue = "1m") String interval) {
        String c = safe(code);
        String win = switch (interval) {
            case "5m", "15m", "1h" -> interval;
            default -> "1m";
        };
        int mins = Math.max(1, Math.min(minutes, 1440));

        Point p = collector.point(c);
        boolean yx = p != null && "YX".equals(p.type());
        String table = yx ? "yx" : "yc";
        String agg = yx ? "MAX(val)" : "AVG(val)";

        String sql = "SELECT _wstart AS ts, " + agg + " AS v FROM power." + table
                + " WHERE pt='" + c + "' AND ts >= NOW - " + mins + "m INTERVAL(" + win + ")";

        List<Map<String, Object>> out = new ArrayList<>();
        JsonNode node = taos.exec(sql);
        if (node == null || !node.has("data")) {
            return out;
        }
        for (JsonNode row : node.get("data")) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("ts", toMillis(row.get(0).asText()));
            m.put("val", row.get(1).asDouble());
            out.add(m);
        }
        return out;
    }

    @GetMapping("/points")
    public List<Point> points() {
        return collector.points();
    }

    @GetMapping("/status")
    public Map<String, Object> status() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("connected", collector.connected());
        m.put("points", collector.points().size());
        m.put("lastSuccessTs", collector.lastSuccessTs());
        m.put("redisOnline", cache.online());
        m.put("storage", "TDengine(history) + Redis(realtime) + H2(fallback)");
        m.put("qualityLegend", Map.of(
                Quality.GOOD, "GOOD",
                Quality.STALE, "STALE",
                Quality.BAD, "BAD"));
        return m;
    }

    private List<Reading> parse(String sql, boolean yx, String code) {
        List<Reading> out = new ArrayList<>();
        JsonNode node = taos.exec(sql);
        if (node == null || !node.has("data")) {
            return out;
        }
        for (JsonNode row : node.get("data")) {
            long ts = toMillis(row.get(0).asText());
            if (yx) {
                out.add(new Reading(code, "YX", row.get(1).asLong(), row.get(1).asDouble(),
                        row.get(2).asInt(), ts));
            } else {
                out.add(new Reading(code, "YC", row.get(1).asLong(), row.get(2).asDouble(),
                        row.get(3).asInt(), ts));
            }
        }
        return out;
    }

    private static long toMillis(String s) {
        try {
            return OffsetDateTime.parse(s).toInstant().toEpochMilli();
        } catch (Exception e) {
            try {
                return Long.parseLong(s);
            } catch (Exception ignored) {
                return 0L;
            }
        }
    }

    private static String safe(String code) {
        return code.replaceAll("[^A-Za-z0-9_]", "");
    }
}
