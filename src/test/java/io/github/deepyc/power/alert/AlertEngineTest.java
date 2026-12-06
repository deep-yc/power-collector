package io.github.deepyc.power.alert;

import io.github.deepyc.power.collect.CollectorService;
import io.github.deepyc.power.domain.AlarmRule;
import io.github.deepyc.power.domain.Quality;
import io.github.deepyc.power.domain.Reading;
import io.github.deepyc.power.store.AlarmRepository;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 告警状态机的三条关键约定：
 * 1. 越限持续到 duration 才开告警；
 * 2. 质量码非 GOOD 一律跳过（断线不误报）；
 * 3. 恢复后关闭告警。
 */
class AlertEngineTest {

    private final CollectorService collector = mock(CollectorService.class);
    private final AlarmRepository repo = mock(AlarmRepository.class);

    private AlertEngine engineWith(AlarmRule rule) {
        when(repo.rules()).thenReturn(List.of(rule));
        AlertEngine engine = new AlertEngine(collector, repo);
        engine.loadRules();
        return engine;
    }

    private static Reading reading(double val, int quality) {
        return new Reading("Ua", "YC", (long) (val * 10), val, quality, System.currentTimeMillis());
    }

    @Test
    void opensAlarmAfterDurationWhenBreached() {
        AlarmRule rule = new AlarmRule(1L, "Ua", "GT", 2000, null, 0, "WARN", "电压越限");
        when(repo.open(anyString(), anyLong(), anyString(), anyString(), anyLong(), anyDouble()))
                .thenReturn(7L);
        AlertEngine engine = engineWith(rule);

        when(collector.latest()).thenReturn(List.of(reading(2500, Quality.GOOD)));
        engine.evaluate(); // NORMAL -> PENDING
        engine.evaluate(); // PENDING 且已达到 duration -> ALARM

        verify(repo, times(1)).open(eq("Ua"), eq(1L), eq("WARN"), eq("电压越限"), anyLong(), anyDouble());
    }

    @Test
    void skipsNonGoodQuality() {
        AlarmRule rule = new AlarmRule(2L, "Ua", "GT", 2000, null, 0, "WARN", "电压越限");
        AlertEngine engine = engineWith(rule);

        when(collector.latest()).thenReturn(List.of(reading(9999, Quality.STALE)));
        engine.evaluate();
        engine.evaluate();

        verify(repo, never()).open(anyString(), anyLong(), anyString(), anyString(), anyLong(), anyDouble());
    }

    @Test
    void closesAlarmWhenValueRecovers() {
        AlarmRule rule = new AlarmRule(3L, "Ua", "GT", 2000, null, 0, "WARN", "电压越限");
        when(repo.open(anyString(), anyLong(), anyString(), anyString(), anyLong(), anyDouble()))
                .thenReturn(9L);
        AlertEngine engine = engineWith(rule);

        when(collector.latest()).thenReturn(List.of(reading(2500, Quality.GOOD)));
        engine.evaluate();
        engine.evaluate();

        when(collector.latest()).thenReturn(List.of(reading(100, Quality.GOOD)));
        engine.evaluate();

        verify(repo, times(1)).close(eq(9L), anyLong());
    }
}
