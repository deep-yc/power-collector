package io.github.deepyc.power.collect;

import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/** 采集侧指标，/api/metrics 暴露，用于压测时算真实吞吐。 */
@Component
public class Metrics {

    private final AtomicLong dispatched = new AtomicLong();
    private final AtomicLong completed = new AtomicLong();
    private final AtomicLong failed = new AtomicLong();
    private final AtomicLong cycles = new AtomicLong();
    private volatile long lastCycleMs;
    private volatile int lastCyclePoints;
    private volatile long startedAt = System.currentTimeMillis();

    public void dispatch(int points) {
        dispatched.addAndGet(points);
    }

    public void complete() {
        completed.incrementAndGet();
    }

    public void fail() {
        failed.incrementAndGet();
    }

    public void cycle(long ms, int points) {
        cycles.incrementAndGet();
        lastCycleMs = ms;
        lastCyclePoints = points;
    }

    public void reset() {
        dispatched.set(0);
        completed.set(0);
        failed.set(0);
        cycles.set(0);
        startedAt = System.currentTimeMillis();
    }

    public Map<String, Object> snapshot() {
        long elapsed = Math.max(1, System.currentTimeMillis() - startedAt);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("elapsedMs", elapsed);
        m.put("dispatched", dispatched.get());
        m.put("completed", completed.get());
        m.put("failed", failed.get());
        m.put("cycles", cycles.get());
        m.put("lastCycleMs", lastCycleMs);
        m.put("lastCyclePoints", lastCyclePoints);
        m.put("pointsPerSec", Math.round(completed.get() * 1000.0 / elapsed));
        return m;
    }
}
