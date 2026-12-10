package io.github.deepyc.power.ems;

import org.springframework.stereotype.Component;

import java.time.LocalTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 分时电价与需量限额。数值取自常见两充两放工商业场景，换成真实省份的电价表也只是改这张表。
 */
@Component
public class Tariff {

    public record Span(int fromHour, int toHour, String kind, double price) {
    }

    public static final String VALLEY = "谷";
    public static final String FLAT = "平";
    public static final String PEAK = "峰";

    private static final List<Span> SPANS = List.of(
            new Span(0, 8, VALLEY, 0.30),
            new Span(8, 10, FLAT, 0.65),
            new Span(10, 12, PEAK, 1.20),
            new Span(12, 17, FLAT, 0.65),
            new Span(17, 21, PEAK, 1.20),
            new Span(21, 24, FLAT, 0.65));

    /** 需量限额（kW）：超过这条线当月基本电费按峰值计，所以平段也要放电顶住。 */
    public static final int DEMAND_LIMIT_KW = 180;

    public Span at(LocalTime t) {
        int h = t.getHour();
        for (Span s : SPANS) {
            if (h >= s.fromHour() && h < s.toHour()) {
                return s;
            }
        }
        return SPANS.get(0);
    }

    public Span byKind(String kind) {
        for (Span s : SPANS) {
            if (s.kind().equals(kind)) {
                return s;
            }
        }
        return SPANS.get(0);
    }

    public double peakPrice() {
        return 1.20;
    }

    public double valleyPrice() {
        return 0.30;
    }

    public List<Map<String, Object>> table() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Span s : SPANS) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("from", s.fromHour());
            m.put("to", s.toHour());
            m.put("kind", s.kind());
            m.put("price", s.price());
            out.add(m);
        }
        return out;
    }
}
